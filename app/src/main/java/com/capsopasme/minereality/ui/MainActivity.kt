package com.capsopasme.minereality.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.capsopasme.minereality.BuildConfig
import com.capsopasme.minereality.data.Node
import com.capsopasme.minereality.data.Profile
import com.capsopasme.minereality.data.Store
import com.capsopasme.minereality.data.VlessLink
import com.capsopasme.minereality.vpn.BoxFiles
import com.capsopasme.minereality.vpn.VpnState
import java.io.RandomAccessFile

class MainActivity : ComponentActivity() {

    private var vpnState by mutableIntStateOf(VpnState.STOPPED)
    private var vpnError by mutableStateOf<String?>(null)
    private var profile by mutableStateOf(Profile())

    private lateinit var client: VpnClient

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (VpnService.prepare(this) == null) {
            client.start()
        } else {
            vpnError = "未授予 VPN 权限"
        }
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { connect() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        client = VpnClient(applicationContext) { state, error ->
            vpnState = state
            if (state != VpnState.STARTED) vpnError = error
            if (state == VpnState.STARTED) vpnError = null
        }
        profile = Store.load(this)
        handleIntent(intent)
        setContent {
            AppTheme {
                MainScreen(
                    state = vpnState,
                    error = vpnError,
                    profile = profile,
                    onToggle = ::toggle,
                    onSelect = ::select,
                    onDelete = ::delete,
                    onImport = ::importLinks,
                    readClipboard = ::readClipboard,
                    onDebugLog = ::setDebugLog,
                    readLog = ::readLog,
                    copyText = ::copyText,
                    onOpenApps = { startActivity(Intent(this, AppsActivity::class.java)) },
                )
            }
        }
    }

    private val stoppedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            vpnState = VpnState.STOPPED
            vpnError = intent.getStringExtra(VpnState.EXTRA_ERROR)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** 磁贴在没有授权/没有节点时打开本页并带上 ACTION_CONNECT。 */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != ACTION_CONNECT) return
        intent.action = null
        profile = Store.load(this)
        if (vpnState == VpnState.STOPPED && profile.selected != null) requestNotificationThenConnect()
    }

    override fun onStart() {
        super.onStart()
        profile = Store.load(this)
        registerReceiver(stoppedReceiver, IntentFilter(VpnState.ACTION_STOPPED), RECEIVER_NOT_EXPORTED)
        client.bind()
    }

    override fun onStop() {
        client.unbind()
        unregisterReceiver(stoppedReceiver)
        super.onStop()
    }

    private fun toggle() {
        when (vpnState) {
            VpnState.STOPPED -> requestNotificationThenConnect()
            VpnState.STARTED -> client.stop()
            else -> {}
        }
    }

    /** 通知权限只问一次；拒绝也不影响连接（前台服务照常运行，只是通知不可见）。 */
    private fun requestNotificationThenConnect() {
        val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (!granted && !prefs.getBoolean("asked_notification", false)) {
            prefs.edit().putBoolean("asked_notification", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            connect()
        }
    }

    private fun connect() {
        if (profile.selected == null) {
            vpnError = "请先导入节点"
            return
        }
        vpnError = null
        val intent = VpnService.prepare(this)
        if (intent != null) vpnPermission.launch(intent) else client.start()
    }

    private fun select(node: Node) {
        if (node.id == profile.selected?.id) return
        profile = Store.update(this) { it.copy(selectedId = node.id) }
        if (vpnState == VpnState.STARTED) client.reload()
    }

    private fun delete(node: Node) {
        val wasSelected = node.id == profile.selected?.id
        profile = Store.update(this) { p ->
            val rest = p.nodes.filterNot { it.id == node.id }
            p.copy(nodes = rest, selectedId = if (wasSelected) rest.firstOrNull()?.id else p.selectedId)
        }
        if (wasSelected && vpnState == VpnState.STARTED) {
            if (profile.selected != null) client.reload() else client.stop()
        }
    }

    /** 返回给对话框显示的结果文本。 */
    private fun importLinks(text: String): String? {
        val (nodes, errors) = VlessLink.parseAll(text)
        if (nodes.isNotEmpty()) {
            profile = Store.update(this) { p ->
                p.copy(nodes = p.nodes + nodes, selectedId = p.selectedId ?: nodes.first().id)
            }
        }
        return when {
            errors.isEmpty() -> null
            nodes.isEmpty() -> errors.joinToString("\n")
            else -> "已导入 ${nodes.size} 个，${errors.size} 个失败：\n" + errors.joinToString("\n")
        }
    }

    private fun setDebugLog(enabled: Boolean) {
        profile = Store.update(this) { it.copy(settings = it.settings.copy(debugLog = enabled)) }
        if (vpnState == VpnState.STARTED) client.reload()
    }

    /** 读取内核日志最后约 64 KB。 */
    private fun readLog(): String {
        val f = BoxFiles.logFile(this)
        if (!f.exists()) return "（暂无日志）"
        return RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            val start = (len - 64 * 1024).coerceAtLeast(0)
            raf.seek(start)
            val bytes = ByteArray((len - start).toInt())
            raf.readFully(bytes)
            bytes.decodeToString().let { if (start > 0) it.substringAfter('\n') else it }
        }.ifBlank { "（暂无日志）" }
    }

    private fun copyText(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("MineReality log", text))
    }

    companion object {
        const val ACTION_CONNECT = "com.capsopasme.minereality.CONNECT"
    }

    private fun readClipboard(): String =
        getSystemService(ClipboardManager::class.java).primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
}

@Composable
internal fun AppTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    state: Int,
    error: String?,
    profile: Profile,
    onToggle: () -> Unit,
    onSelect: (Node) -> Unit,
    onDelete: (Node) -> Unit,
    onImport: (String) -> String?,
    readClipboard: () -> String,
    onDebugLog: (Boolean) -> Unit,
    readLog: () -> String,
    copyText: (String) -> Unit,
    onOpenApps: () -> Unit,
) {
    var showImport by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Node?>(null) }

    Scaffold(topBar = { TopAppBar(title = { Text("MineReality") }) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            item { StatusCard(state, error, profile.selected, onToggle) }
            item {
                val count = profile.settings.allowedApps.size
                Row(
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenApps).padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("分应用代理", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (count == 0) "未选择应用：所有应用都走代理" else "已选 $count 个应用，其余应用不经过 VPN",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (count == 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("选择", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("节点", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { showImport = true }) { Text("导入") }
                }
            }
            if (profile.nodes.isEmpty()) {
                item {
                    Text(
                        "还没有节点。点击「导入」粘贴 vless:// 链接（TCP + Reality + xtls-rprx-vision）。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    )
                }
            }
            items(profile.nodes, key = { it.id }) { node ->
                NodeRow(
                    node = node,
                    selected = node.id == profile.selected?.id,
                    onSelect = { onSelect(node) },
                    onDelete = { pendingDelete = node },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("详细日志", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "仅排查问题时打开，会增加耗电",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { showLog = true }) { Text("查看") }
                    Switch(checked = profile.settings.debugLog, onCheckedChange = onDebugLog)
                }
            }
            item {
                Text(
                    "MineReality ${BuildConfig.VERSION_NAME} · sing-box ${BuildConfig.SING_BOX_VERSION}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(20.dp),
                )
            }
        }
    }

    if (showImport) {
        ImportDialog(
            onDismiss = { showImport = false },
            onImport = onImport,
            readClipboard = readClipboard,
        )
    }

    if (showLog) {
        var content by remember { mutableStateOf(readLog()) }
        AlertDialog(
            onDismissRequest = { showLog = false },
            title = { Text("内核日志") },
            text = {
                Text(
                    content,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState(Int.MAX_VALUE)),
                )
            },
            confirmButton = {
                TextButton(onClick = { copyText(content) }) { Text("复制") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { content = readLog() }) { Text("刷新") }
                    TextButton(onClick = { showLog = false }) { Text("关闭") }
                }
            },
        )
    }

    pendingDelete?.let { node ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除节点") },
            text = { Text("确定删除「${node.name}」？") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(node)
                    pendingDelete = null
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun StatusCard(state: Int, error: String?, node: Node?, onToggle: () -> Unit) {
    val (label, button) = when (state) {
        VpnState.STARTED -> "已连接" to "断开"
        VpnState.STARTING -> "正在连接…" to "连接中"
        VpnState.STOPPING -> "正在断开…" to "断开中"
        else -> "未连接" to "连接"
    }
    val active = state == VpnState.STARTED
    Card(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(Modifier.padding(20.dp)) {
            Text(label, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                node?.name ?: "未选择节点",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            val enabled = state == VpnState.STOPPED || state == VpnState.STARTED
            if (active) {
                FilledTonalButton(onClick = onToggle, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(button) }
            } else {
                Button(onClick = onToggle, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(button) }
            }
        }
    }
}

@Composable
private fun NodeRow(node: Node, selected: Boolean, onSelect: () -> Unit, onDelete: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onSelect).padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.weight(1f)) {
            Text(node.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${node.address} · ${node.sni}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onDelete) { Text("删除") }
    }
}

@Composable
private fun ImportDialog(onDismiss: () -> Unit, onImport: (String) -> String?, readClipboard: () -> String) {
    var text by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入节点") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        message = null
                    },
                    placeholder = { Text("vless://…（可多行）") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { text = readClipboard() }) { Text("从剪贴板粘贴") }
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank(),
                onClick = {
                    val result = onImport(text)
                    if (result == null) onDismiss() else message = result
                },
            ) { Text("导入") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
