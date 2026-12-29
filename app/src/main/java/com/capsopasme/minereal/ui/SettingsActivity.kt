package com.capsopasme.minereal.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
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
import com.capsopasme.minereal.core.LogRedactor
import com.capsopasme.minereal.data.Settings
import com.capsopasme.minereal.data.Store
import com.capsopasme.minereal.vpn.BackgroundExemption
import com.capsopasme.minereal.vpn.BoxFiles
import com.capsopasme.minereal.vpn.KillSwitch
import com.capsopasme.minereal.vpn.PrivateDns
import java.io.RandomAccessFile

/**
 * 设置页。所有修改立即写盘，但只在离开页面时触发一次重载（连续切换多个开关只重建一次）。
 */
class SettingsActivity : ComponentActivity() {

    private var settings by mutableStateOf(Settings())
    private var initial = Settings()
    private var ignoringBattery by mutableStateOf(false)
    private var privateDns by mutableStateOf<PrivateDns.Mode>(PrivateDns.Mode.Off)
    private var privateDnsBusy by mutableStateOf(false)
    private var privateDnsMessage by mutableStateOf<String?>(null)
    private var exemptionBusy by mutableStateOf(false)
    private var exemptionMessage by mutableStateOf<String?>(null)
    private var killSwitchBusy by mutableStateOf(false)
    private var killSwitchMessage by mutableStateOf<String?>(null)
    private var pageResumed = false
    /** 上次应用改动之后，用户重新打开过断网保护（见 [Settings.needsReload]）。 */
    private var killSwitchReenabled = false
    private lateinit var client: VpnClient

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setRecentsScreenshotEnabled(false) // 内核日志可能在屏幕上：不进最近任务的缩略图，主动截屏不受影响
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
        privateDns = PrivateDns.mode(this)
    }

    override fun onPause() {
        super.onPause()
        pageResumed = false
        applyChanges()
    }

    private fun applyChanges() {
        val reenabled = killSwitchReenabled
        killSwitchReenabled = false
        if (!settings.needsReload(initial, reenabled) { KillSwitch.isConfirmed(this) }) return
        val debugTurnedOff = initial.debugLog && !settings.debugLog
        initial = settings
        client.reload()
        // 关掉断网保护时 VPN 还在、离开本页前却意外退出了：没有服务来移除规则，这里补上
        if (!settings.killSwitch && !killSwitchBusy && !client.serviceRunning() && KillSwitch.isActive(this)) removeLeftoverRules()
        // 正在运行时由服务在重载中重新开始日志；没在运行就没人处理，访问记录会一直留到下次连接
        if (debugTurnedOff && !client.serviceRunning()) runCatching { BoxFiles.logFile(this).delete() }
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

    /** 用 root 关闭系统的私人 DNS。只在用户点击时执行。 */
    private fun turnOffPrivateDns() {
        if (privateDnsBusy) return
        privateDnsBusy = true
        privateDnsMessage = null
        Thread({
            val r = PrivateDns.turnOff()
            runOnUiThread {
                privateDnsBusy = false
                // 以命令结果为准：系统把改动应用到各网络要一小会儿，马上去读可能还是旧状态
                if (r.ok) privateDns = PrivateDns.Mode.Off else privateDnsMessage = r.message
            }
        }, "private-dns-off").start()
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

    /**
     * VPN 运行时本页只保存设置，规则由服务在离开本页的重载中写入或移除。不能在这里先删：
     * 关掉又重新打开时设置和进来时一样、不会重载，开关显示已打开，内核里却没有任何规则。
     */
    private fun setKillSwitch(on: Boolean) {
        if (killSwitchBusy) return
        killSwitchMessage = null
        if (on) {
            enableKillSwitch()
        } else if (update { it.copy(killSwitch = false) } && !client.serviceRunning()) {
            // 没有服务来移除：VPN 意外退出后可能有残留规则
            removeLeftoverRules()
        }
    }

    /** 先确认有 root 才打开。 */
    private fun enableKillSwitch() {
        killSwitchBusy = true
        Thread({
            val r = KillSwitch.checkRoot()
            runOnUiThread {
                killSwitchBusy = false
                if (!r.ok) {
                    killSwitchMessage = r.message
                } else if (update { it.copy(killSwitch = true) }) {
                    killSwitchReenabled = true
                    // root 检查最长 10 秒：结果回来时用户可能已经离开本页（onPause 那次重载已经过去），这里补上
                    if (!pageResumed) applyChanges()
                }
            }
        }, "killswitch-check").start()
    }

    /** 只在 VPN 没有运行时调用。 */
    private fun removeLeftoverRules() {
        killSwitchBusy = true
        Thread({
            val r = KillSwitch.remove(applicationContext)
            runOnUiThread {
                killSwitchBusy = false
                if (!r.ok) killSwitchMessage = r.message
            }
        }, "killswitch-remove").start()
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
            putExtra("package_label", "MineReal")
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
     * 先脱敏（见 [LogRedactor]），并把剪贴内容标为敏感（不显示预览、不进历史）。
     */
    private fun copyText(text: String) {
        val clip = ClipData.newPlainText("MineReal log", LogRedactor.redact(text, Store.load(this).nodes))
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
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
                    if (settings.bypassLan) "投屏、局域网传输不受影响" else "走代理的应用连不上局域网设备；内网地址也不会发到节点",
                    settings.bypassLan,
                ) { v -> update { it.copy(bypassLan = v) } }
                Hairline()
                SwitchRow(
                    "服务端支持 IPv6",
                    "关闭时 IPv6 在本机直接拒绝，防止绕过代理",
                    settings.ipv6,
                ) { v -> update { it.copy(ipv6 = v) } }
                Hairline(inset = 0.dp)
                PrivateDnsNote()

                SectionLabel("国内 IP")
                Segmented(listOf(false, true), settings.chinaDirect, { if (it) "直连" else "拦截" }) { direct ->
                    update { it.copy(chinaDirect = direct) }
                }
                Note(
                    if (settings.chinaDirect) {
                        "走代理的应用访问国内 IP 时不经过节点，用真实 IP 直接连接。同时联系国内外的网页或应用，有可能把真实 IP 和节点对上号。"
                    } else {
                        "走代理的应用访问国内 IP 时直接拒绝，流量不会经节点绕回国内。要看国内网站，请用没有勾选的浏览器。"
                    },
                )
                Note("只看目标 IP，不看域名：不少国内网站在境外也有服务器，经节点解析会得到境外 IP，这部分照常走节点，所以有的能打开、有的显示不全。")

                SectionLabel("断网保护")
                Hairline(inset = 0.dp)
                SwitchRow(
                    "断网保护（需要 root）",
                    if (killSwitchBusy) "正在检查 root…" else "VPN 意外断开时白名单应用断网，不会用真实 IP 直连；手动断开时自动解除。同时禁止白名单外的应用借 VPN 网卡走代理",
                    settings.killSwitch,
                ) { v -> setKillSwitch(v) }
                Hairline(inset = 0.dp)
                killSwitchMessage?.let { Note(it, warn = true) }
                Note("建议同时打开下方「始终开启的 VPN」，进程被结束后由系统立即重连。开机到连上之前的几秒不受保护。" +
                    "卸载本应用前请先断开 VPN，否则白名单应用会一直断网到下次重启。")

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
                    "仅排查问题时打开：会增加耗电，并记下访问过的域名。离开本页后生效，关闭时清除",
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

    /** 私人 DNS 没关时的提示和一键关闭。自动模式只有开着断网保护时才有影响。 */
    @Composable
    private fun PrivateDnsNote() {
        val text = when (val mode = privateDns) {
            PrivateDns.Mode.Off -> return
            is PrivateDns.Mode.Strict ->
                "私人 DNS 为严格模式（${mode.server}）：白名单应用的域名查询直接发给它，不经过本应用的远端 DNS；" +
                    "VPN 意外断开时，断网保护也拦不住这部分查询" +
                    if (settings.chinaDirect) "" else "。如果它是国内的服务器，会被下面的「国内 IP：拦截」挡住，白名单应用将打不开任何网站"
            PrivateDns.Mode.Auto -> {
                if (!settings.killSwitch) return
                "私人 DNS 为「自动」：VPN 意外断开后，系统代发的加密查询断网保护拦不住，白名单应用的域名会发给当前网络的解析器"
            }
        }
        Note("$text。建议关闭。", warn = true)
        DetailRow(
            "关闭私人 DNS（需要 root）",
            if (privateDnsBusy) "正在执行…" else privateDnsMessage ?: "对所有应用生效，随时可以在系统设置里改回来",
            warn = privateDnsMessage != null,
            onClick = ::turnOffPrivateDns,
        )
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
