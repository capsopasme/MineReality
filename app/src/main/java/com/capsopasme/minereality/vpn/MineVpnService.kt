package com.capsopasme.minereality.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.RemoteCallbackList
import android.util.Log
import com.capsopasme.minereality.BuildConfig
import com.capsopasme.minereality.IVpnCallback
import com.capsopasme.minereality.IVpnService
import com.capsopasme.minereality.core.ConfigBuilder
import com.capsopasme.minereality.data.Settings
import com.capsopasme.minereality.data.Store
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import java.io.File
import java.util.concurrent.Executors

/**
 * VPN 服务，运行在独立的 `:vpn` 进程。
 *
 * 所有生命周期操作（启动 / 重载 / 停止 / 休眠唤醒）都串行地跑在同一个控制线程上，
 * 杜绝并发状态切换；状态通过 AIDL 回调推给界面和磁贴，没有任何轮询。
 */
class MineVpnService : VpnService() {

    private val control = Executors.newSingleThreadExecutor { Thread(it, "box-control") }
    private val callbacks = RemoteCallbackList<IVpnCallback>()

    @Volatile private var state = VpnState.STOPPED
    @Volatile private var lastError: String? = null

    private lateinit var notification: ServiceNotification
    private lateinit var monitor: NetworkMonitor
    private lateinit var platform: BoxPlatform

    // 以下字段只在控制线程访问
    private var commandServer: CommandServer? = null
    private var tunFd: ParcelFileDescriptor? = null
    private var nodeName: String = ""
    private var idleReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        notification = ServiceNotification(this)
        monitor = NetworkMonitor(this)
        platform = BoxPlatform(this, monitor, LocalResolver(monitor))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == VpnState.ACTION_STOP) {
            post { stopInternal(null) }
            return START_NOT_STICKY
        }
        // ACTION_START、系统"始终开启的 VPN"（action = android.net.VpnService）或进程重建（intent = null）
        if (state != VpnState.STOPPED) {
            // 已在运行时再次 startForegroundService：仍需调用 startForeground，否则系统会判定超时崩溃。
            val n = if (state == VpnState.STARTED) {
                notification.build("已连接", nodeName, withStopAction = true)
            } else {
                notification.build("正在连接…", null, withStopAction = false)
            }
            startForeground(ServiceNotification.ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            return START_NOT_STICKY
        }
        if (prepare(this) != null) {
            // 没有授权时不能以 systemExempted 类型进入前台。调用方（界面/磁贴）应先完成授权。
            setState(VpnState.STOPPED, "没有 VPN 授权，请在应用内重新连接")
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(
            ServiceNotification.ID,
            notification.build("正在连接…", null, withStopAction = false),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
        )
        setState(VpnState.STARTING, null)
        post { startInternal() }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        if (intent.action == VpnState.ACTION_BIND) return binder
        return super.onBind(intent)
    }

    override fun onRevoke() {
        // 被其他 VPN 接管或用户在系统设置里断开：干净退出，不抢回。
        post { stopInternal("VPN 已被系统或其他应用断开") }
    }

    override fun onDestroy() {
        post {
            if (state != VpnState.STOPPED) teardown()
            monitor.quit()
        }
        control.shutdown()
        callbacks.kill()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 生命周期（控制线程）

    private fun post(task: () -> Unit) {
        try {
            control.execute { task() }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "control thread already shut down")
        }
    }

    private fun startInternal() {
        try {
            val profile = Store.load(this)
            val node = profile.selected ?: throw IllegalStateException("还没有节点，请先导入")
            ensureLibbox()
            val server = CommandServer(handler, platform)
            server.start()
            commandServer = server
            monitor.start()
            server.startOrReloadService(buildConfig(node, profile.settings, fresh = true), overrides(profile.settings))
            nodeName = node.name
            registerIdleReceiver()
            setState(VpnState.STARTED, null)
            notification.update(notification.build("已连接", nodeName, withStopAction = true))
        } catch (e: Throwable) {
            Log.e(TAG, "start failed", e)
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun reloadInternal() {
        val server = commandServer ?: return
        if (state != VpnState.STARTED) return
        try {
            val profile = Store.load(this)
            val node = profile.selected ?: throw IllegalStateException("没有可用节点")
            server.startOrReloadService(buildConfig(node, profile.settings, fresh = false), overrides(profile.settings))
            nodeName = node.name
            notification.update(notification.build("已连接", nodeName, withStopAction = true))
            setState(VpnState.STARTED, null)
        } catch (e: Throwable) {
            Log.e(TAG, "reload failed", e)
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun stopInternal(reason: String?) {
        if (state == VpnState.STOPPED) {
            stopSelf()
            return
        }
        setState(VpnState.STOPPING, null)
        teardown()
        setState(VpnState.STOPPED, reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(message: String) {
        teardown()
        setState(VpnState.STOPPED, message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardown() {
        unregisterIdleReceiver()
        commandServer?.let { server ->
            runCatching { server.closeService() }.onFailure { Log.w(TAG, "closeService", it) }
            runCatching { server.close() }.onFailure { Log.w(TAG, "close", it) }
        }
        commandServer = null
        tunFd?.let { runCatching { it.close() } }
        tunFd = null
        monitor.stop()
    }

    /** 每次连接重新开始一个日志文件，避免无限增长。 */
    private fun buildConfig(node: com.capsopasme.minereality.data.Node, settings: Settings, fresh: Boolean): String {
        val log = BoxFiles.logFile(this)
        if (fresh) log.delete()
        return ConfigBuilder.build(node, settings, log.path)
    }

    /**
     * 本应用自身必须在 VPN 内：TUN 的 system 栈由本进程内的本地监听 socket 接管 TCP，
     * 它的回包要经 TUN 送回；若本应用 UID 被排除，回包会走物理网卡，所有 TCP 连接都会失败。
     * 内核自己的出站 socket 都经过 protect()，不受影响。
     */
    private fun overrides(settings: Settings) = OverrideOptions().apply {
        autoRedirect = false
        if (settings.allowedApps.isNotEmpty()) {
            includePackage = StringArray((settings.allowedApps + packageName).toList())
        }
    }

    // ---------------------------------------------------------------- TUN

    /** 由内核在启动/重载时调用（控制线程或内核线程）。 */
    fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("没有 VPN 授权")
        val builder = Builder()
            .setSession("MineReality")
            .setMtu(options.mtu)
            // 不调用 setMetered(false)：默认跟随底层网络，走移动数据时应用能正确知道"按流量计费"。

        options.inet4Address.let { while (it.hasNext()) it.next().let { p -> builder.addAddress(p.address(), p.prefix()) } }
        options.inet6Address.let { while (it.hasNext()) it.next().let { p -> builder.addAddress(p.address(), p.prefix()) } }

        if (options.dnsMode.value != Libbox.DNSModeDisabled) {
            val dns = options.dnsServerAddress
            while (dns.hasNext()) builder.addDnsServer(dns.next())
        }

        if (options.autoRoute) {
            val r4 = options.inet4RouteAddress
            if (r4.hasNext()) {
                while (r4.hasNext()) builder.addRoute(r4.next().toIpPrefix())
            } else {
                builder.addRoute("0.0.0.0", 0)
            }
            val r6 = options.inet6RouteAddress
            if (r6.hasNext()) {
                while (r6.hasNext()) builder.addRoute(r6.next().toIpPrefix())
            } else {
                builder.addRoute("::", 0)
            }
            // 排除路由失败只跳过该条（最坏是这段地址多走一次 TUN），不让整个连接失败。
            val excludes = buildList {
                val e4 = options.inet4RouteExcludeAddress
                while (e4.hasNext()) add(e4.next())
                val e6 = options.inet6RouteExcludeAddress
                while (e6.hasNext()) add(e6.next())
            }
            for (prefix in excludes) {
                try {
                    builder.excludeRoute(prefix.toIpPrefix())
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "skip exclude route ${prefix.address()}/${prefix.prefix()}: ${e.message}")
                }
            }
        }

        // 分应用：由系统内核分流，白名单外的流量根本不进 TUN。
        val include = options.includePackage.toList()
        val exclude = options.excludePackage.toList()
        if (include.isNotEmpty()) {
            var added = 0
            for (pkg in include) {
                try {
                    builder.addAllowedApplication(pkg)
                    added++
                } catch (e: PackageManager.NameNotFoundException) {
                    Log.w(TAG, "skip missing package $pkg")
                }
            }
            // 白名单里的应用全部卸载时，不能退化成"全部应用走 VPN"。
            if (added == 0) builder.addAllowedApplication(packageName)
            Log.i(TAG, "per-app: $added packages")
        } else {
            for (pkg in exclude) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }

        val pfd = builder.establish() ?: error("VPN 未授权或已被撤销")
        // 重载时先建立新接口再关闭旧接口，避免中间出现流量泄漏的空窗。
        val old = tunFd
        tunFd = pfd
        old?.let { runCatching { it.close() } }
        return pfd.fd
    }

    private fun io.nekohasekai.libbox.RoutePrefix.toIpPrefix() =
        android.net.IpPrefix(java.net.InetAddress.getByName(address()), prefix())

    // ---------------------------------------------------------------- Doze

    private val idleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val idle = getSystemService(PowerManager::class.java).isDeviceIdleMode
            post {
                val server = commandServer ?: return@post
                // 深度休眠时关闭空闲连接并暂停内核定时器，唤醒后恢复。
                if (idle) server.pause() else server.wake()
            }
        }
    }

    private fun registerIdleReceiver() {
        if (idleReceiverRegistered) return
        registerReceiver(idleReceiver, IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED), RECEIVER_NOT_EXPORTED)
        idleReceiverRegistered = true
    }

    private fun unregisterIdleReceiver() {
        if (!idleReceiverRegistered) return
        runCatching { unregisterReceiver(idleReceiver) }
        idleReceiverRegistered = false
    }

    // ---------------------------------------------------------------- libbox

    private fun ensureLibbox() {
        if (libboxReady) return
        val work = BoxFiles.workDir(this)
        Libbox.setup(
            SetupOptions().also {
                it.basePath = filesDir.path
                it.workingPath = work.path
                it.tempPath = cacheDir.path
                it.fixAndroidStack = false
                it.logMaxLines = 300
                it.debug = BuildConfig.DEBUG
                it.crashReportSource = "vpn"
                it.appVersion = BuildConfig.VERSION_CODE.toString()
                it.appMarketingVersion = BuildConfig.VERSION_NAME
                it.oomKillerEnabled = false
                it.oomKillerDisabled = true
                it.powerReportEnabled = false
            },
        )
        libboxReady = true
    }

    private val handler = object : CommandServerHandler {
        override fun serviceStop() {
            post { stopInternal(null) }
        }

        override fun serviceReload() {
            post { reloadInternal() }
        }

        override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
            available = false
            enabled = false
        }

        override fun setSystemProxyEnabled(isEnabled: Boolean) {}

        override fun triggerNativeCrash() {}

        override fun writeDebugMessage(message: String?) {
            Log.d("sing-box", message.orEmpty())
        }

        override fun connectSSHAgent(): Int = -1
    }

    // ---------------------------------------------------------------- 状态与 IPC

    private fun setState(newState: Int, error: String?) {
        synchronized(callbacks) {
            state = newState
            lastError = error
            VpnStatus.state = newState
            VpnStatus.nodeName = nodeName
            val n = callbacks.beginBroadcast()
            try {
                for (i in 0 until n) {
                    runCatching { callbacks.getBroadcastItem(i).onStateChanged(newState, error) }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
        MineTileService.requestUpdate(this)
        if (newState == VpnState.STOPPED) {
            sendBroadcast(
                Intent(VpnState.ACTION_STOPPED).setPackage(packageName).putExtra(VpnState.EXTRA_ERROR, error),
            )
        }
    }

    fun sendCoreNotification(n: Notification) {
        Log.i(TAG, "core notification: ${n.title} ${n.body}")
    }

    private val binder = object : IVpnService.Stub() {
        override fun getState(): Int = state
        override fun getLastError(): String? = lastError
        override fun stop() {
            post { stopInternal(null) }
        }

        override fun reload() {
            post { reloadInternal() }
        }

        override fun registerCallback(callback: IVpnCallback) {
            synchronized(callbacks) { callbacks.register(callback) }
            runCatching { callback.onStateChanged(state, lastError) }
        }

        override fun unregisterCallback(callback: IVpnCallback) {
            synchronized(callbacks) { callbacks.unregister(callback) }
        }
    }

    companion object {
        private const val TAG = "MineVpnService"

        /** Libbox.setup 每个进程只能调用一次。 */
        @Volatile private var libboxReady = false
    }
}
