package com.capsopasme.minereality.vpn

object VpnState {
    const val STOPPED = 0
    const val STARTING = 1
    const val STARTED = 2
    const val STOPPING = 3

    const val ACTION_START = "com.capsopasme.minereality.START"
    const val ACTION_STOP = "com.capsopasme.minereality.STOP"

    /** 界面没绑上服务时（刚打开或已解绑）用它让运行中的服务重新读配置。 */
    const val ACTION_RELOAD = "com.capsopasme.minereality.RELOAD"

    /** 界面/磁贴绑定状态接口用的 action，与系统绑定 VpnService 的 action 区分开。 */
    const val ACTION_BIND = "com.capsopasme.minereality.BIND"

    /**
     * 停止（含启动失败）时额外发的应用内广播。启动失败往往在界面绑定完成之前就结束了，
     * 只靠 AIDL 回调会丢失错误信息。
     */
    const val ACTION_STOPPED = "com.capsopasme.minereality.STOPPED"
    const val EXTRA_ERROR = "error"

    /** 停止发生的时刻（SystemClock.elapsedRealtime，跨进程可比）：界面据此丢弃比最近一次"连接"更早的停止广播。 */
    const val EXTRA_AT = "at"
}
