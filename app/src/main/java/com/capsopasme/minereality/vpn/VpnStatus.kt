package com.capsopasme.minereality.vpn

/**
 * `:vpn` 进程内的状态快照，供同进程的磁贴直接读取（无需绑定或 IPC）。
 * 进程不存在时磁贴会在新进程里读到初始值 STOPPED，这正是实际状态。
 */
object VpnStatus {
    @Volatile var state: Int = VpnState.STOPPED
    @Volatile var nodeName: String = ""
}
