package com.capsopasme.minereal.ui

import com.capsopasme.minereal.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Test

class VpnSnapshotTest {
    private val gone = VpnSnapshot(VpnState.STOPPED, null, "", 0L, inferred = true)
    private fun reported(state: Int, error: String? = null) = VpnSnapshot(state, error, "n", 0L)

    /** 服务报告原因之后被系统拆除，界面会收到好几次"服务不在了"：原因不能被盖掉。 */
    @Test
    fun reasonSurvivesInferredStops() {
        val failed = reported(VpnState.STARTING).then(reported(VpnState.STOPPED, "原因"))
        assertEquals("原因", listOf(gone, gone, gone).fold(failed) { s, n -> s.then(n) }.error)
    }

    /** 进程直接崩溃：没有报告过停止，照样要变成未连接。 */
    @Test
    fun crashStillShowsStopped() {
        for (s in listOf(VpnState.STARTING, VpnState.STARTED, VpnState.STOPPING)) {
            assertEquals(gone, reported(s).then(gone))
        }
    }

    /** 原因晚到（广播在拆除之后才来）也要能显示。 */
    @Test
    fun lateReasonIsShown() =
        assertEquals("原因", reported(VpnState.STARTING).then(gone).then(reported(VpnState.STOPPED, "原因")).then(gone).error)

    /** 服务自己报告的状态总是最新的：重新连接、手动断开都会清掉旧原因。 */
    @Test
    fun reportedStateReplacesOldReason() {
        val failed = reported(VpnState.STOPPED, "原因")
        assertEquals(VpnState.STARTING, failed.then(reported(VpnState.STARTING)).state)
        assertEquals(null, failed.then(reported(VpnState.STARTING)).error)
        assertEquals(null, failed.then(reported(VpnState.STOPPED)).error)
    }
}
