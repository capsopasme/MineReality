package com.capsopasme.minereality.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as SystemSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.capsopasme.minereality.data.Settings
import com.capsopasme.minereality.data.Store
import com.capsopasme.minereality.vpn.BoxFiles
import java.io.RandomAccessFile

/**
 * 设置页。所有修改立即写盘，但只在离开页面时触发一次重载（连续切换多个开关只重建一次）。
 */
class SettingsActivity : ComponentActivity() {

    private var settings by mutableStateOf(Settings())
    private var initial = Settings()
    private var ignoringBattery by mutableStateOf(false)
    private var strictPrivateDns by mutableStateOf<String?>(null)
    private lateinit var client: VpnClient

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        settings = Store.load(this).settings
        initial = settings
        client = VpnClient(applicationContext) { _, _ -> }
        setContent { AppTheme { SettingsScreen() } }
    }

    override fun onStart() {
        super.onStart()
        client.bind()
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置返回时刷新状态
        ignoringBattery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        strictPrivateDns = detectStrictPrivateDns()
    }

    override fun onPause() {
        super.onPause()
        if (settings != initial) {
            initial = settings
            client.reload()
        }
    }

    override fun onStop() {
        client.unbind()
        super.onStop()
    }

    private fun update(transform: (Settings) -> Settings) {
        settings = Store.update(this) { it.copy(settings = transform(it.settings)) }.settings
    }

    /** 严格模式的私人 DNS 会以 DoT 形式走代理，看不到域名，返回服务器名用于提示。 */
    private fun detectStrictPrivateDns(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        return networks.firstNotNullOfOrNull { cm.getLinkProperties(it)?.privateDnsServerName }
    }

    private fun requestIgnoreBattery() {
        @SuppressLint("BatteryLife")
        val intent = Intent(SystemSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        launch(intent, Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    /** HyperOS 的「省电策略」页；不同版本组件名可能变化，失败时退回应用详情页。 */
    private fun openPowerPolicy() {
        val miui = Intent().apply {
            component = ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
            putExtra("package_name", packageName)
            putExtra("package_label", "MineReality")
        }
        launch(miui, appDetails())
    }

    private fun appDetails() = Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))

    private fun launch(primary: Intent, fallback: Intent) {
        try {
            startActivity(primary)
        } catch (e: Exception) {
            runCatching { startActivity(fallback) }
        }
    }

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

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun SettingsScreen() {
        var showLog by remember { mutableStateOf(false) }
        Scaffold(topBar = { TopAppBar(title = { Text("设置") }) }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
                Section("连接")
                SwitchRow(
                    "服务端支持 IPv6",
                    "关闭时 IPv6 流量在本机直接拒绝、DNS 只返回 IPv4，防止绕过代理",
                    settings.ipv6,
                ) { v -> update { it.copy(ipv6 = v) } }
                SwitchRow(
                    "屏蔽 QUIC",
                    "让浏览器和视频应用改用 TCP；经 VLESS 隧道的 QUIC 更慢也更费电",
                    settings.blockQuic,
                ) { v -> update { it.copy(blockQuic = v) } }
                SwitchRow(
                    "局域网不走代理",
                    "私有地址在系统路由层排除，投屏、局域网传输不受影响",
                    settings.bypassLan,
                ) { v -> update { it.copy(bypassLan = v) } }
                Column(Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
                    Text("TCP 保活", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "到节点的连接空闲多久后开始探测。调大可减少锁屏时的基带唤醒；" +
                            "若锁屏后推送变慢或长连接断开，再调回 5 分钟",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row {
                        listOf(5, 10, 15, 30).forEach { m ->
                            FilterChip(
                                selected = settings.keepAliveMinutes == m,
                                onClick = { update { it.copy(keepAliveMinutes = m) } },
                                label = { Text("$m 分钟") },
                                modifier = Modifier.padding(end = 8.dp),
                            )
                        }
                    }
                }
                strictPrivateDns?.let { server ->
                    Hint("检测到私人 DNS 为严格模式（$server）。仍可正常使用，但建议在系统设置中改为「自动」或关闭，以免多一层加密开销。")
                }

                Section("后台与自启（HyperOS）")
                ActionRow(
                    "忽略电池优化",
                    if (ignoringBattery) "已忽略" else "未忽略：深度休眠时可能被限制网络",
                    warn = !ignoringBattery,
                    onClick = ::requestIgnoreBattery,
                )
                ActionRow(
                    "省电策略",
                    "在打开的页面中选择「无限制」",
                    onClick = ::openPowerPolicy,
                )
                ActionRow(
                    "自启动与应用详情",
                    "允许自启动；在最近任务中给本应用加锁可进一步避免被清理",
                    onClick = { launch(appDetails(), appDetails()) },
                )
                ActionRow(
                    "始终开启的 VPN",
                    "在系统 VPN 设置里为 MineReality 打开「始终开启」：开机自动连接，进程意外退出后由系统拉起。" +
                        "不要同时给其他 VPN 应用开启。",
                    onClick = { launch(Intent(SystemSettings.ACTION_VPN_SETTINGS), Intent(SystemSettings.ACTION_WIRELESS_SETTINGS)) },
                )

                Section("诊断")
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("详细日志", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "仅排查问题时打开，会增加耗电；离开本页后生效",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { showLog = true }) { Text("查看") }
                    Switch(checked = settings.debugLog, onCheckedChange = { v -> update { it.copy(debugLog = v) } })
                }
            }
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
                confirmButton = { TextButton(onClick = { copyText(content) }) { Text("复制") } },
                dismissButton = {
                    Row {
                        TextButton(onClick = { content = readLog() }) { Text("刷新") }
                        TextButton(onClick = { showLog = false }) { Text("关闭") }
                    }
                },
            )
        }
    }

    @Composable
    private fun Section(title: String) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 4.dp),
        )
    }

    @Composable
    private fun SwitchRow(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }

    @Composable
    private fun ActionRow(title: String, summary: String, warn: Boolean = false, onClick: () -> Unit) {
        Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp), color = Color.Transparent)
    }

    @Composable
    private fun Hint(text: String) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
        )
    }
}
