package com.capsopasme.minereal.ui

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.capsopasme.minereal.IVpnCallback
import com.capsopasme.minereal.IVpnService
import com.capsopasme.minereal.vpn.MineVpnService
import com.capsopasme.minereal.vpn.VpnState

/**
 * 界面显示的连接状态。
 * @property inferred 不是服务报告的，而是"服务已经不在了"推断出来的未连接：不知道为什么停止。
 */
data class VpnSnapshot(val state: Int, val error: String?, val node: String, val connectedAt: Long, val inferred: Boolean = false) {
    /**
     * 收到 [next] 之后该显示什么。服务停止时会先报告原因、再被系统拆除，后者触发的几次推断都不带原因，
     * 不能把刚显示的原因盖掉。原因保留到下一次连接，或离开主页。
     */
    fun then(next: VpnSnapshot): VpnSnapshot = if (next.inferred && state == VpnState.STOPPED) this else next
}

/**
 * 界面侧与 `:vpn` 进程的连接。
 *
 * 以 flags = 0 绑定：VPN 没运行时不会为了查状态而拉起服务进程；
 * 服务一启动，系统会自动完成这次挂起的绑定。
 *
 * 但服务没运行时这次绑定不会有任何回调，界面会一直停在上次看到的状态（例如在后台被磁贴断开后，
 * 回到主页仍显示"已连接"）。所以绑定前先查一次服务是否在运行，没运行就直接报告"未连接"。
 */
class VpnClient(
    private val context: Context,
    private val onChange: (VpnSnapshot) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var service: IVpnService? = null
    private var bound = false

    /** 最近一次发出"开"的时刻（elapsedRealtime）。 */
    var lastStartAt = 0L
        private set

    /** 刚发出"开"时服务可能还没登记：过一会儿再确认一次是否真的没在运行。 */
    private val recheck = Runnable {
        if (bound && service == null && !serviceRunning()) onChange(STOPPED)
    }

    private val callback = object : IVpnCallback.Stub() {
        override fun onStateChanged(state: Int, error: String?, node: String?, connectedAt: Long) {
            main.post { onChange(VpnSnapshot(state, error, node.orEmpty(), connectedAt)) }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = IVpnService.Stub.asInterface(binder) ?: return
            service = s
            // 注册时服务会立即推一次当前状态（后台由磁贴连上后打开主页，就靠这一次显示"已连接"）
            runCatching { s.registerCallback(callback) }.onFailure { Log.w(TAG, "registerCallback failed", it) }
        }

        override fun onNullBinding(name: ComponentName?) {
            // 服务对 ACTION_BIND 不应返回 null；出现即说明绑定协议不一致，界面将收不到状态
            Log.w(TAG, "service returned null binding")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // :vpn 进程意外退出
            service = null
            onChange(STOPPED)
        }

        override fun onBindingDied(name: ComponentName?) {
            service = null
            onChange(STOPPED)
            unbind()
            bind()
        }
    }

    /** 已与运行中的服务建立连接：此时 AIDL 回调是权威状态。 */
    val isConnected: Boolean get() = service != null

    /**
     * 本应用的 VPN 服务此刻是否在运行（已启动或被绑定都算）。
     * getRunningServices 已弃用，但仍返回调用方自己的服务，一次本地 Binder 调用。
     */
    fun serviceRunning(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.getSystemService(ActivityManager::class.java)
            .getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == MineVpnService::class.java.name }
    }.getOrDefault(true) // 查不到时保留原状态，等绑定结果

    fun bind() {
        if (bound) return
        if (!serviceRunning()) {
            // 刚发出"开"（例如磁贴冷启动主页并自动连接）：此刻不把界面上的"连接中"打回去，稍后再确认
            if (SystemClock.elapsedRealtime() - lastStartAt < START_GRACE_MS) {
                main.postDelayed(recheck, START_GRACE_MS)
            } else {
                onChange(STOPPED)
            }
        }
        bound = context.bindService(
            Intent(context, MineVpnService::class.java).setAction(VpnState.ACTION_BIND),
            connection,
            0,
        )
        if (!bound) Log.w(TAG, "bindService returned false")
    }

    fun unbind() {
        main.removeCallbacks(recheck)
        if (!bound) return
        service?.let { s -> runCatching { s.unregisterCallback(callback) }.onFailure { Log.w(TAG, "unregisterCallback failed", it) } }
        service = null
        runCatching { context.unbindService(connection) }.onFailure { Log.w(TAG, "unbindService failed", it) }
        bound = false
    }

    /** @return 系统拒绝启动时返回错误信息（例如界面已不在前台时的前台服务限制）。 */
    fun start(): String? {
        lastStartAt = SystemClock.elapsedRealtime()
        // 上一次失败留下的复查：新的服务进程还没起来时，它会把"连接中"误判成未连接
        main.removeCallbacks(recheck)
        return try {
            context.startForegroundService(
                Intent(context, MineVpnService::class.java).setAction(VpnState.ACTION_START),
            )
            null
        } catch (e: Exception) {
            Log.w(TAG, "start refused", e)
            "系统拒绝启动 VPN 服务，请重试"
        }
    }

    fun stop() {
        val s = service
        if (s != null) {
            runCatching { s.stop() }
        } else {
            runCatching { context.startService(Intent(context, MineVpnService::class.java).setAction(VpnState.ACTION_STOP)) }
        }
    }

    /**
     * 让运行中的服务重新读配置。还没绑上（刚打开页面、或已在 onStop 解绑）时改发 intent，
     * 不能像以前那样静默丢掉——那样设置已经写盘，但正在运行的连接不会生效。
     * 服务没在运行就什么都不做：下次连接本来就会读最新配置。
     */
    fun reload() {
        val s = service
        if (s != null && runCatching { s.reload() }.isSuccess) return
        if (!serviceRunning()) return
        runCatching {
            context.startService(Intent(context, MineVpnService::class.java).setAction(VpnState.ACTION_RELOAD))
        }
    }

    /** 只在服务运行时才发"关"：避免为了一个空操作拉起服务（停止时还会顺带解除断网保护）。 */
    fun stopIfRunning() {
        if (service != null || serviceRunning()) stop()
    }

    private companion object {
        const val TAG = "VpnClient"
        const val START_GRACE_MS = 3000L
        val STOPPED = VpnSnapshot(VpnState.STOPPED, null, "", 0L, inferred = true)
    }
}
