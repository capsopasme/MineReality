package com.capsopasme.minereality.vpn

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArraySet

/**
 * `:vpn` 进程内的状态快照，供同进程的磁贴直接读取（无需绑定或 IPC）。
 * 进程不存在时磁贴会在新进程里读到初始值 STOPPED，这正是实际状态。
 *
 * 只有 [MineVpnService] 写入。每次写入都在主线程通知监听者（磁贴可见期间才会注册），
 * [version] 每次加一，磁贴用它判断"点击之后服务有没有给出新状态"。
 */
object VpnStatus {
    @Volatile var state: Int = VpnState.STOPPED
        private set
    @Volatile var nodeName: String = ""
        private set
    @Volatile var version: Long = 0
        private set
    /** 最近一次停止/失败的原因。 */
    @Volatile var error: String? = null
        private set
    /** 最近一次写入的时刻（elapsedRealtime）。 */
    @Volatile var updatedAt: Long = 0
        private set

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Runnable>()

    fun update(newState: Int, node: String, lastError: String?) {
        synchronized(this) {
            state = newState
            nodeName = node
            error = lastError
            updatedAt = SystemClock.elapsedRealtime()
            version++
        }
        main.post { for (l in listeners) l.run() }
    }

    /**
     * 状态没变、但监听者该重读的东西变了（例如残留的断网保护被解除）时通知一次。
     * 不加 [version]：不影响磁贴对"点击后服务是否给出新状态"的判断。
     */
    fun notifyListeners() {
        main.post { for (l in listeners) l.run() }
    }

    /**
     * 服务报告"已连接"，但系统里已没有本应用的 VPN 网络（状态变化后 [VpnNetworks.GRACE_MS] 内不判定）。
     * 磁贴、遥控据此显示"未连接"并在"开"时让服务原地重连。
     */
    fun networkLost(context: Context): Boolean =
        state == VpnState.STARTED && !inGrace() && !VpnNetworks.ownVpnUp(context)

    /** 对外显示的状态：[networkLost] 时按"未连接"。 */
    fun effectiveState(context: Context): Int = if (networkLost(context)) VpnState.STOPPED else state

    /** 距上次状态变化还在宽限期内：期间 VPN 网络可能还没登记完。 */
    fun inGrace(): Boolean = SystemClock.elapsedRealtime() - updatedAt < VpnNetworks.GRACE_MS

    /** 在主线程调用。 */
    fun addListener(listener: Runnable) {
        listeners += listener
    }

    fun removeListener(listener: Runnable) {
        listeners -= listener
    }
}
