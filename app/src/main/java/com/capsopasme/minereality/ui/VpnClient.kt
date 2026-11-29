package com.capsopasme.minereality.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import android.os.Handler
import com.capsopasme.minereality.IVpnCallback
import com.capsopasme.minereality.IVpnService
import com.capsopasme.minereality.vpn.MineVpnService
import com.capsopasme.minereality.vpn.VpnState

/** 服务推给界面的状态。 */
data class VpnSnapshot(val state: Int, val error: String?, val node: String, val connectedAt: Long)

/**
 * 界面侧与 `:vpn` 进程的连接。
 *
 * 以 flags = 0 绑定：VPN 没运行时不会为了查状态而拉起服务进程；
 * 服务一启动，系统会自动完成这次挂起的绑定。
 */
class VpnClient(
    private val context: Context,
    private val onChange: (VpnSnapshot) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var service: IVpnService? = null
    private var bound = false

    private val callback = object : IVpnCallback.Stub() {
        override fun onStateChanged(state: Int, error: String?, node: String?, connectedAt: Long) {
            main.post { onChange(VpnSnapshot(state, error, node.orEmpty(), connectedAt)) }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = IVpnService.Stub.asInterface(binder) ?: return
            service = s
            runCatching { s.registerCallback(callback) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // :vpn 进程意外退出
            service = null
            onChange(VpnSnapshot(VpnState.STOPPED, null, "", 0L))
        }

        override fun onBindingDied(name: ComponentName?) {
            service = null
            unbind()
            bind()
        }
    }

    fun bind() {
        if (bound) return
        bound = context.bindService(
            Intent(context, MineVpnService::class.java).setAction(VpnState.ACTION_BIND),
            connection,
            0,
        )
    }

    fun unbind() {
        if (!bound) return
        service?.let { runCatching { it.unregisterCallback(callback) } }
        service = null
        runCatching { context.unbindService(connection) }
        bound = false
    }

    fun start() {
        context.startForegroundService(
            Intent(context, MineVpnService::class.java).setAction(VpnState.ACTION_START),
        )
    }

    fun stop() {
        val s = service
        if (s != null) {
            runCatching { s.stop() }
        } else {
            context.startService(Intent(context, MineVpnService::class.java).setAction(VpnState.ACTION_STOP))
        }
    }

    fun reload() {
        service?.let { runCatching { it.reload() } }
    }
}
