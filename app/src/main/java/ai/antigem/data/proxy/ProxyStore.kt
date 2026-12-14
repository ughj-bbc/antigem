package ai.antigem.data.proxy

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where the proxy gets its nodes from, and which one is picked.
 *
 * A subscription is stored as the raw text the provider returned (Clash/mihomo YAML, or a base64 list of
 * share links). mihomo parses it; the app only needs the parsed node names to draw the picker, so the parse
 * lives in [MihomoSubscription] and is deliberately forgiving: a provider that changes its YAML shape must not
 * take the whole screen down, it just shows fewer nodes.
 */
data class ProxyProfile(
    /** The subscription URL, or "" for a profile typed in by hand. */
    val url: String,
    /** Provider name for the card: the URL's host, or "手动". */
    val name: String,
    val raw: String,
    val nodes: List<ProxyNode>,
    val updatedAt: Long = 0L,
    /** "到期 2027-03-15" when the provider puts an expiry in `subscription-userinfo`, else null. */
    val expiresAt: String? = null,
)

/** One node as the picker shows it. [group] is the provider's grouping ("香港", "日本"), blank when it has none. */
data class ProxyNode(val name: String, val group: String = "", val latencyMs: Int = 0)

/**
 * Subscriptions and the picked node, in one preferences file.
 *
 * Kept on the phone only: mihomo needs the config text and the node choice at start, and nothing here is
 * uploaded anywhere. [selectedName] is a node name, not an index, because a subscription update reorders nodes.
 */
object ProxyStore {
    private const val PREFS = "proxy_prefs"
    private const val KEY_PROFILES = "profiles"
    private const val KEY_SELECTED = "selected"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MIXED_PORT = "mixed_port"
    private const val KEY_API_PORT = "api_port"

    /** mihomo's default mixed (HTTP+SOCKS) port. Agents are pointed here with HTTP_PROXY/HTTPS_PROXY. */
    const val DEFAULT_MIXED_PORT = 7890

    /** mihomo's RESTful controller port: the picker switches nodes through it, without a restart. */
    const val DEFAULT_API_PORT = 9090

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun profiles(context: Context): List<ProxyProfile> {
        val raw = prefs(context).getString(KEY_PROFILES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val nodesArr = o.optJSONArray("nodes") ?: JSONArray()
                ProxyProfile(
                    url = o.optString("url"),
                    name = o.optString("name"),
                    raw = o.optString("raw"),
                    updatedAt = o.optLong("updatedAt"),
                    expiresAt = o.optString("expiresAt").takeIf { it.isNotBlank() },
                    nodes = (0 until nodesArr.length()).mapNotNull { j ->
                        val n = nodesArr.optJSONObject(j) ?: return@mapNotNull null
                        ProxyNode(n.optString("name"), n.optString("group"), n.optInt("latencyMs"))
                    },
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveProfiles(context: Context, list: List<ProxyProfile>) {
        val arr = JSONArray()
        list.forEach { p ->
            val nodesArr = JSONArray()
            p.nodes.forEach { n ->
                nodesArr.put(JSONObject().put("name", n.name).put("group", n.group).put("latencyMs", n.latencyMs))
            }
            arr.put(
                JSONObject()
                    .put("url", p.url)
                    .put("name", p.name)
                    .put("raw", p.raw)
                    .put("updatedAt", p.updatedAt)
                    .put("expiresAt", p.expiresAt ?: "")
                    .put("nodes", nodesArr)
            )
        }
        prefs(context).edit().putString(KEY_PROFILES, arr.toString()).apply()
    }

    /** The picked node. A node that no profile has any more resolves to the first one, so the switch is never blank. */
    fun selected(context: Context): String? =
        prefs(context).getString(KEY_SELECTED, null)?.takeIf { it.isNotBlank() }

    fun select(context: Context, name: String?) {
        prefs(context).edit().putString(KEY_SELECTED, name ?: "").apply()
    }

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun mixedPort(context: Context): Int = prefs(context).getInt(KEY_MIXED_PORT, DEFAULT_MIXED_PORT)

    fun apiPort(context: Context): Int = prefs(context).getInt(KEY_API_PORT, DEFAULT_API_PORT)

    fun setPorts(context: Context, mixed: Int, api: Int) {
        prefs(context).edit().putInt(KEY_MIXED_PORT, mixed).putInt(KEY_API_PORT, api).apply()
    }

    /** The proxy URL agents are told about. Loopback: mihomo listens on this phone only. */
    fun localProxyUrl(context: Context): String = "http://127.0.0.1:${mixedPort(context)}"
}

/** The picked node, the running state and the log: what the proxy screen draws. */
data class ProxyUiState(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val selectedNode: String? = null,
    val selectedGroup: String = "",
    val mixedPort: Int = ProxyStore.DEFAULT_MIXED_PORT,
    val apiPort: Int = ProxyStore.DEFAULT_API_PORT,
    val log: List<String> = emptyList(),
    val busy: Boolean = false,
    val error: String? = null,
)

/** Shared with the foreground service, so a node switch made on the screen shows up in the notification too. */
object ProxyStatus {
    private val _state = MutableStateFlow(ProxyUiState())
    val state: StateFlow<ProxyUiState> = _state.asStateFlow()

    fun update(block: (ProxyUiState) -> ProxyUiState) {
        _state.value = block(_state.value)
    }

    fun appendLog(line: String) {
        if (line.isBlank()) return
        _state.value = _state.value.copy(
            log = (_state.value.log + line).takeLast(MAX_LINES)
        )
    }

    fun clearLog() {
        _state.value = _state.value.copy(log = emptyList())
    }

    private const val MAX_LINES = 500
}
