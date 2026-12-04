package com.capsopasme.minereality.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import android.os.PersistableBundle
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
import com.capsopasme.minereality.vpn.BackgroundExemption
import com.capsopasme.minereality.vpn.BoxFiles
import com.capsopasme.minereality.vpn.KillSwitch
import java.io.RandomAccessFile

/**
 * 设置页。所有修改立即写盘，但只在离开页面时触发一次重载（连续切换多个开关只重建一次）。
 */
class SettingsActivity : ComponentActivity() {

    private var settings by mutableStateOf(Settings())
    private var initial = Settings()
    private var ignoringBattery by mutableStateOf(false)
    private var strictPrivateDns by mutableStateOf<String?>(null)
    /** 私人 DNS 为「自动」且可能生效（见 [detectAutoPrivateDns]）。 */
    private var autoPrivateDns by mutableStateOf(false)
    private var exemptionBusy by mutableStateOf(false)
    private var exemptionMessage by mutableStateOf<String?>(null)
    private var killSwitchBusy by mutableStateOf(false)
    private var killSwitchMessage by mutableStateOf<String?>(null)
    private var pageResumed = false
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
        pageResumed = true
        // 从系统设置返回时刷新状态
        ignoringBattery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        strictPrivateDns = detectStrictPrivateDns()
        autoPrivateDns = strictPrivateDns == null && detectAutoPrivateDns()
    }

    override fun onPause() {
        super.onPause()
        pageResumed = false
        if (settings != initial) {
            initial = settings
            client.reload()
        }
    }

    override fun onStop() {
        client.unbind()
        super.onStop()
    }

    /** 读写配置失败时界面保持原样（不能拿空配置把所有开关重置成默认值）。 */
    private fun update(transform: (Settings) -> Settings): Boolean {
        val next = Store.update(this) { it.copy(settings = transform(it.settings)) }
        if (next == null) {
            Toast.makeText(this, "保存失败，请重试", Toast.LENGTH_SHORT).show()
            return false
        }
        settings = next.settings
        return true
    }

    /**
     * 严格模式的私人 DNS：白名单应用的查询由系统以 DoT 直接发给该服务器（经隧道），
     * 不经过本应用的远端 DNS。返回服务器名用于提示。
     */
    private fun detectStrictPrivateDns(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        return networks.firstNotNullOfOrNull { cm.getLinkProperties(it)?.privateDnsServerName }
    }

    /**
     * 「自动」模式的私人 DNS：当前网络的 DNS 支持加密（DoT）时，系统以 AID_DNS 身份代发加密查询。
     * 断网保护按应用 UID 拦截，拦不住这部分——VPN 意外断开后，白名单应用的域名会发给当前网络的解析器。
     * 设置项读不到时（系统限制），退回看底层网络上私人 DNS 是否正在生效。
     */
    private fun detectAutoPrivateDns(): Boolean {
        val mode = runCatching { SystemSettings.Global.getString(contentResolver, "private_dns_mode") }
        // 未设置（null）即系统默认的「自动」
        if (mode.isSuccess) {
            val m = mode.getOrNull()
            if (m == null || m == "opportunistic") return true
            if (m == "off") return false
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        return networks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false &&
                cm.getLinkProperties(n)?.isPrivateDnsActive == true
        }
    }

    /** 用 root 把本应用加回系统 Doze 白名单（HyperOS 电量管家会定期移出）。 */
    private fun restoreExemption() {
        if (exemptionBusy) return
        exemptionBusy = true
        exemptionMessage = null
        Thread({
            val r = BackgroundExemption.restore(applicationContext)
            runOnUiThread {
                exemptionBusy = false
                ignoringBattery = BackgroundExemption.isExempt(this)
                exemptionMessage = if (r.ok) null else r.message
                if (r.ok) Toast.makeText(this, "已恢复", Toast.LENGTH_SHORT).show()
            }
        }, "restore-exemption").start()
    }

    /** 打开前先确认有 root；关闭时立即移除规则（VPN 没在运行时也可能有残留规则）。 */
    private fun setKillSwitch(on: Boolean) {
        if (killSwitchBusy) return
        killSwitchBusy = true
        killSwitchMessage = null
        Thread({
            val r = if (on) KillSwitch.checkRoot() else KillSwitch.remove(applicationContext)
            runOnUiThread {
                killSwitchBusy = false
                if (on && !r.ok) {
                    killSwitchMessage = r.message
                } else {
                    // 连接中时离开本页会重载，按新设置写入或移除规则
                    update { it.copy(killSwitch = on) }
                    if (!r.ok) killSwitchMessage = r.message
                    // root 检查最长 10 秒：结果回来时用户可能已经离开本页（onPause 那次重载已经过去），这里补上
                    if (!pageResumed && settings != initial) {
                        initial = settings
                        client.reload()
                    }
                }
            }
        }, "killswitch-toggle").start()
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

    /** VPN 进程随时可能删除并重建日志（新连接、换节点），读失败按"暂无日志"处理。 */
    private fun readLog(): String = runCatching {
        RandomAccessFile(BoxFiles.logFile(this), "r").use { raf ->
            val len = raf.length()
            val start = (len - 64 * 1024).coerceAtLeast(0)
            raf.seek(start)
            val bytes = ByteArray((len - start).toInt())
            raf.readFully(bytes)
            // 从中间截取时丢掉第一行（可能是半行，也可能截断了多字节字符）
            bytes.decodeToString().let { if (start > 0) it.substringAfter('\n') else it }
        }
    }.getOrDefault("").ifBlank { "（暂无日志）" }

    /**
     * 复制出去的日志会进入输入法和系统的剪贴板历史，甚至被同步到其他设备：
     * 抹掉节点的服务器地址、UUID、公钥和 short id，并把剪贴内容标为敏感（不显示预览、不进历史）。
     */
    private fun copyText(text: String) {
        val clip = ClipData.newPlainText("MineReality log", redact(text))
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    private fun redact(text: String): String {
        val secrets = buildList {
            for (n in Store.load(this@SettingsActivity).nodes) {
                add(n.uuid to "<uuid>")
                add(n.publicKey to "<pbk>")
                add(n.server to "<server>")
                add(n.sni to "<sni>")
                if (n.shortId.length >= 4) add(n.shortId to "<sid>")
            }
        }.filter { it.first.isNotBlank() }.sortedByDescending { it.first.length }
        var out = text
        for ((value, mask) in secrets) out = out.replace(value, mask, ignoreCase = true)
        return out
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
                    Note(
                        "私人 DNS 为严格模式（$server）：白名单应用的域名查询会经隧道直接发给它，不经过本应用的远端 DNS；" +
                            "VPN 意外断开时，断网保护也拦不住这部分查询（加密连接由系统发出，所有应用共用）。" +
                            "建议在系统设置里把私人 DNS 改为「关闭」（「自动」在 VPN 意外断开时同样拦不住）。",
                        warn = true,
                    )
                }

                SectionLabel("断网保护")
                Hairline(inset = 0.dp)
                SwitchRow(
                    "断网保护（需要 root）",
                    if (killSwitchBusy) "正在检查 root…" else "VPN 意外断开时白名单应用断网，不会用真实 IP 直连；手动断开时自动解除。同时禁止白名单外的应用借 VPN 网卡走代理",
                    settings.killSwitch,
                ) { v -> setKillSwitch(v) }
                Hairline(inset = 0.dp)
                killSwitchMessage?.let { Note(it, warn = true) }
                if (settings.killSwitch && autoPrivateDns) {
                    Note(
                        "私人 DNS 为「自动」：当前网络的 DNS 支持加密时，系统会代发加密查询，VPN 意外断开后断网保护拦不住这部分，" +
                            "白名单应用的域名会发给当前网络的解析器。建议在系统设置里把私人 DNS 改为「关闭」。",
                        warn = true,
                    )
                }
                Note("建议同时打开下方「始终开启的 VPN」，进程被结束后由系统立即重连。开机到连上之前的几秒不受保护。")

                SectionLabel("TCP 保活间隔")
                Segmented(listOf(0, 5, 10, 15, 30), settings.keepAliveMinutes, { if (it == 0) "关闭" else "$it 分钟" }) { m ->
                    update { it.copy(keepAliveMinutes = m) }
                }
                Note(
                    "连接空闲满这个时长才发一次探测，对端应答即重新计时。间隔越长，锁屏时唤醒基带越少；" +
                        "「关闭」完全不发，断掉的连接要等应用自己发现。如果锁屏后推送变慢或长连接断开，调回 5 分钟。",
                )

                SectionLabel("后台与自启（HyperOS）")
                Hairline(inset = 0.dp)
                DetailRow(
                    "忽略电池优化",
                    if (ignoringBattery) {
                        "已忽略"
                    } else {
                        "未忽略：HyperOS 电量管家会不定期把应用移出系统白名单，深度休眠时可能断网。点此重新设置"
                    },
                    warn = !ignoringBattery,
                    onClick = ::requestIgnoreBattery,
                )
                if (!ignoringBattery) {
                    Hairline()
                    DetailRow(
                        "一键恢复（需要 root）",
                        if (exemptionBusy) {
                            "正在执行…"
                        } else {
                            exemptionMessage ?: "直接加回系统白名单并解除后台限制。开启断网保护时，每次连接也会自动检查并恢复"
                        },
                        warn = exemptionMessage != null,
                        onClick = ::restoreExemption,
                    )
                }
                Hairline()
                DetailRow("省电策略", "在打开的页面中选择「无限制」", onClick = ::openPowerPolicy)
                Hairline()
                DetailRow("自启动与应用详情", "允许自启动；最近任务里给本应用加锁", onClick = { launch(appDetails(), appDetails()) })
                Hairline()
                DetailRow(
                    "始终开启的 VPN",
                    "开机自动连接，进程意外退出后由系统拉起。不要勾选「屏蔽未使用 VPN 的连接」（会让白名单外的应用和 root 模块断网），也不要同时给其他 VPN 开启",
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
    private fun Note(text: String, warn: Boolean = false) {
        Text(
            text,
            style = Type.footnote,
            color = if (warn) LocalPalette.current.danger else LocalPalette.current.text2,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
        )
    }
}
