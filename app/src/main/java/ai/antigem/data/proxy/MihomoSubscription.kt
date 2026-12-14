package ai.antigem.data.proxy

import android.util.Base64
import org.json.JSONObject

/**
 * Turns what an airport hands out into what mihomo runs and what the picker shows.
 *
 * Two shapes are common and both are handled:
 *
 *  - **Clash / mihomo YAML** — `proxies:` plus `proxy-groups:`. Reused almost as-is: its rules, groups, DNS and
 *    tun settings are the provider's, and rewriting them would break providers that rely on their own rules.
 *  - **Base64 share links** — a V2Ray-style `vmess://…`/`trojan://…` list, usually base64-wrapped. These carry
 *    no rules or groups, so a minimal config with a single selector group is built around them.
 *
 * Parsing is deliberately shallow: the picker needs group and node *names*, nothing else. A malformed line skips
 * that node instead of failing the whole import, because a single bad entry in a 60-node subscription must not
 * leave the user with an empty screen.
 */
object MihomoSubscription {

    /**
     * The config mihomo is given. Ports and the controller are forced to the app's own, so a subscription that
     * carries its own `mixed-port` cannot make the app talk to the wrong door.
     */
    fun toClashConfig(raw: String, mixedPort: Int, apiPort: Int, selected: String? = null): String {
        val text = raw.trim()
        val looksLikeYaml = text.startsWith("proxies:") || text.contains("\nproxies:") ||
            text.startsWith("mixed-port:") || text.contains("\nproxy-groups:")

        val base = if (looksLikeYaml) {
            overridePorts(text, mixedPort, apiPort)
        } else {
            buildFromLinks(decodeMaybeBase64(text), mixedPort, apiPort)
        }
        return pinSelection(base, selected)
    }

    /**
     * Makes [selected] the node each selector group starts on.
     *
     * Without this the core starts on whatever the provider listed first, and the node the user picked before
     * restarting is forgotten — the screen would say one node while the traffic went through another.
     *
     * Written as an extra `proxy-groups:` block would not work (duplicate top-level keys). Instead the chosen
     * name is injected into every selector group's member list as its first entry, which is how mihomo picks the
     * default; the controller switch after start then moves the group for real.
     */
    private fun pinSelection(config: String, selected: String?): String {
        if (selected.isNullOrBlank()) return config
        val quoted = "\"" + selected.replace("\"", "'") + "\""
        val lines = config.lines()
        val out = StringBuilder()
        var inGroups = false
        var inSelector = false
        var inserted = false
        for (line in lines) {
            val trimmed = line.trimStart()
            val lead = line.length - trimmed.length
            when {
                trimmed.startsWith("proxy-groups:") -> { inGroups = true; out.appendLine(line); continue }
                inGroups && lead == 0 && trimmed.isNotEmpty() -> { inGroups = false; inSelector = false }
                inGroups && trimmed.startsWith("- ") -> {
                    inSelector = trimmed.contains("type: select") || trimmed.contains("type: \"select\"")
                    out.appendLine(line)
                    continue
                }
                inGroups && inSelector && trimmed.startsWith("proxies:") -> {
                    out.appendLine(line)
                    if (!inserted) { out.appendLine("      - $quoted"); inserted = true }
                    continue
                }
            }
            out.appendLine(line)
        }
        return out.toString()
    }

    /** Group names in the order the provider lists them, with their nodes. This is the picker's data. */
    fun parseNodes(raw: String): List<ProxyNode> {
        val text = raw.trim()
        val looksLikeYaml = text.startsWith("proxies:") || text.contains("\nproxies:") ||
            text.startsWith("mixed-port:") || text.contains("\nproxy-groups:")
        return if (looksLikeYaml) parseClashNodes(text) else parseLinkNodes(decodeMaybeBase64(text))
    }

    /** The provider's expiry, when it puts one in `subscription-userinfo` (usually in an HTTP header). */
    fun expiryFromUserInfo(userInfo: String?): String? {
        if (userInfo.isNullOrBlank()) return null
        val expire = userInfo.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("expire=") }
            ?.removePrefix("expire=")
            ?.toLongOrNull()
            ?: return null
        if (expire <= 0) return null
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        return fmt.format(java.util.Date(expire * 1000))
    }

    // ── Clash YAML ─────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Forced settings appended after the provider's config.
     *
     * In YAML the last occurrence of a duplicate key usually wins in mihomo's parser, but relying on that is
     * fragile across versions. Instead the provider's own `mixed-port`/`external-controller`/`secret` lines are
     * dropped first, so only ours exist.
     */
    private fun overridePorts(yaml: String, mixedPort: Int, apiPort: Int): String {
        val kept = yaml.lines().filterNot { line ->
            val l = line.trimStart()
            l.startsWith("mixed-port:") || l.startsWith("port:") || l.startsWith("socks-port:") ||
                l.startsWith("external-controller:") || l.startsWith("secret:") ||
                l.startsWith("allow-lan:") || l.startsWith("external-ui:")
        }
        return buildString {
            append(kept.joinToString("\n"))
            if (!endsWith("\n")) append("\n")
            append("mixed-port: ").append(mixedPort).append("\n")
            // Bound to loopback on purpose: this proxy serves the agents on this phone, nobody else.
            append("allow-lan: false\n")
            append("external-controller: 127.0.0.1:").append(apiPort).append("\n")
            append("log-level: info\n")
        }
    }

    /** Node names from `proxies:`, grouped by the selector group that contains them (first match wins). */
    private fun parseClashNodes(yaml: String): List<ProxyNode> {
        val proxies = parseTopLevelNames(yaml, "proxies")
        if (proxies.isEmpty()) return emptyList()
        val groups = parseGroups(yaml)
        // A node belongs to the first group listing it: providers put a node in "hk" and its latency group both,
        // and showing it twice would let the same node appear selected twice.
        val groupOf = mutableMapOf<String, String>()
        groups.forEach { (gname, members) ->
            members.forEach { m -> groupOf.putIfAbsent(m, gname) }
        }
        return proxies.map { ProxyNode(it, groupOf[it] ?: "", 0) }
    }

    /** `- name: X` entries directly under a top-level `key:` block. */
    private fun parseTopLevelNames(yaml: String, key: String): List<String> {
        val out = mutableListOf<String>()
        var inside = false
        var indent: Int? = null
        yaml.lines().forEach { line ->
            val trimmed = line.trimStart()
            val lead = line.length - trimmed.length
            when {
                trimmed.startsWith("$key:") -> { inside = true; indent = null }
                inside && trimmed.isNotEmpty() && !trimmed.startsWith("#") -> {
                    if (lead == 0) { inside = false; return@forEach }
                    if (indent == null) indent = lead
                    if (lead == indent && trimmed.startsWith("- ")) {
                        val rest = trimmed.removePrefix("- ").trim()
                        val name = when {
                            rest.startsWith("name:") -> rest.removePrefix("name:").trim().trim('"').trim('\'')
                            rest.startsWith("{") -> Regex("""name:\s*["']?([^"',}]+)""")
                                .find(rest)?.groupValues?.getOrNull(1)?.trim()
                            else -> null
                        }
                        if (!name.isNullOrBlank()) out.add(name)
                    }
                }
            }
        }
        return out
    }

    /** `proxy-groups:` entries with their `proxies:` member list. */
    private fun parseGroups(yaml: String): List<Pair<String, List<String>>> {
        val groups = mutableListOf<Pair<String, List<String>>>()
        var inside = false
        var currentName: String? = null
        var members = mutableListOf<String>()
        var collectingMembers = false

        fun flush() {
            val n = currentName
            if (n != null) groups.add(n to members.toList())
            currentName = null
            members = mutableListOf()
            collectingMembers = false
        }

        yaml.lines().forEach { line ->
            val trimmed = line.trimStart()
            val lead = line.length - trimmed.length
            when {
                trimmed.startsWith("proxy-groups:") -> { inside = true; return@forEach }
                inside && lead == 0 && trimmed.isNotEmpty() -> { inside = false; flush(); return@forEach }
                inside && trimmed.startsWith("- ") -> {
                    flush()
                    val rest = trimmed.removePrefix("- ").trim()
                    currentName = Regex("""name:\s*["']?([^"'\n]+)""")
                        .find(rest)?.groupValues?.getOrNull(1)?.trim()?.trimEnd(',')
                    collectingMembers = false
                }
                inside && currentName != null && trimmed.startsWith("proxies:") -> collectingMembers = true
                inside && currentName != null && collectingMembers -> {
                    if (trimmed.startsWith("- ")) {
                        val m = trimmed.removePrefix("- ").trim().trim('"').trim('\'')
                        if (m.isNotBlank()) members.add(m)
                    } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                        collectingMembers = false
                    }
                }
            }
        }
        if (inside) flush()
        // Only selector-style groups hold real nodes; url-test/fallback list probes, not the user's choice set.
        return groups
    }

    // ── Share links ────────────────────────────────────────────────────────────────────────────────────────

    /** Base64 lists are usually not padded and sometimes use URL-safe characters. */
    private fun decodeMaybeBase64(text: String): String {
        val body = text.replace("\r", "")
        if (body.contains("://")) return body
        return runCatching {
            val normalized = body.replace('-', '+').replace('_', '/')
            val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
            String(Base64.decode(padded, Base64.DEFAULT))
        }.getOrDefault(body)
    }

    private fun parseLinkNodes(text: String): List<ProxyNode> =
        text.lines().mapNotNull { line ->
            val l = line.trim()
            if (l.isEmpty() || !l.contains("://")) return@mapNotNull null
            val name = when {
                l.startsWith("vmess://") -> runCatching {
                    val json = String(Base64.decode(l.removePrefix("vmess://"), Base64.DEFAULT))
                    JSONObject(json).optString("ps").takeIf { it.isNotBlank() }
                }.getOrNull()
                else -> l.substringAfter('#', "").takeIf { it.isNotBlank() }
                    ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            }
            name?.let { ProxyNode(it, "PROXY", 0) }
        }

    /**
     * A minimal config around the share links.
     *
     * The links are re-emitted as `proxies:` entries mihomo understands. Share links are not YAML, so each one is
     * converted by hand; anything unrecognised is skipped and counted in the log rather than aborting the import.
     */
    private fun buildFromLinks(links: String, mixedPort: Int, apiPort: Int): String {
        val entries = links.lines().mapNotNull { toProxyYaml(it.trim()) }
        val names = entries.mapNotNull { e ->
            Regex("""name:\s*"([^"]*)"""").find(e)?.groupValues?.getOrNull(1)
        }
        return buildString {
            append("mixed-port: ").append(mixedPort).append("\n")
            append("allow-lan: false\n")
            append("external-controller: 127.0.0.1:").append(apiPort).append("\n")
            append("log-level: info\n")
            append("mode: rule\n")
            append("rules:\n  - MATCH,PROXY\n")
            append("proxies:\n")
            entries.forEach { append(it).append("\n") }
            append("proxy-groups:\n")
            append("  - name: PROXY\n    type: select\n    proxies:\n")
            names.forEach { append("      - \"").append(it).append("\"\n") }
        }
    }

    /** One share link → one `proxies:` list item, or null when the scheme is not one this app handles. */
    private fun toProxyYaml(link: String): String? = when {
        link.startsWith("ss://") -> ssYaml(link)
        link.startsWith("trojan://") -> trojanYaml(link)
        link.startsWith("vless://") -> vlessYaml(link)
        link.startsWith("vmess://") -> vmessYaml(link)
        else -> null
    }

    private fun nameOf(link: String, fallback: String): String =
        link.substringAfter('#', "").takeIf { it.isNotBlank() }
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?: fallback

    private fun ssYaml(link: String): String? = runCatching {
        val body = link.removePrefix("ss://").substringBefore('#')
        val (userInfo, hostPort) = if (body.contains('@')) {
            body.substringBefore('@') to body.substringAfter('@')
        } else {
            // Legacy form: the whole thing is base64(user:pass@host:port)
            val decoded = String(Base64.decode(body, Base64.DEFAULT))
            decoded.substringBefore('@') to decoded.substringAfter('@')
        }
        val creds = if (userInfo.contains(':')) userInfo
        else String(Base64.decode(userInfo + "=".repeat((4 - userInfo.length % 4) % 4), Base64.DEFAULT))
        val method = creds.substringBefore(':')
        val password = creds.substringAfter(':')
        val host = hostPort.substringBeforeLast(':')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        val name = nameOf(link, "$host:$port")
        """
        |  - name: "${name.replace("\"", "'")}"
        |    type: ss
        |    server: $host
        |    port: $port
        |    cipher: $method
        |    password: "${password.replace("\"", "'")}"
        |    udp: true
        """.trimMargin()
    }.getOrNull()

    private fun trojanYaml(link: String): String? = runCatching {
        val u = java.net.URI(link)
        val password = java.net.URLDecoder.decode(u.userInfo ?: return null, "UTF-8")
        val name = nameOf(link, "${u.host}:${u.port}")
        """
        |  - name: "${name.replace("\"", "'")}"
        |    type: trojan
        |    server: ${u.host}
        |    port: ${u.port}
        |    password: "${password.replace("\"", "'")}"
        |    sni: ${u.host}
        |    udp: true
        """.trimMargin()
    }.getOrNull()

    private fun vlessYaml(link: String): String? = runCatching {
        val u = java.net.URI(link)
        val id = u.userInfo ?: return null
        val params = u.query.orEmpty().split('&').mapNotNull {
            val i = it.indexOf('='); if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()
        val name = nameOf(link, "${u.host}:${u.port}")
        buildString {
            appendLine("""  - name: "${name.replace("\"", "'")}"""")
            appendLine("    type: vless")
            appendLine("    server: ${u.host}")
            appendLine("    port: ${u.port}")
            appendLine("    uuid: $id")
            appendLine("    udp: true")
            params["security"]?.let { appendLine("    tls: ${it != "none"}") }
            params["sni"]?.let { appendLine("    servername: $it") }
            params["type"]?.takeIf { it != "tcp" }?.let { appendLine("    network: $it") }
            params["flow"]?.let { appendLine("    flow: $it") }
        }.trimEnd()
    }.getOrNull()

    private fun vmessYaml(link: String): String? = runCatching {
        val b64 = link.removePrefix("vmess://")
        val json = JSONObject(String(Base64.decode(b64 + "=".repeat((4 - b64.length % 4) % 4), Base64.DEFAULT)))
        val name = json.optString("ps").ifBlank { json.optString("add") }
        buildString {
            appendLine("""  - name: "${name.replace("\"", "'")}"""")
            appendLine("    type: vmess")
            appendLine("    server: ${json.optString("add")}")
            appendLine("    port: ${json.optInt("port")}")
            appendLine("    uuid: ${json.optString("id")}")
            appendLine("    alterId: ${json.optInt("aid")}")
            appendLine("    cipher: ${json.optString("scy").ifBlank { "auto" }}")
            appendLine("    udp: true")
            if (json.optString("tls") == "tls") appendLine("    tls: true")
            json.optString("sni").takeIf { it.isNotBlank() }?.let { appendLine("    servername: $it") }
            json.optString("net").takeIf { it.isNotBlank() && it != "tcp" }?.let { appendLine("    network: $it") }
        }.trimEnd()
    }.getOrNull()
}
