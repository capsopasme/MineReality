package com.capsopasme.minereality.vpn

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.capsopasme.minereality.core.LogRedactor
import com.capsopasme.minereality.data.Store
import org.json.JSONObject

/**
 * 外部遥控入口（供 Assistant 等使用）。
 *
 * - 受 signature 级权限保护：只有同签名应用能发；root（`am broadcast`）不受此限制，
 *   Assistant 就是以 root 发送的，所以两个应用不需要同一个签名。
 * - 命令只有 `on` / `off` / `status`，不提供"切换"：重复发送不会互相抵消。
 * - 结果写回有序广播，并等到真正连上 / 断开（或超时）才返回，`am broadcast` 会同步打印：
 *   `Broadcast completed: result=<code>, data="<json>"`，json 为 {"state","node","error","killSwitch"}。
 * - `off` 同时解除断网保护（包括 VPN 意外退出后残留的规则）。
 *
 * 与 VPN 服务同在 `:vpn` 进程，直接读写同一份 [VpnStatus]，零轮询。
 */
class ControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CONTROL) return
        val app = context.applicationContext
        val pending = goAsync()
        val call = Call(app, pending)
        when (intent.getStringExtra(EXTRA_CMD)?.trim()?.lowercase()) {
            "status" -> call.finish(RESULT_OK)
            "on" -> turnOn(app, call)
            "off" -> turnOff(app, call)
            else -> call.finish(RESULT_BAD_COMMAND)
        }
    }

    private fun turnOn(app: Context, call: Call) {
        // 服务报告已连接、但系统里已没有本应用的 VPN 网络：和磁贴一样发"开"，由服务原地重连
        val reconnecting = VpnStatus.networkLost(app)
        when (VpnStatus.state) {
            VpnState.STARTED -> if (!reconnecting) return call.finish(RESULT_OK)
            // 已在连接中：连上算成功，退回未连接算失败（不要干等到超时）
            VpnState.STARTING -> return call.waitFor(ON_TIMEOUT_MS) { state ->
                when (state) {
                    VpnState.STARTED -> true
                    VpnState.STOPPED -> {
                        call.code = RESULT_FAILED
                        true
                    }
                    else -> false
                }
            }
        }
        val profile = Store.load(app)
        if (profile.selected == null) return call.finish(RESULT_NO_NODE)
        // 不新增结果码：调用方（Assistant）按现有的几个来处理。按失败返回，原因在 error 里
        if (!profile.settings.hasTarget) return call.finish(RESULT_FAILED, "还没有选择要代理的应用")
        if (VpnService.prepare(app) != null) return call.finish(RESULT_NOT_AUTHORIZED)
        val since = VpnStatus.version
        // 正在断开时收到"开"：服务会先断开再连接，中间那一次 STOPPED 不算失败。
        val expectStopFirst = VpnStatus.state == VpnState.STOPPING
        try {
            app.startForegroundService(Intent(app, MineVpnService::class.java).setAction(VpnState.ACTION_START))
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "background start refused", e)
            return call.finish(RESULT_BG_REFUSED)
        } catch (e: Exception) {
            Log.w(TAG, "start failed", e)
            return call.finish(RESULT_FAILED, e.message ?: e.javaClass.simpleName)
        }
        // 除此之外，命令发出后出现的 STOPPED 都是失败（启动失败，或连接中途被"关"取消），
        // 即使没赶上看到 STARTING 那一帧、也没有错误信息，也立即返回而不是等到超时。
        var sawStarting = false
        call.waitFor(ON_TIMEOUT_MS) { state ->
            if (state == VpnState.STARTING) sawStarting = true
            when {
                // 重连时一开始就是 STARTED：要等服务给出新状态，不能把旧的 STARTED 当成功
                state == VpnState.STARTED -> !reconnecting || VpnStatus.version != since
                state == VpnState.STOPPED && VpnStatus.version != since && (sawStarting || !expectStopFirst || VpnStatus.error != null) -> {
                    call.code = RESULT_FAILED
                    true
                }
                else -> false
            }
        }
    }

    private fun turnOff(app: Context, call: Call) {
        if (VpnStatus.state == VpnState.STOPPED) {
            if (!KillSwitch.isActive(app)) return call.finish(RESULT_OK)
            // VPN 意外退出后残留的断网保护：服务没在运行，不能从后台启动它，这里直接解除。
            // su 最长 10 秒，接近广播的 ANR 时限：先挂一个超时，到点先回复，规则照常在后台移除。
            call.armTimeout(OFF_TIMEOUT_MS)
            val main = Handler(Looper.getMainLooper())
            Thread({
                val r = KillSwitch.remove(app)
                main.post {
                    VpnStatus.notifyListeners() // 控制中心开着时，磁贴的"断网保护中"立即消失
                    if (r.ok) call.finish(RESULT_OK) else call.finish(RESULT_FAILED, r.message)
                }
            }, "killswitch-lift").start()
            return
        }
        try {
            app.startService(Intent(app, MineVpnService::class.java).setAction(VpnState.ACTION_STOP))
        } catch (e: Exception) {
            Log.w(TAG, "stop failed", e)
            return call.finish(RESULT_FAILED, e.message ?: e.javaClass.simpleName)
        }
        call.waitFor(OFF_TIMEOUT_MS) { it == VpnState.STOPPED }
    }

    /** 一次遥控调用：保证只结束一次。只在主线程使用。 */
    private class Call(private val app: Context, private val pending: PendingResult) {
        private val main = Handler(Looper.getMainLooper())
        private var done = false
        private var listener: Runnable? = null
        private var timeout: Runnable? = null

        /** 等待期间判定为失败时改写的结果码。 */
        var code = RESULT_OK

        fun waitFor(timeoutMs: Long, reached: (Int) -> Boolean) {
            val l = Runnable { if (reached(VpnStatus.state)) finish(code) }
            listener = l
            VpnStatus.addListener(l)
            armTimeout(timeoutMs)
            l.run() // 状态可能在注册之前就已经变了
        }

        fun armTimeout(timeoutMs: Long) {
            val t = Runnable { finish(RESULT_TIMEOUT) }
            timeout = t
            main.postDelayed(t, timeoutMs)
        }

        fun finish(resultCode: Int, error: String? = null) {
            if (done) return
            done = true
            listener?.let { VpnStatus.removeListener(it) }
            timeout?.let { main.removeCallbacks(it) }
            // 内核报错可能带节点地址，没有备注的节点名就是"地址:端口"：都不交给调用方
            val nodes = Store.load(app).nodes
            val message = LogRedactor.redact(error ?: VpnStatus.error.orEmpty(), nodes)
            val data = JSONObject()
                .put("state", stateName(VpnStatus.effectiveState(app))) // 与磁贴一致
                .put("node", LogRedactor.redact(VpnStatus.nodeName, nodes))
                .put("error", message)
                .put("killSwitch", KillSwitch.isActive(app))
            pending.setResult(resultCode, data.toString(), null)
            pending.finish()
        }
    }

    companion object {
        private const val TAG = "ControlReceiver"

        const val ACTION_CONTROL = "com.capsopasme.minereality.action.CONTROL"
        const val EXTRA_CMD = "cmd"

        // 结果码从 1 开始：旧版本没有这个接收者时 am 打印 result=0 且没有 data，调用方可据此识别。
        const val RESULT_OK = 1
        const val RESULT_NO_NODE = 2
        const val RESULT_NOT_AUTHORIZED = 3
        const val RESULT_BG_REFUSED = 4
        const val RESULT_FAILED = 5
        const val RESULT_TIMEOUT = 6
        const val RESULT_BAD_COMMAND = 7

        private const val ON_TIMEOUT_MS = 8_000L
        private const val OFF_TIMEOUT_MS = 5_000L

        fun stateName(state: Int) = when (state) {
            VpnState.STARTED -> "STARTED"
            VpnState.STARTING -> "STARTING"
            VpnState.STOPPING -> "STOPPING"
            else -> "STOPPED"
        }
    }
}
