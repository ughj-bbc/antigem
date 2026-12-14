package ai.antigem.ui.settings

import ai.antigem.data.proxy.MihomoController
import ai.antigem.data.proxy.ProxyService
import ai.antigem.data.proxy.ProxyStatus
import ai.antigem.data.proxy.ProxyStore
import ai.antigem.data.proxy.SubscriptionFetcher
import ai.antigem.i18n.L
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Settings → Proxy: the built-in node subscription and the on/off switch.
 *
 * Deliberately one screen. A subscription is imported, a node is picked, the log is here when something fails;
 * splitting those across pages would only add taps between the user and the four things they do.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun ProxySettingsScreen(cardBg: androidx.compose.ui.graphics.Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val state by ProxyStatus.state.collectAsState()

    var profiles by remember { mutableStateOf(ProxyStore.profiles(context)) }
    var selected by remember { mutableStateOf(ProxyStore.selected(context)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }

    val profile = profiles.firstOrNull()
    val groups = remember(profile) {
        profile?.nodes?.groupBy { it.group.ifBlank { "—" } }?.toList() ?: emptyList()
    }

    // The switch starts or stops the core; the service owns the process so it survives leaving this screen.
    fun setEnabled(on: Boolean) {
        busy = true
        error = null
        ProxyStore.setEnabled(context, on)
        if (on) ProxyService.start(context) else ProxyService.stop(context)
        scope.launch {
            // The service reports through ProxyStatus; give the start attempt time to fail before clearing busy.
            kotlinx.coroutines.delay(1_500)
            busy = false
            if (on && !ProxyStatus.state.value.running) {
                error = ProxyStatus.state.value.error ?: "启动失败，看日志"
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        // ── 总开关 ──
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = cardBg,
            border = cardBorder,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (state.running) L.settings.proxy.enabled else L.settings.proxy.disabled,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                        color = AppColors.onBackground,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            selected == null -> L.settings.proxy.noNode
                            else -> L.settings.proxy.currentNode(selected ?: "")
                        },
                        fontSize = 12.sp,
                        color = AppColors.textSecondary,
                    )
                }
                Switch(
                    checked = state.running,
                    enabled = !busy && profile != null,
                    onCheckedChange = { setEnabled(it) },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // ── 订阅 ──
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = cardBg,
            border = cardBorder,
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                if (profile == null) {
                    Text(L.settings.proxy.noSubscription, fontSize = 13.sp, color = AppColors.textSecondary)
                } else {
                    Text(profile.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = AppColors.onBackground)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        L.settings.proxy.nodeCount(profile.nodes.size, groups.size) +
                            (profile.expiresAt?.let { "  ·  " + L.settings.proxy.expires(it) } ?: ""),
                        fontSize = 11.sp,
                        color = AppColors.textSecondary,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (profile != null) {
                        OutlinedButton(
                            onClick = {
                                busy = true
                                scope.launch {
                                    val r = SubscriptionFetcher.fetch(context, profile.url)
                                    r.onSuccess { fresh ->
                                        profiles = listOf(fresh)
                                        ProxyStore.saveProfiles(context, profiles)
                                        if (selected == null || fresh.nodes.none { it.name == selected }) {
                                            selected = fresh.nodes.firstOrNull()?.name
                                            ProxyStore.select(context, selected)
                                        }
                                    }.onFailure { error = it.message }
                                    busy = false
                                }
                            },
                            enabled = !busy && profile.url.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        ) { Text(L.settings.proxy.update, fontSize = 12.sp) }
                    }
                    Button(
                        onClick = { showImport = true },
                        modifier = Modifier.weight(1f),
                    ) { Text(L.settings.proxy.import, fontSize = 12.sp) }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // ── 节点 ──
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(L.settings.proxy.nodes, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = AppColors.textSecondary)
            Spacer(Modifier.weight(1f))
            if (profile != null) {
                Text("${profile.nodes.size}", fontSize = 11.sp, color = AppColors.textSecondary)
            }
        }
        Spacer(Modifier.height(8.dp))

        groups.forEach { (groupName, nodes) ->
                Text(
                    groupName,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 4.dp),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = AppColors.textSecondary,
                )
                nodes.forEach { node ->
                    NodeRow(
                        name = node.name,
                        latency = node.latencyMs,
                        selected = node.name == selected,
                        enabled = !busy,
                        onClick = {
                            selected = node.name
                            ProxyStore.select(context, node.name)
                            if (state.running) {
                                scope.launch {
                                    val r = MihomoController.selectNode(
                                        ProxyStore.apiPort(context),
                                        node.group.ifBlank { "PROXY" },
                                        node.name,
                                    )
                                    r.onFailure { error = it.message }
                                }
                            }
                        },
                    )
                }
        }

        if (error != null) {
            Spacer(Modifier.height(8.dp))
            Text(error!!, fontSize = 11.sp, color = AppColors.danger)
        }

        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val allGroups = groups.map { it.first }
                    if (allGroups.isEmpty()) return@OutlinedButton
                    busy = true
                    scope.launch {
                        // Every group is measured: a node the user cannot see a number for looks broken.
                        val merged = mutableMapOf<String, Int>()
                        allGroups.forEach { g ->
                            merged.putAll(MihomoController.latencies(ProxyStore.apiPort(context), g))
                        }
                        if (merged.isNotEmpty()) {
                            profiles = profiles.map { p ->
                                p.copy(nodes = p.nodes.map { n -> n.copy(latencyMs = merged[n.name] ?: n.latencyMs) })
                            }
                            ProxyStore.saveProfiles(context, profiles)
                        }
                        busy = false
                    }
                },
                enabled = !busy && state.running && groups.isNotEmpty(),
                modifier = Modifier.weight(1f),
            ) { Text(L.settings.proxy.speedTest, fontSize = 12.sp) }

            OutlinedButton(
                onClick = { showLog = true },
                modifier = Modifier.weight(1f),
            ) { Text(L.settings.proxy.log, fontSize = 12.sp) }
        }
        Spacer(Modifier.height(16.dp))
    }

    // ── 导入抽屉 ──
    if (showImport) {
        ModalBottomSheet(onDismissRequest = { showImport = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                Text(L.settings.proxy.importTitle, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(L.settings.proxy.importHint, fontSize = 11.sp, color = AppColors.textSecondary)
                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = pasteText,
                    onValueChange = { pasteText = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(L.settings.proxy.pasteLink, fontSize = 12.sp) },
                    placeholder = { Text("https://…", fontSize = 12.sp) },
                    singleLine = false,
                    maxLines = 3,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            clipboard.getText()?.text?.let { pasteText = it.trim() }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("剪贴板", fontSize = 12.sp) }
                    Button(
                        onClick = {
                            val url = pasteText.trim()
                            if (url.isBlank()) return@Button
                            busy = true
                            scope.launch {
                                val r = SubscriptionFetcher.fetch(context, url)
                                r.onSuccess { fresh ->
                                    profiles = listOf(fresh)
                                    ProxyStore.saveProfiles(context, profiles)
                                    selected = fresh.nodes.firstOrNull()?.name
                                    ProxyStore.select(context, selected)
                                    showImport = false
                                    pasteText = ""
                                }.onFailure { error = L.settings.proxy.importFailed(it.message ?: "") }
                                busy = false
                            }
                        },
                        enabled = pasteText.isNotBlank() && !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text(L.common.save, fontSize = 12.sp) }
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    L.settings.proxy.fromFileHint,
                    fontSize = 11.sp,
                    color = AppColors.textSecondary,
                )
            }
        }
    }

    // ── 日志 ──
    if (showLog) {
        ModalBottomSheet(onDismissRequest = { showLog = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(L.settings.proxy.log, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { ProxyStatus.clearLog() }) {
                        Text(L.settings.proxy.clearLog, fontSize = 12.sp)
                    }
                }
                Text(
                    L.settings.proxy.logHint,
                    fontSize = 11.sp,
                    color = AppColors.textSecondary,
                )
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .background(AppColors.codeBg, RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    val lines = state.log
                    LazyColumn {
                        items(lines) { line ->
                            Text(
                                line,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                color = AppColors.codeText,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeRow(
    name: String,
    latency: Int,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val latencyColor = when {
        latency <= 0 -> AppColors.textSecondary
        latency < 60 -> AppColors.success
        latency < 100 -> AppColors.warning
        else -> AppColors.danger
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .background(
                if (selected) AppColors.fill else androidx.compose.ui.graphics.Color.Transparent,
                RoundedCornerShape(10.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick, enabled = enabled)
        Spacer(Modifier.width(4.dp))
        Text(
            name,
            modifier = Modifier.weight(1f),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (selected) AppColors.onBackground else AppColors.textSecondary,
        )
        if (latency > 0) {
            Text("${latency} ms", fontSize = 11.sp, color = latencyColor)
        }
    }
}
