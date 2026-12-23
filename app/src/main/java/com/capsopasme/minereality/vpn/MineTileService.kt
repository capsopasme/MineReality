package com.capsopasme.minereality.vpn

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.capsopasme.minereality.data.Store
import com.capsopasme.minereality.ui.MainActivity

/**
 * 控制中心磁贴（普通模式：控制中心打开时系统绑定，关闭后解绑）。
 *
 * 以前用 Active 模式，有三个问题：
 * - 控制中心开着时磁贴已处于"监听"状态，`requestListeningState` 不会再触发 onStartListening，
 *   点击后的状态变化画不上去，要收起再拉下来才对；
 * - `:vpn` 进程意外退出时没人调用 updateTile，系统一直显示退出前的"已连接"；
 * - HyperOS 控制中心对 Active 磁贴的支持不稳定。
 * 普通模式每次打开控制中心都会重新读真实状态；可见期间订阅 [VpnStatus]，变化立刻重画。
 * 代价只是打开控制中心时绑定一次（VPN 没开时会拉起一个空的 `:vpn` 进程，不加载内核）。
 *
 * 点击发明确的"开"或"关"，不发"切换"。点击后先显示"连接中/断开中"，
 * 服务给出任何新状态或 [PENDING_TIMEOUT_MS] 后就回到服务报告的真实状态，不会卡住。
 *
 * 锁屏时：连接直接执行；断开要先解锁（防止误触或他人关掉 VPN、解除断网保护）。
 */
class MineTileService : TileService() {

    private val main = Handler(Looper.getMainLooper())
    private val listener = Runnable {
        killSwitchActive = KillSwitch.isActive(this)
        refresh()
    }
    private val pendingExpired = Runnable { refresh() }
    /** 刚变成"已连接"的宽限期结束时再核对一次 VPN 网络。 */
    private val graceEnded = Runnable { refresh() }
    private var hasNode = true
    private var hasTarget = true
    private var killSwitchActive = false

    override fun onTileAdded() {
        super.onTileAdded()
        loadLocalState()
        refresh()
    }

    override fun onStartListening() {
        super.onStartListening()
        loadLocalState()
        VpnStatus.addListener(listener)
        refresh()
        // 收起时删掉了超时回调；再次展开时若过渡态仍有效，按剩余时间重新安排
        val remaining = PENDING_TIMEOUT_MS - (SystemClock.elapsedRealtime() - pendingAt)
        if (pendingState != null && remaining > 0) {
            main.removeCallbacks(pendingExpired)
            main.postDelayed(pendingExpired, remaining)
        }
    }

    private fun loadLocalState() {
        val profile = Store.load(this)
        hasNode = profile.selected != null
        hasTarget = profile.settings.hasTarget
        killSwitchActive = KillSwitch.isActive(this)
    }

    override fun onStopListening() {
        VpnStatus.removeListener(listener)
        main.removeCallbacks(pendingExpired)
        main.removeCallbacks(graceEnded)
        super.onStopListening()
    }

    override fun onDestroy() {
        VpnStatus.removeListener(listener)
        main.removeCallbacks(pendingExpired)
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        when (shownState()) {
            VpnState.STARTED, VpnState.STARTING -> if (isLocked) unlockAndRun { requestStop() } else requestStop()
            VpnState.STOPPED -> requestStart()
            else -> {} // 断开中：通常不到 1 秒
        }
    }

    private fun requestStart() {
        val profile = Store.load(this)
        if (profile.selected == null || !profile.settings.hasTarget || VpnService.prepare(this) != null) {
            // 没有节点、没有选应用或没有 VPN 授权：打开应用处理。
            openApp(connect = true)
            return
        }
        setPending(VpnState.STARTING)
        try {
            startForegroundService(Intent(this, MineVpnService::class.java).setAction(VpnState.ACTION_START))
        } catch (e: Exception) {
            // 极少数情况下系统拒绝从磁贴直接启动前台服务：退回到打开应用连接。
            Log.w(TAG, "start from tile refused", e)
            clearPending()
            openApp(connect = true)
        }
    }

    private fun requestStop() {
        setPending(VpnState.STOPPING)
        try {
            startService(Intent(this, MineVpnService::class.java).setAction(VpnState.ACTION_STOP))
        } catch (e: Exception) {
            Log.w(TAG, "stop from tile failed", e)
            clearPending()
        }
    }

    // ---------------------------------------------------------------- 显示

    /**
     * 显示的状态：点击后、服务还没给出新状态之前显示预期的过渡状态；
     * 否则显示服务报告的状态，"已连接"再用系统里是否真有本应用的 VPN 网络校准一次。
     */
    private fun shownState(): Int {
        val p = pendingState
        if (p != null && VpnStatus.version == pendingVersion &&
            SystemClock.elapsedRealtime() - pendingAt < PENDING_TIMEOUT_MS
        ) {
            return p
        }
        pendingState = null
        // 服务说已连接、系统里却没有本应用的 VPN 网络：显示"未连接"，点击会让服务原地重连。
        // 状态刚变化时网络可能还没登记完，先按服务的状态显示，宽限期结束再核对一次。
        if (VpnStatus.state == VpnState.STARTED && VpnStatus.inGrace()) {
            main.removeCallbacks(graceEnded)
            main.postDelayed(graceEnded, VpnNetworks.GRACE_MS)
        }
        return VpnStatus.effectiveState(this)
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val state = shownState()
        tile.state = if (state == VpnState.STARTED || state == VpnState.STARTING) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val sub = when (state) {
            // 锁屏时控制中心也能下拉，不显示节点名
            VpnState.STARTED -> VpnStatus.nodeName.takeUnless { isLocked }?.ifEmpty { null } ?: "已连接"
            VpnState.STARTING -> "连接中…"
            VpnState.STOPPING -> "断开中…"
            else -> recentError().let { err ->
                when {
                    !hasNode -> "未导入节点"
                    !hasTarget -> "未选择应用"
                    killSwitchActive -> "断网保护中"
                    // 例如后台启动被系统拒绝：主页不在前台时没人显示这个错误，磁贴替它显示一会儿。
                    // 错误信息可能含服务器地址，锁屏时只显示概括。
                    err != null -> if (isLocked) "连接失败" else err
                    else -> "未连接"
                }
            }
        }
        tile.subtitle = sub
        tile.stateDescription = sub
        tile.updateTile()
    }

    /** 最近 [ERROR_SHOW_MS] 内停止时留下的错误；手动断开没有错误。 */
    private fun recentError(): String? = VpnStatus.error?.takeIf {
        it.isNotBlank() && SystemClock.elapsedRealtime() - VpnStatus.updatedAt < ERROR_SHOW_MS
    }

    private fun setPending(state: Int) {
        pendingState = state
        pendingVersion = VpnStatus.version
        pendingAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(pendingExpired)
        main.postDelayed(pendingExpired, PENDING_TIMEOUT_MS)
        refresh()
    }

    private fun clearPending() {
        pendingState = null
        main.removeCallbacks(pendingExpired)
        refresh()
    }

    private fun openApp(connect: Boolean) {
        // 「打开并连接」走不导出的别名：其他应用无法借 MainActivity 让 VPN 连上
        val intent = Intent()
            .setClassName(this, if (connect) MainActivity.CONNECT_ALIAS else MainActivity::class.java.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (connect) action = MainActivity.ACTION_CONNECT }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val TAG = "MineTileService"
        private const val PENDING_TIMEOUT_MS = 15_000L
        private const val ERROR_SHOW_MS = 10 * 60_000L

        // 进程级：磁贴服务被解绑重绑后仍然有效。只在主线程访问。
        private var pendingState: Int? = null
        private var pendingVersion = -1L
        private var pendingAt = 0L
        // 不调用 requestListeningState：它只对 Active 模式磁贴有效，普通模式每次展开都会重新读状态。
    }
}
