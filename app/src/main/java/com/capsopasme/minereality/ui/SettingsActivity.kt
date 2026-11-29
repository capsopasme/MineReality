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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
        client = VpnClient(applicationContext) { }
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

    @Composable
    private fun SettingsScreen() {
        val p = LocalPalette.current
        var showLog by remember { mutableStateOf(false) }
        Page(title = "设置", onBack = ::finish) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(bottom = 24.dp),
            ) {
                SectionLabel("连接")
                Hairline(inset = 0.dp)
                SwitchRow(
                    "屏蔽 QUIC",
                    "让浏览器和视频改用 TCP，经隧道更快也更省电",
                    settings.blockQuic,
                ) { v -> update { it.copy(blockQuic = v) } }
                Hairline()
                SwitchRow(
                    "局域网不走代理",
                    "投屏、局域网传输不受影响",
                    settings.bypassLan,
                ) { v -> update { it.copy(bypassLan = v) } }
                Hairline()
                SwitchRow(
                    "服务端支持 IPv6",
                    "关闭时 IPv6 在本机直接拒绝，防止绕过代理",
                    settings.ipv6,
                ) { v -> update { it.copy(ipv6 = v) } }
                Hairline(inset = 0.dp)
                strictPrivateDns?.let { server ->
                    Note("私人 DNS 为严格模式（$server）。可以正常使用，但建议在系统设置里改为「自动」或关闭，省一层加密。")
                }

                SectionLabel("TCP 保活间隔")
                Segmented(listOf(5, 10, 15, 30), settings.keepAliveMinutes, { "$it 分钟" }) { m ->
                    update { it.copy(keepAliveMinutes = m) }
                }
                Note("间隔越长，锁屏时唤醒基带越少。如果锁屏后推送变慢或长连接断开，调回 5 分钟。")

                SectionLabel("后台与自启（HyperOS）")
                Hairline(inset = 0.dp)
                DetailRow(
                    "忽略电池优化",
                    if (ignoringBattery) "已忽略" else "未忽略：深度休眠时可能被限制网络",
                    warn = !ignoringBattery,
                    onClick = ::requestIgnoreBattery,
                )
                Hairline()
                DetailRow("省电策略", "在打开的页面中选择「无限制」", onClick = ::openPowerPolicy)
                Hairline()
                DetailRow("自启动与应用详情", "允许自启动；最近任务里给本应用加锁", onClick = { launch(appDetails(), appDetails()) })
                Hairline()
                DetailRow(
                    "始终开启的 VPN",
                    "开机自动连接，进程意外退出后由系统拉起。不要同时给其他 VPN 开启",
                    onClick = { launch(Intent(SystemSettings.ACTION_VPN_SETTINGS), Intent(SystemSettings.ACTION_WIRELESS_SETTINGS)) },
                )
                Hairline(inset = 0.dp)

                SectionLabel("诊断")
                Hairline(inset = 0.dp)
                SwitchRow(
                    "详细日志",
                    "仅排查问题时打开，会增加耗电；离开本页后生效",
                    settings.debugLog,
                ) { v -> update { it.copy(debugLog = v) } }
                Hairline()
                NavRow("查看内核日志", onClick = { showLog = true })
                Hairline(inset = 0.dp)
            }
        }

        if (showLog) {
            var content by remember { mutableStateOf(readLog()) }
            FlatDialog(
                title = "内核日志",
                onDismiss = { showLog = false },
                confirm = "复制",
                onConfirm = { copyText(content) },
                dismiss = "关闭",
                extra = { TextAction("刷新") { content = readLog() } },
            ) {
                Text(
                    content,
                    style = Type.mono,
                    color = p.text2,
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState(Int.MAX_VALUE)),
                )
            }
        }
    }

    @Composable
    private fun Note(text: String) {
        Text(
            text,
            style = Type.footnote,
            color = LocalPalette.current.text2,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
        )
    }
}
