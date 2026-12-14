package ai.antigem.data.proxy

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Runs the mihomo core for the picked subscription and talks to its RESTful controller.
 *
 * The core ships inside the APK (assets/mihomo/mihomo-arm64): the proxy exists to make the network work, so it
 * cannot depend on a download that itself needs the proxy. It is copied to the app's private folder once per
 * version, made executable, and started with a config file this class writes from the stored subscription.
 *
 * Node switching goes through the controller (`PUT /proxies/<group>`) rather than a restart: a restart drops
 * every connection the agents have open, and switching nodes is something users do while a chat is running.
 */
object MihomoController {
    private const val TAG = "MihomoController"

    /** Where the core lands on the phone. Not on the sdcard: it must be executable and not user-writable. */
    private fun coreFile(context: Context) = File(context.filesDir, "mihomo/mihomo")

    private fun configFile(context: Context) = File(context.filesDir, "mihomo/config.yaml")

    private fun workDir(context: Context) = File(context.filesDir, "mihomo").apply { mkdirs() }

    private var process: Process? = null

    /** A log pump, kept so a stop can join it instead of racing the next start. */
    private var pump: Thread? = null

    /**
     * Copies the shipped core out of the assets and makes it executable. Returns its path.
     *
     * The core is shipped gzipped (21 MB instead of 61 MB in the APK, and aapt2 does not have to chew on a 61 MB
     * asset). It is unpacked on every start whose bytes do not match, so an app update replaces the core: a stale
     * one would otherwise run against a config written by the new version.
     */
    suspend fun ensureCore(context: Context): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val target = coreFile(context)
            target.parentFile?.mkdirs()
            // aapt2 gunzips a .gz asset and strips the suffix, so the packaged name is the plain one. Read the
            // plain asset first and fall back to the .gz name for builds that did not rewrite it.
            val packaged = "mihomo/mihomo-arm64"
            val gzName = "mihomo/mihomo-arm64.gz"

            val upToDate = target.exists() && target.length() > MIN_CORE_BYTES
            if (!upToDate) {
                ProxyStatus.appendLog("释放内核…")
                val plainOk = runCatching {
                    context.assets.open(packaged).use { input ->
                        target.outputStream().use { out -> input.copyTo(out, 1 shl 16) }
                    }
                }.isSuccess
                if (!plainOk) {
                    context.assets.open(gzName).use { input ->
                        java.util.zip.GZIPInputStream(input, 1 shl 16).use { gz ->
                            target.outputStream().use { out -> gz.copyTo(out, 1 shl 16) }
                        }
                    }
                }
                target.setReadable(true, true)
                target.setExecutable(true, false)
                ProxyStatus.appendLog("内核已释放 ${target.length() / 1048576} MB")
            }
            if (!target.canExecute()) target.setExecutable(true, false)
            target
        }.onFailure { ProxyStatus.appendLog("内核释放失败: ${it.message}") }
    }

    /** A truncated or half-written core must not be treated as installed. */
    private const val MIN_CORE_BYTES = 10L * 1024 * 1024

    /**
     * Writes the mihomo config for [profile], picking [selected] as the initial node.
     *
     * The subscription's own YAML is reused when it already is a Clash config (the usual case for an airport):
     * that keeps its rules, groups and DNS settings. Ports and the controller are forced to ours so the app
     * knows where to talk. A subscription that is a base64 list of share links is turned into a plain proxy list.
     */
    suspend fun writeConfig(context: Context, profile: ProxyProfile, selected: String?): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val mixed = ProxyStore.mixedPort(context)
                val api = ProxyStore.apiPort(context)
                val text = MihomoSubscription.toClashConfig(profile.raw, mixed, api, selected)
                val file = configFile(context)
                file.writeText(text)
                ProxyStatus.appendLog("配置已写入 (${profile.nodes.size} 个节点, 端口 $mixed)")
                file
            }.onFailure { ProxyStatus.appendLog("配置写入失败: ${it.message}") }
        }

    /**
     * Starts the core, replacing whatever was running.
     *
     * Output is pumped into the log the screen shows: when a subscription is rejected or a node cannot be
     * dialled, mihomo's own message is the only useful diagnosis the user can get.
     */
    suspend fun start(context: Context, profile: ProxyProfile, selected: String?): Result<Unit> =
        withContext(Dispatchers.IO) {
            stop()

            val core = ensureCore(context).getOrElse { return@withContext Result.failure(it) }
            val config = writeConfig(context, profile, selected).getOrElse { return@withContext Result.failure(it) }

            val mixed = ProxyStore.mixedPort(context)
            val api = ProxyStore.apiPort(context)

            runCatching {
                ProxyStatus.appendLog("启动内核…")
                val pb = ProcessBuilder(
                    core.absolutePath,
                    "-d", workDir(context).absolutePath,
                    "-f", config.absolutePath,
                )
                pb.directory(workDir(context))
                pb.redirectErrorStream(true)
                val p = pb.start()
                process = p
                pump = Thread {
                    try {
                        p.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                ProxyStatus.appendLog(line)
                                Log.i(TAG, line)
                            }
                        }
                    } catch (e: IOException) {
                        ProxyStatus.appendLog("日志读取结束: ${e.message}")
                    }
                }.apply { isDaemon = true; name = "mihomo-log"; start() }

                // The controller answers only once the config parsed: that is the real "started" signal.
                val up = waitForApi(api, attempts = 40)
                if (!up) {
                    val tail = ProxyStatus.state.value.log.takeLast(3).joinToString(" | ")
                    stop()
                    throw IllegalStateException("内核未在 20 秒内就绪。$tail")
                }
                ProxyStatus.appendLog("内核就绪，代理端口 $mixed")
            }.onFailure { ProxyStatus.appendLog("启动失败: ${it.message}") }
        }

    /** Stops the core. Safe to call when nothing runs (the screen's off switch does exactly that). */
    suspend fun stop() = withContext(Dispatchers.IO) {
        val p = process
        process = null
        if (p != null) {
            runCatching {
                p.destroy()
                if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
            }
            ProxyStatus.appendLog("内核已停止")
        }
        pump?.join(1_000)
        pump = null
    }

    fun isRunning(): Boolean = process?.isAlive == true

    private fun waitForApi(port: Int, attempts: Int): Boolean {
        repeat(attempts) {
            if (apiGet(port, "/version") != null) return true
            Thread.sleep(500)
        }
        return false
    }

    /** Health probe: the version string, or null when the controller is not answering. */
    fun probeApi(port: Int = ProxyStore.DEFAULT_API_PORT): String? = apiGet(port, "/version")?.let {
        runCatching { JSONObject(it).optString("version") }.getOrNull()
    }

    /**
     * Switches the group the node belongs to, which is what the picker does on tap.
     *
     * mihomo's selector groups take a node name as the body; a group that is not a selector (url-test, fallback)
     * refuses the change, and that failure is reported instead of silently keeping the old node.
     */
    suspend fun selectNode(apiPort: Int, group: String, node: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject().put("name", node).toString()
                val enc = java.net.URLEncoder.encode(group, "UTF-8")
                val code = apiRequest(apiPort, "PUT", "/proxies/$enc", body)
                if (code !in 200..299) throw IllegalStateException("切换失败 HTTP $code")
                ProxyStatus.appendLog("已切换到 $node")
            }.onFailure { ProxyStatus.appendLog("切换节点失败: ${it.message}") }
        }

    /**
     * Delays per node as the controller reports them, keyed by node name. Empty when nothing is measured yet.
     *
     * `/group/<name>/delay` measures every node of the group now (a few seconds) and answers a name→ms map; the
     * timeout keeps a dead subscription from blocking the screen for long. Nodes the core could not reach come
     * back as 0, which the picker draws as "—" instead of a fake green number.
     */
    suspend fun latencies(apiPort: Int, group: String): Map<String, Int> = withContext(Dispatchers.IO) {
        runCatching {
            val enc = java.net.URLEncoder.encode(group, "UTF-8")
            val body = apiGet(apiPort, "/group/$enc/delay?url=http%3A%2F%2Fwww.gstatic.com%2Fgenerate_204&timeout=3000", timeout = 30_000)
                ?: return@runCatching emptyMap()
            val obj = JSONObject(body)
            obj.keys().asSequence().associateWith { key -> obj.optInt(key, 0) }
        }.getOrDefault(emptyMap())
    }

    private fun apiGet(port: Int, path: String, timeout: Int = 3_000): String? = try {
        val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 2_000
            readTimeout = timeout
            requestMethod = "GET"
        }
        conn.inputStream.bufferedReader().use { it.readText() }.also { conn.disconnect() }
    } catch (e: Exception) {
        null
    }

    private fun apiRequest(port: Int, method: String, path: String, body: String?): Int {
        val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 5_000
            requestMethod = method
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        if (body != null) conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        conn.disconnect()
        return code
    }
}
