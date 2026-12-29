package com.capsopasme.minereal.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.capsopasme.minereal.BuildConfig
import com.capsopasme.minereal.data.Profile
import com.capsopasme.minereal.data.Settings
import com.capsopasme.minereal.data.Store
import com.capsopasme.minereal.vpn.KillSwitch
import com.capsopasme.minereal.vpn.PrivateDns
import com.capsopasme.minereal.vpn.VpnNetworks
import com.capsopasme.minereal.vpn.VpnState
import kotlinx.coroutines.delay

/**
 * 主页：中间一个大开关，下面是节点与分应用两个入口。
 *
 * 省电：界面不可见时（onStop 之后）连接时长停止计时、动画停止，绑定也断开，零后台活动。
 */
class MainActivity : ComponentActivity() {

    private var snapshot by mutableStateOf(VpnSnapshot(VpnState.STOPPED, null, "", 0L))
    private var localError by mutableStateOf<String?>(null)
    private var profile by mutableStateOf(Profile())
    private var onScreen by mutableStateOf(false)
    /** 断网保护规则可能在内核里（VPN 停止时即"断网保护中"）。 */
    private var killSwitchActive by mutableStateOf(false)
    /** 断网保护规则确认已完整生效（连接中为 false 时提示"未生效"）。 */
    private var killSwitchConfirmed by mutableStateOf(false)
    private var lifting by mutableStateOf(false)
    private var privateDns by mutableStateOf<PrivateDns.Mode>(PrivateDns.Mode.Off)
    /** 磁贴要求「打开并连接」，等拿到服务的真实状态后再执行（见 [runPendingConnect]）。 */
    private var pendingConnect = false
    /** 本次可见期间（bind 之后）是否已收到过服务的真实状态；onStop 解绑后失效。 */
    private var stateKnown = false

    private lateinit var client: VpnClient
    private val ui = Handler(Looper.getMainLooper())
    /** 服务最近一次报告的原始状态。 */
    private var serviceSnapshot = VpnSnapshot(VpnState.STOPPED, null, "", 0L)
    private val networkRecheck = Runnable {
        val s = serviceSnapshot
        if (s.state == VpnState.STARTED && snapshot.state == VpnState.STARTED && !VpnNetworks.ownVpnUp(this)) {
            snapshot = s.copy(state = VpnState.STOPPED, error = "VPN 网络已丢失，请重新连接", connectedAt = 0L)
        }
    }

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (VpnService.prepare(this) == null) {
            startVpn()
        } else {
            localError = "未授予 VPN 权限"
        }
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { connect() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setRecentsScreenshotEnabled(false) // 节点名和报错里可能有节点地址：不进最近任务的缩略图，主动截屏不受影响
        client = VpnClient(applicationContext) { s ->
            serviceSnapshot = s
            snapshot = snapshot.then(s)
            // 服务报告已连接、系统里却没有本应用的 VPN 网络：和磁贴一样显示"未连接"，点开关由服务原地重连。
            // 但不在回调当下判定（网络可能还在登记中），宽限期后再核对一次。
            ui.removeCallbacks(networkRecheck)
            if (s.state == VpnState.STARTED && !VpnNetworks.ownVpnUp(this)) {
                ui.postDelayed(networkRecheck, VpnNetworks.GRACE_MS)
            }
            if (s.state != VpnState.STOPPED) localError = null
            refreshKillSwitch()
            stateKnown = true
            runPendingConnect()
        }
        profile = Store.load(this)
        handleIntent(intent)
        setContent {
            AppTheme {
                MainScreen(
                    snapshot = snapshot,
                    error = localError ?: snapshot.error.takeIf { snapshot.state == VpnState.STOPPED },
                    profile = profile,
                    visible = onScreen,
                    killSwitchActive = killSwitchActive,
                    killSwitchConfirmed = killSwitchConfirmed,
                    lifting = lifting,
                    privateDns = privateDns,
                    onLiftKillSwitch = ::liftKillSwitch,
                    onToggle = ::toggle,
                    onOpenNodes = { startActivity(Intent(this, NodesActivity::class.java)) },
                    onOpenApps = { startActivity(Intent(this, AppsActivity::class.java)) },
                    onOpenSettings = { startActivity(Intent(this, SettingsActivity::class.java)) },
                )
            }
        }
    }

    /**
     * 启动失败往往在绑定完成之前就结束了，错误信息靠这条应用内广播补上。
     * 广播是异步的，快速"断开→重连"时上一次的 STOPPED 可能晚于新一次连接到达，不能用它覆盖：
     * - 已经绑上服务时以 AIDL 回调为准；
     * - 还没绑上（新服务正在启动）时，比最近一次"开"更早发生的停止一律丢弃。
     */
    private val stoppedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshKillSwitch()
            if (client.isConnected) return
            if (intent.getLongExtra(VpnState.EXTRA_AT, Long.MAX_VALUE) < client.lastStartAt) return
            snapshot = VpnSnapshot(VpnState.STOPPED, intent.getStringExtra(VpnState.EXTRA_ERROR), snapshot.node, 0L)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /**
     * 磁贴在没有授权/没有节点时经不导出的别名 [CONNECT_ALIAS] 打开本页并带上 ACTION_CONNECT。
     * 本页是导出的（桌面入口），其他应用也能带上同样的 action 直接打开它，所以只认别名。
     */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != ACTION_CONNECT) return
        if (intent.component?.className != CONNECT_ALIAS) {
            intent.action = null
            return
        }
        intent.action = null
        pendingConnect = true
        runPendingConnect()
    }

    /**
     * 不能在收到 intent 时直接看 [snapshot]：onNewIntent 先于 onStart 执行，此时界面已解绑，
     * [snapshot] 可能是进后台前留下的旧"已连接"，会把这次连接请求静默吞掉。
     * 所以等 bind 后拿到真实状态（未运行时 bind 当场报告"未连接"，运行中则等服务推送）再决定。
     */
    private fun runPendingConnect() {
        if (!pendingConnect || !stateKnown) return
        pendingConnect = false
        profile = Store.load(this)
        if (snapshot.state == VpnState.STOPPED) connectOrGuide()
    }

    /** 缺节点或没选应用时带用户去对应的页面，齐了才连接。 */
    private fun connectOrGuide() {
        when {
            profile.selected == null -> startActivity(Intent(this, NodesActivity::class.java))
            !profile.settings.hasTarget -> {
                Toast.makeText(this, "先勾选要走代理的应用", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, AppsActivity::class.java))
            }
            else -> requestNotificationThenConnect()
        }
    }

    override fun onStart() {
        super.onStart()
        onScreen = true
        profile = Store.load(this)
        privateDns = PrivateDns.mode(this)
        refreshKillSwitch()
        registerReceiver(stoppedReceiver, IntentFilter(VpnState.ACTION_STOPPED), RECEIVER_NOT_EXPORTED)
        client.bind()
    }

    override fun onStop() {
        onScreen = false
        stateKnown = false
        // 离开期间可能又从磁贴连接、断开过：回来时不再显示之前的失败原因
        if (snapshot.state == VpnState.STOPPED) snapshot = snapshot.copy(error = null)
        ui.removeCallbacks(networkRecheck)
        client.unbind()
        unregisterReceiver(stoppedReceiver)
        super.onStop()
    }

    private fun toggle() {
        localError = null
        when (snapshot.state) {
            VpnState.STOPPED -> connectOrGuide()
            // 连接中也允许点：表示取消
            VpnState.STARTED, VpnState.STARTING -> client.stop()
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
        if (profile.selected == null) return
        // 先显示"正在连接"，服务的回调随后接管
        snapshot = snapshot.copy(state = VpnState.STARTING, error = null)
        val intent = VpnService.prepare(this)
        if (intent != null) {
            snapshot = snapshot.copy(state = VpnState.STOPPED)
            vpnPermission.launch(intent)
        } else {
            startVpn()
        }
    }

    private fun startVpn() {
        val error = client.start() ?: return
        snapshot = snapshot.copy(state = VpnState.STOPPED)
        localError = error
    }

    private fun refreshKillSwitch() {
        killSwitchActive = KillSwitch.isActive(this)
        killSwitchConfirmed = KillSwitch.isConfirmed(this)
    }

    /** VPN 意外退出后残留的断网保护：手动解除，白名单应用恢复直连。 */
    private fun liftKillSwitch() {
        if (lifting) return
        lifting = true
        Thread({
            val r = KillSwitch.remove(applicationContext)
            runOnUiThread {
                lifting = false
                refreshKillSwitch()
                if (!r.ok) localError = r.message
            }
        }, "killswitch-lift").start()
    }

    companion object {
        const val ACTION_CONNECT = "com.capsopasme.minereal.CONNECT"
        /** manifest 里不导出的 activity-alias，指向本页。 */
        const val CONNECT_ALIAS = "com.capsopasme.minereal.ui.ConnectFromTile"
    }
}

// ---------------------------------------------------------------- 界面

@Composable
private fun MainScreen(
    snapshot: VpnSnapshot,
    error: String?,
    profile: Profile,
    visible: Boolean,
    killSwitchActive: Boolean,
    killSwitchConfirmed: Boolean,
    lifting: Boolean,
    privateDns: PrivateDns.Mode,
    onLiftKillSwitch: () -> Unit,
    onToggle: () -> Unit,
    onOpenNodes: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val p = LocalPalette.current
    val state = snapshot.state
    val view = LocalView.current

    // 连接结果的触觉反馈：成功一下确认，失败一下拒绝
    var previous by remember { mutableIntStateOf(state) }
    LaunchedEffect(state) {
        if (previous == VpnState.STARTING && state == VpnState.STARTED) {
            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        } else if (previous == VpnState.STARTING && state == VpnState.STOPPED) {
            view.performHapticFeedback(HapticFeedbackConstants.REJECT)
        }
        previous = state
    }

    val nodeName = snapshot.node.takeIf { state == VpnState.STARTED && it.isNotEmpty() } ?: profile.selected?.name

    Column(Modifier.fillMaxSize().background(p.bg).statusBarsPadding().navigationBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().height(56.dp).padding(start = 20.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("MineReal", style = Type.bodyMedium.copy(fontSize = Type.status.fontSize), color = p.text, modifier = Modifier.weight(1f))
            GlyphButton(Glyph.Settings, "设置", onOpenSettings)
        }

        Spacer(Modifier.weight(1f))

        PowerButton(
            state = state,
            animate = visible,
            onClick = {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onToggle()
            },
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )

        Spacer(Modifier.height(32.dp))

        val statusColor by animateColorAsState(if (state == VpnState.STARTED) p.accent else p.text, tween(300), label = "status")
        Text(
            when (state) {
                VpnState.STARTED -> "已连接"
                VpnState.STARTING -> "正在连接"
                VpnState.STOPPING -> "正在断开"
                else -> "未连接"
            },
            style = Type.status,
            color = statusColor,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        val subModifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp)
        if (nodeName != null && state == VpnState.STARTED && snapshot.connectedAt > 0) {
            // 每秒变化的时长单独成一个组件：只重组这一行文字，不带动整个主页
            ConnectedSubtitle(nodeName, snapshot.connectedAt, ticking = visible, modifier = subModifier)
        } else {
            SubtitleText(nodeName ?: "尚未导入节点", subModifier)
        }
        // 错误占位固定高度（容得下"原因 + 断网保护"两行），出现/消失时界面不跳动
        Box(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 32.dp, vertical = 6.dp), contentAlignment = Alignment.TopCenter) {
            when {
                // VPN 已停但规则还在：白名单应用此刻没有网络，必须让用户知道并能解除；
                // 意外断开的原因（如重连失败）也要同时显示，不能被这条提示盖住
                state == VpnState.STOPPED && killSwitchActive -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!error.isNullOrBlank()) {
                        Text(error, style = Type.caption, color = p.danger, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "断网保护中：白名单应用已断网",
                            style = Type.caption,
                            color = p.danger,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TextAction(if (lifting) "解除中…" else "解除", enabled = !lifting, color = p.accent, onClick = onLiftKillSwitch)
                    }
                }
                !error.isNullOrBlank() ->
                    Text(error, style = Type.caption, color = p.danger, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                state == VpnState.STARTED && profile.settings.killSwitch && !killSwitchConfirmed ->
                    Text("断网保护未生效：检查 KernelSU 是否授予 root", style = Type.caption, color = p.danger, textAlign = TextAlign.Center, maxLines = 2)
                state == VpnState.STARTED && privateDnsWarning(privateDns, profile.settings) != null ->
                    TextAction(privateDnsWarning(privateDns, profile.settings).orEmpty(), color = p.danger, style = Type.caption, onClick = onOpenSettings)
            }
        }

        Spacer(Modifier.weight(1.2f))

        Hairline(inset = 0.dp)
        NavRow("节点", profile.selected?.name ?: "未导入", onOpenNodes)
        Hairline()
        val count = profile.settings.allowedApps.size
        NavRow("分应用代理", if (profile.settings.globalProxy) "全部应用" else if (count == 0) "未选择" else "$count 个", onOpenApps)
        Hairline(inset = 0.dp)
        Text(
            "${BuildConfig.VERSION_NAME} · sing-box ${BuildConfig.SING_BOX_VERSION}",
            style = Type.footnote,
            color = p.text3,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
        )
    }
}

/** 会让域名查询绕开本应用的私人 DNS 设置；点进设置页可一键关闭。 */
private fun privateDnsWarning(mode: PrivateDns.Mode, settings: Settings): String? = when {
    // 填的是国内服务器时会被「国内 IP：拦截」挡住，白名单应用一个域名都解析不了
    mode is PrivateDns.Mode.Strict && !settings.chinaDirect -> "私人 DNS 为严格模式，可能打不开网站 ›"
    mode is PrivateDns.Mode.Strict -> "私人 DNS 未关闭，域名查询不经过本应用 ›"
    mode is PrivateDns.Mode.Auto && settings.killSwitch -> "私人 DNS 未关闭，断网保护不完整 ›"
    else -> null
}

@Composable
private fun SubtitleText(text: String, modifier: Modifier) {
    Text(
        text,
        style = Type.body,
        color = LocalPalette.current.text2,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/**
 * "节点 · 连接时长 HH:MM:SS"。只在界面可见时每秒刷新（对齐到整秒），不可见时停止，不产生任何后台唤醒。
 * 读取 `now` 的只有这个组件，每秒的重组限制在这一行。
 */
@Composable
private fun ConnectedSubtitle(nodeName: String, connectedAt: Long, ticking: Boolean, modifier: Modifier) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(connectedAt, ticking) {
        if (!ticking) return@LaunchedEffect
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(1000 - (now - connectedAt).mod(1000L))
        }
    }
    val s = ((now - connectedAt) / 1000).coerceAtLeast(0)
    SubtitleText("$nodeName · %02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60), modifier)
}

/**
 * 大圆开关。
 * - 未连接：细圆环 + 正文色电源符号
 * - 连接中 / 断开中：圆环上一段缓慢转动的弧（只在界面可见时转动）
 * - 已连接：森林绿实心圆 + 反色电源符号
 */
@Composable
private fun PowerButton(state: Int, animate: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    val on = state == VpnState.STARTED
    val busy = state == VpnState.STARTING || state == VpnState.STOPPING
    val fill by animateColorAsState(if (on) p.accent else p.bg, tween(320), label = "fill")
    val ring by animateColorAsState(if (on) p.accent else p.ring, tween(320), label = "ring")
    val glyph by animateColorAsState(
        when {
            on -> p.onAccent
            busy -> p.text2
            else -> p.text
        },
        tween(320),
        label = "glyph",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.95f else 1f,
        spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "press",
    )

    Box(
        modifier
            .size(184.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(fill)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = state != VpnState.STOPPING,
                role = Role.Button,
                onClickLabel = if (on || busy) "断开" else "连接",
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 1.5.dp.toPx()
            drawCircle(ring, radius = size.minDimension / 2 - w / 2, style = Stroke(w))
        }
        if (busy && animate) BusyArc(p.text)
        PowerGlyph(glyph)
    }
}

@Composable
private fun BusyArc(color: Color) {
    val t = rememberInfiniteTransition(label = "busy")
    val angle by t.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "angle",
    )
    Canvas(Modifier.fillMaxSize()) {
        val w = 2.dp.toPx()
        val inset = w / 2
        drawArc(
            color = color,
            startAngle = angle - 90f,
            sweepAngle = 64f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(size.width - w, size.height - w),
            style = Stroke(w, cap = StrokeCap.Round),
        )
    }
}

@Composable
private fun PowerGlyph(color: Color) {
    Canvas(Modifier.size(52.dp)) {
        val w = 2.6.dp.toPx()
        val r = size.minDimension / 2 - w
        val c = center
        drawArc(
            color = color,
            startAngle = -58f,
            sweepAngle = 296f,
            useCenter = false,
            topLeft = Offset(c.x - r, c.y - r),
            size = Size(r * 2, r * 2),
            style = Stroke(w, cap = StrokeCap.Round),
        )
        drawLine(color, Offset(c.x, c.y - r - w * 0.4f), Offset(c.x, c.y - r * 0.12f), w, StrokeCap.Round)
    }
}
