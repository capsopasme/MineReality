package com.capsopasme.minereality.vpn

object VpnState {
    const val STOPPED = 0
    const val STARTING = 1
    const val STARTED = 2
    const val STOPPING = 3

    const val ACTION_START = "com.capsopasme.minereality.START"
    const val ACTION_STOP = "com.capsopasme.minereality.STOP"

    /** 界面/磁贴绑定状态接口用的 action，与系统绑定 VpnService 的 action 区分开。 */
    const val ACTION_BIND = "com.capsopasme.minereality.BIND"
}
