package ai.antigem.data.proxy

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches a subscription and turns it into a [ProxyProfile].
 *
 * Airports answer with the config in the body and useful metadata in headers: `subscription-userinfo` carries the
 * expiry and traffic, `profile-title`/`content-disposition` the name. All are optional — a plain body is enough.
 *
 * Requests go out with a browser User-Agent: several providers refuse the default Java agent, and none of them
 * need to know this is an app.
 */
object SubscriptionFetcher {
    private const val UA = "clash-verge/v1.7.7"

    suspend fun fetch(context: Context, url: String): Result<ProxyProfile> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("订阅返回 HTTP $code")
            }
            val userInfo = conn.getHeaderField("subscription-userinfo")
            val title = conn.getHeaderField("profile-title")
                ?.removePrefix("base64:")?.let {
                    runCatching {
                        String(android.util.Base64.decode(it, android.util.Base64.DEFAULT))
                    }.getOrDefault(it)
                }
            val raw = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            if (raw.isBlank()) throw IllegalStateException("订阅内容为空")

            val nodes = MihomoSubscription.parseNodes(raw)
            if (nodes.isEmpty()) throw IllegalStateException("订阅里没有可用节点")

            val name = title?.takeIf { it.isNotBlank() }
                ?: runCatching { java.net.URI(url).host ?: "订阅" }.getOrDefault("订阅")

            ProxyProfile(
                url = url,
                name = name,
                raw = raw,
                nodes = nodes,
                updatedAt = System.currentTimeMillis(),
                expiresAt = MihomoSubscription.expiryFromUserInfo(userInfo),
            )
        }.onFailure { ProxyStatus.appendLog("拉取订阅失败: ${it.message}") }
    }
}
