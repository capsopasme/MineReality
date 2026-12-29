package com.capsopasme.minereal.vpn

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
import com.capsopasme.minereal.BuildConfig
import com.capsopasme.minereal.IVpnCallback
import com.capsopasme.minereal.IVpnService
import com.capsopasme.minereal.core.ConfigBuilder
import com.capsopasme.minereal.core.LogRedactor
import com.capsopasme.minereal.data.Settings
import com.capsopasme.minereal.data.Store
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

    /** 已收到、但控制线程还没处理的"开"命令数。 */
    private val pendingStarts = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastStartId = 0

    private lateinit var notification: ServiceNotification
    private lateinit var monitor: NetworkMonitor
    private lateinit var platform: BoxPlatform

    // 以下字段只在控制线程访问
    private var commandServer: CommandServer? = null
    /** openTun 可能在内核的线程里被调用，teardown 在控制线程读。 */
    @Volatile
    private var tunFd: ParcelFileDescriptor? = null
    /** 本应用 TUN 的网卡名，由 [BoxPlatform] 在内核线程写入。 */
    @Volatile var tunName: String? = null
    @Volatile private var nodeName: String = ""
    /** 连上时的 elapsedRealtime，未连接为 0；切换节点（重载）不重置。 */
    @Volatile private var connectedAt = 0L
    private var receiversRegistered = false

    override fun onCreate() {
        super.onCreate()
        notification = ServiceNotification(this)
        // 同一网卡上换了网络或 IPv4 地址（例如换 Wi-Fi 热点）：内核按网卡名+序号判断，不会自己重置，这里补上
        monitor = NetworkMonitor(this) { post { resetNetworkInternal() } }
        platform = BoxPlatform(this, monitor, LocalResolver(monitor))
        // 上一次若在内核启动途中被强杀，finally 没机会执行，明文配置快照会留到现在
        post { removeConfigSnapshot() }
    }

    /**
     * 开 / 关命令都只在控制线程上按顺序执行，这里只做系统要求必须同步完成的事（startForeground）。
     *
     * 停止时用 [stopSelfResult] 而不是 stopSelf()：如果"关"还在排队时又来了"开"，
     * 服务不能被这次停止结束掉。[pendingStarts] 先于 [lastStartId] 更新，
     * 停止时反过来先读 [lastStartId]，两者配合保证不会误停（见 [exitForeground]）。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == VpnState.ACTION_STOP) {
            lastStartId = startId
            post { stopInternal(null) }
            return START_NOT_STICKY
        }
        if (intent?.action == VpnState.ACTION_RELOAD) {
            // 只有界面确认服务在运行时才会发。没在连接时重载什么也不做，按停止的规则结束这次启动。
            lastStartId = startId
            post {
                reloadInternal()
                if (state == VpnState.STOPPED) exitForeground()
            }
            // 返回值会覆盖服务的"被杀后是否重建"：只在连接中/已连接时保持 STICKY，
            // 否则进程恰好在 exitForeground 前被杀时，系统会以 null intent 重建并把 VPN 连上。
            // 还没轮到控制线程执行的"开"也算（此时 state 仍是 STOPPED）：否则这里会覆盖掉它的 START_STICKY
            val running = state == VpnState.STARTED || state == VpnState.STARTING || pendingStarts.get() > 0
            return if (running) START_STICKY else START_NOT_STICKY
        }
        // ACTION_START、系统"始终开启的 VPN"（action = android.net.VpnService）或进程重建（intent = null）
        if (prepare(this) != null) {
            // 调用方（界面/磁贴/遥控）应先完成授权；这里只防点击与授权被撤销之间的极小窗口。
            lastStartId = startId
            // 经 startForegroundService 启动后，不调用 startForeground 就停止会被系统判为崩溃。
            // 没有授权时 systemExempted 可能被拒绝，尽力而为。
            val stopped = state == VpnState.STOPPED
            runCatching {
                startForeground(
                    ServiceNotification.ID,
                    if (stopped) notification.build("没有 VPN 授权", null, withStopAction = false) else connectedNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
                )
            }.onFailure { Log.w(TAG, "startForeground without VPN permission refused", it) }
            if (!stopped) return START_STICKY // 授权被撤销时 onRevoke 会负责停止
            stopForeground(STOP_FOREGROUND_REMOVE)
            setState(VpnState.STOPPED, "没有 VPN 授权，请在应用内重新连接")
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        pendingStarts.incrementAndGet()
        lastStartId = startId
        // 每次 startForegroundService 都必须调用 startForeground，否则系统会判定超时并崩溃。
        val n = if (state == VpnState.STARTED) {
            connectedNotification()
        } else {
            notification.build("正在连接…", null, withStopAction = false)
        }
        try {
            startForeground(ServiceNotification.ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } catch (e: Exception) {
            // 进程被杀后由系统重建（START_STICKY，intent = null）时，若不在后台启动豁免内会被拒绝。
            // 不能崩溃：放弃这次启动。断网保护的规则仍在，白名单应用保持断网，不会直连。
            Log.w(TAG, "startForeground refused", e)
            pendingStarts.decrementAndGet()
            if (state == VpnState.STOPPED) {
                setState(VpnState.STOPPED, "系统拒绝在后台启动 VPN，请手动重新连接")
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            // 已在运行：返回值决定被杀后是否重建，保持 STICKY
            return START_STICKY
        }
        post { startInternal() }
        // 连接期间进程被系统杀掉时自动重建并重连（intent = null）。手动断开会 stopSelf，不会被重建。
        return START_STICKY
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
        // 正常停止时这里状态已是 STOPPED；被系统直接销毁时也要清理并把状态改回来，
        // 否则磁贴和界面会一直显示"已连接"。
        post {
            if (state != VpnState.STOPPED) {
                teardown()
                setState(VpnState.STOPPED, "VPN 服务已被系统结束")
            }
            monitor.quit()
            callbacks.kill()
        }
        control.shutdown()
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
        pendingStarts.decrementAndGet()
        if (state != VpnState.STOPPED) {
            if (state == VpnState.STARTED && !VpnNetworks.ownVpnUp(this)) {
                // 报告已连接，但系统里已没有本应用的 VPN 网络：用户此时点"开"就是要恢复，
                // 原地重建（断网保护规则保留，连上后重新写入）。磁贴也正是在这种情况下显示"未连接"。
                Log.w(TAG, "VPN network missing while STARTED, reconnecting")
                teardown()
            } else {
                // 已在运行：重复的"开"。重新报告一次当前状态，让刚点击的磁贴立刻回到真实状态。
                setState(state, lastError)
                return
            }
        }
        setState(VpnState.STARTING, null)
        try {
            // 若之前排队的"关"已经撤下了前台通知，这里重新进入前台。
            // 放在 try 里：期间 VPN 授权被撤销时会抛异常，按启动失败处理，不能让进程崩溃。
            startForeground(
                ServiceNotification.ID,
                notification.build("正在连接…", null, withStopAction = false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
            )
            val profile = Store.load(this)
            val node = profile.selected ?: throw IllegalStateException("还没有节点，请先导入")
            // 界面、磁贴、遥控都会先拦；这里兜住"始终开启的 VPN"和进程重建
            check(profile.settings.hasTarget) { NO_TARGET }
            ensureLibbox()
            // 不调用 server.start()：那只是给 CommandClient 用的 gRPC unix socket 监听，本应用不用。
            val server = CommandServer(handler, platform)
            commandServer = server
            monitor.start()
            // 内核在解析配置之前就写下快照：启动失败抛异常时也要删
            try {
                server.startOrReloadService(buildConfig(node, profile.settings, fresh = true), overrides(profile.settings))
            } finally {
                removeConfigSnapshot()
            }
            nodeName = node.name
            registerReceivers()
            // tun 已建立，再写断网保护规则（先于 STARTED，界面收到状态时能读到规则是否生效）
            syncKillSwitch(profile.settings)
            // 等系统登记好 VPN 网络再报告：否则界面/磁贴马上去查会看不到它，误判"VPN 网络已丢失"
            if (!VpnNetworks.awaitOwnVpn(this)) Log.w(TAG, "VPN network not visible after start")
            connectedAt = android.os.SystemClock.elapsedRealtime()
            setState(VpnState.STARTED, null)
            notification.update(connectedNotification())
            watchLogSize(profile.settings.debugLog)
            if (profile.settings.killSwitch) restoreExemption()
        } catch (e: Throwable) {
            logFailure("start failed", e)
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun reloadInternal() {
        val server = commandServer ?: return
        if (state != VpnState.STARTED) return
        try {
            val profile = Store.load(this)
            val node = profile.selected ?: throw IllegalStateException("没有可用节点")
            if (!profile.settings.hasTarget) {
                // 白名单被清空：没有要代理、也没有要保护的应用了，按手动断开处理（连同断网保护一起解除）
                stopInternal("没有选择要代理的应用，已断开")
                return
            }
            // 用户关掉了断网保护：先移除规则再重载。放在后面的话，一旦重载失败，
            // 规则会按"意外退出"保留下来，白名单应用断网，而用户已经不要这个保护了
            if (!profile.settings.killSwitch) liftKillSwitch()
            try {
                server.startOrReloadService(buildConfig(node, profile.settings, fresh = false), overrides(profile.settings))
            } finally {
                removeConfigSnapshot()
            }
            nodeName = node.name
            // 白名单、局域网开关或断网保护开关可能变了。关掉的情况上面已经处理，不再试第二次：
            // su 没有响应时每次要等 10 秒，移除失败的规则断开时还会再试
            if (profile.settings.killSwitch) syncKillSwitch(profile.settings)
            // 重建 tun 时系统可能换一个新的 VPN 网络，同样等它登记好
            if (!VpnNetworks.awaitOwnVpn(this)) Log.w(TAG, "VPN network not visible after reload")
            notification.update(connectedNotification())
            watchLogSize(profile.settings.debugLog)
            setState(VpnState.STARTED, null)
        } catch (e: Throwable) {
            logFailure("reload failed", e)
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 关闭全部现有连接，让应用在新网络上重连。sing-box 的默认网卡监听只在网卡名或序号变化时重置，
     * 同一网卡换了网络（换 Wi-Fi 热点、移动数据重新分配 IPv4）时旧连接会一直卡在失效的出口上重传。
     */
    private fun resetNetworkInternal() {
        if (state != VpnState.STARTED) return
        val server = commandServer ?: return
        Log.i(TAG, "same-interface network change, resetting connections")
        runCatching { server.resetNetwork() }.onFailure { Log.w(TAG, "resetNetwork", it) }
    }

    /**
     * 手动断开（界面、磁贴、通知、遥控、系统设置里断开或被其他 VPN 接管）：同时解除断网保护，
     * 白名单应用恢复直连。意外退出（进程被杀、[fail]）不走这里，规则保留。
     */
    private fun stopInternal(reason: String?) {
        if (state == VpnState.STOPPED) {
            // 重复的"关"：重新报告一次，让刚点击的磁贴立刻回到真实状态。
            // VPN 意外退出后残留的断网保护也在这里解除。
            liftKillSwitch()
            setState(VpnState.STOPPED, lastError)
            exitForeground()
            return
        }
        setState(VpnState.STOPPING, null)
        teardown()
        liftKillSwitch()
        setState(VpnState.STOPPED, reason)
        exitForeground()
    }

    /**
     * 启动/重载失败：断网保护规则若已存在（例如进程被杀后的自动重连失败）就保留，
     * 宁可白名单应用断网也不直连；界面会提示并提供「解除」。
     */
    private fun fail(message: String) {
        teardown()
        setState(VpnState.STOPPED, message)
        exitForeground()
    }

    /**
     * 撤下前台通知并结束服务——除非还有"开"在排队。
     * 先读 [lastStartId] 再看 [pendingStarts]（与 onStartCommand 的写入顺序相反）：
     * 读到旧 id 时，若之后又来了"开"，系统记录的最新 id 已变，stopSelfResult 不会停；
     * 读到新 id 时，对应的 pendingStarts 一定已经加过，这里不会停。
     */
    private fun exitForeground() {
        val id = lastStartId
        if (pendingStarts.get() > 0) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(id)
    }

    // ---------------------------------------------------------------- 断网保护（控制线程）

    /** 最近一次写规则失败的原因，显示在通知里。 */
    @Volatile private var killSwitchError: String? = null

    private fun syncKillSwitch(settings: Settings) {
        killSwitchError = null
        if (!settings.killSwitch) {
            if (KillSwitch.isActive(this)) KillSwitch.remove(this)
            return
        }
        val own = android.os.Process.myUid()
        val uids = if (settings.globalProxy) {
            null
        } else {
            val apps = settings.allowedApps.mapNotNullTo(sortedSetOf<Int>()) { pkg ->
                runCatching { packageManager.getPackageUid(pkg, 0) }.getOrNull()
            }.apply { remove(own) }
            // 系统会把白名单应用的 SDK Sandbox 进程（uid + 10000）也纳入 VPN：同样要放行进 tun、拦住直连
            apps + apps.mapNotNull(KillSwitch::sdkSandboxUid)
        }
        val result = KillSwitch.apply(this, uids, own, settings.bypassLan, tunName)
        if (!result.ok) killSwitchError = result.message ?: "断网保护未生效"
    }

    private fun liftKillSwitch() {
        killSwitchError = null
        if (KillSwitch.isActive(this)) KillSwitch.remove(this)
    }

    private fun connectedNotification() = notification.build(
        "已连接",
        killSwitchError?.let { "$nodeName · 断网保护未生效" } ?: nodeName,
        withStopAction = true,
    )

    /**
     * 已授权 root（开了断网保护）且被电量管家移出了 Doze 白名单：连上后顺带恢复一次，没有任何定时器。
     * 放到单独的线程：su 响应慢时（最长 10 秒）控制线程不必等它，紧接着的"断开"能立刻拆掉 VPN。
     */
    private fun restoreExemption() {
        val app = applicationContext
        Thread({
            runCatching { if (!BackgroundExemption.isExempt(app)) BackgroundExemption.restore(app) }
                .onFailure { Log.w(TAG, "restore background exemption", it) }
        }, "restore-exemption").apply { isDaemon = true }.start()
    }

    private fun teardown() {
        watchLogSize(false)
        unregisterReceivers()
        commandServer?.let { server ->
            runCatching { server.closeService() }.onFailure { Log.w(TAG, "closeService", it) }
            runCatching { server.close() }.onFailure { Log.w(TAG, "close", it) }
        }
        commandServer = null
        tunFd?.let { runCatching { it.close() } }
        tunFd = null
        tunName = null
        monitor.stop()
    }

    /** 当前日志文件里记录的节点与是否详细日志（只在控制线程访问）。 */
    private var logNodeId: String? = null
    private var logDebug = false

    /**
     * 每次连接重新开始一个日志文件。重载时以下情况也重新开始：
     * - 超过 [LOG_MAX_BYTES]：打开详细日志后长时间不断开也不会无限增长；
     * - 换了节点：日志里只会出现当前节点的地址，复制日志时的脱敏总能覆盖到（删掉的节点不会残留）；
     * - 关掉了详细日志：之前的访问记录随之清除。
     */
    private fun buildConfig(node: com.capsopasme.minereal.data.Node, settings: Settings, fresh: Boolean): String {
        val log = BoxFiles.logFile(this)
        val restart = fresh || log.length() > LOG_MAX_BYTES || node.id != logNodeId || (logDebug && !settings.debugLog)
        if (restart) log.delete()
        logNodeId = node.id
        logDebug = settings.debugLog
        return ConfigBuilder.build(node, settings, log.path, ChinaIpList.install(this).path)
    }

    /**
     * 日志超过上限就原地清空（内核以追加方式打开，清空后接着从头写，不需要重载）。
     * 平时只记错误、写得很慢，不设定时器，搭休眠切换的便车检查；
     * 详细日志写得快，只在打开期间每 [LOG_CHECK_MS] 看一次（Handler 按亮屏/运行时间计时，不会唤醒设备）。
     */
    private fun trimLog() {
        val log = BoxFiles.logFile(this)
        if (log.length() <= LOG_MAX_BYTES) return
        runCatching { java.io.RandomAccessFile(log, "rw").use { it.setLength(0) } }
            .onFailure { Log.w(TAG, "trim log", it) }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val logCheck = object : Runnable {
        override fun run() {
            post { trimLog() }
            main.postDelayed(this, LOG_CHECK_MS)
        }
    }

    private fun watchLogSize(debug: Boolean) {
        main.removeCallbacks(logCheck)
        if (debug) main.postDelayed(logCheck, LOG_CHECK_MS)
    }

    /** 内核报错里常带节点地址，写进 logcat 之前先脱敏。 */
    private fun logFailure(what: String, e: Throwable) {
        Log.e(TAG, "$what: " + LogRedactor.redact(e.stackTraceToString(), Store.load(this).nodes))
    }

    /**
     * 内核每次启动/重载的第一步就把完整配置（含 UUID、公钥、服务器地址）写到 `files/configuration.json`，
     * 只供崩溃报告附带。本应用不收集崩溃报告：用完即删，不留明文凭据。
     * 旧版本开过 `cache_file`，留下的 `cache.db`（全部查询过的域名）也一并删除。
     */
    private fun removeConfigSnapshot() {
        runCatching { File(filesDir, "configuration.json").delete() }
        runCatching { File(BoxFiles.workDir(this), "cache.db").delete() }
        runCatching { File(filesDir, "cache.db").delete() }
    }

    /**
     * 本应用自身必须在 VPN 内：TUN 的 system 栈由本进程内的本地监听 socket 接管 TCP，
     * 它的回包要经 TUN 送回；若本应用 UID 被排除，回包会走物理网卡，所有 TCP 连接都会失败。
     * 内核自己的出站 socket 都经过 protect()，不受影响。
     */
    private fun overrides(settings: Settings) = OverrideOptions().apply {
        autoRedirect = false
        // 不是全局模式就一定带上名单（至少有本应用自己）：名单为空在安卓上等于"全部应用"
        if (!settings.globalProxy) {
            includePackage = StringArray((settings.allowedApps + packageName).toList())
        }
    }

    // ---------------------------------------------------------------- TUN

    /** 由内核在启动/重载时调用（控制线程或内核线程）。 */
    fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("没有 VPN 授权")
        val builder = Builder()
            .setSession("MineReal")
            .setMtu(options.mtu)
            // targetSdk ≥ Q 时 VPN 默认被当成计费网络（连 Wi-Fi 也一样）；
            // 必须显式 setMetered(false) 才会跟随底层网络：Wi-Fi 不计费，移动数据计费。
            .setMetered(false)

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

    // ---------------------------------------------------------------- 系统广播（只在连接期间注册）

    /**
     * 白名单应用卸载后重装会换 UID，而 VPN 和断网保护都按建立时的 UID 匹配，系统也不会更新它们：
     * 不处理的话它会用真实 IP 直连，界面却仍显示已勾选。重载一次，按新的 UID 重建。
     * 覆盖更新不换 UID，不处理。只有装应用时才触发，平时没有任何开销。
     */
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            val pkg = intent.data?.schemeSpecificPart ?: return
            post {
                if (state != VpnState.STARTED || !Store.load(this@MineVpnService).settings.isWhitelisted(pkg)) return@post
                Log.i(TAG, "whitelisted app reinstalled, reloading")
                reloadInternal()
            }
        }
    }

    private val idleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val idle = getSystemService(PowerManager::class.java).isDeviceIdleMode
            post {
                trimLog()
                val server = commandServer ?: return@post
                // 深度休眠时关闭空闲连接并暂停内核定时器，唤醒后恢复。
                if (idle) server.pause() else server.wake()
            }
        }
    }

    private fun registerReceivers() {
        if (receiversRegistered) return
        registerReceiver(idleReceiver, IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED), RECEIVER_NOT_EXPORTED)
        registerReceiver(
            packageReceiver,
            IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") },
            RECEIVER_NOT_EXPORTED,
        )
        receiversRegistered = true
        // 广播只报告变化：若启动时（例如进程被杀后重建）设备已在深度休眠，立即补一次暂停。
        if (getSystemService(PowerManager::class.java).isDeviceIdleMode) commandServer?.pause()
    }

    private fun unregisterReceivers() {
        if (!receiversRegistered) return
        runCatching { unregisterReceiver(idleReceiver) }
        runCatching { unregisterReceiver(packageReceiver) }
        receiversRegistered = false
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
                it.crashReportSource = BoxFiles.CRASH_SOURCE
                it.appVersion = BuildConfig.VERSION_CODE.toString()
                it.appMarketingVersion = BuildConfig.VERSION_NAME
                it.oomKillerEnabled = false
                it.oomKillerDisabled = true
                it.powerReportEnabled = false
            },
        )
        // setup 把 Go 的崩溃输出指向工作目录里的文件，下次启动时再归档，从不清理。本应用不收集崩溃报告，
        // 里面却可能有节点地址和访问的域名：打开之后就删掉，内核仍写得进去，但进程一退出内容就没了。
        // 需要排查时，系统自己会留一份 native 崩溃记录（/data/tombstones，要 root）。
        BoxFiles.removeCrashReports(work)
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
            if (newState != VpnState.STARTED) connectedAt = 0L
            VpnStatus.update(newState, nodeName, error)
            val n = callbacks.beginBroadcast()
            try {
                for (i in 0 until n) {
                    runCatching { callbacks.getBroadcastItem(i).onStateChanged(newState, error, nodeName, connectedAt) }
                        .onFailure { Log.w(TAG, "state callback failed", it) }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
        if (newState == VpnState.STOPPED) {
            sendBroadcast(
                Intent(VpnState.ACTION_STOPPED).setPackage(packageName)
                    .putExtra(VpnState.EXTRA_ERROR, error)
                    .putExtra(VpnState.EXTRA_AT, android.os.SystemClock.elapsedRealtime()),
            )
        }
    }

    fun sendCoreNotification(n: Notification) {
        Log.i(TAG, "core notification: " + LogRedactor.redact("${n.title} ${n.body}", Store.load(this).nodes))
    }

    /**
     * 注意名称解析：IVpnService 是 Java 接口，有 getState()/getLastError()。在这个匿名 Stub 里直接写
     * `state`、`lastError`，Kotlin 会解析成 Stub 自身的合成属性（即调用 getState()/getLastError()），
     * 而不是外层字段——getState() 里再读 `state` 就是无限递归（StackOverflowError）。
     * 所以这里读外层状态一律写 `this@MineVpnService.`。
     */
    private val binder = object : IVpnService.Stub() {
        override fun getState(): Int = this@MineVpnService.state
        override fun getLastError(): String? = this@MineVpnService.lastError
        override fun stop() {
            post { stopInternal(null) }
        }

        override fun reload() {
            post { reloadInternal() }
        }

        override fun registerCallback(callback: IVpnCallback) {
            // 注册和发首个快照放在同一把锁里：setState 广播也持这把锁，新注册端不会先收到新状态、
            // 再被这里的旧快照覆盖（oneway 调用不阻塞，持锁发送没有死锁风险）
            synchronized(callbacks) {
                callbacks.register(callback)
                val s = this@MineVpnService
                runCatching { callback.onStateChanged(s.state, s.lastError, s.nodeName, s.connectedAt) }
                    .onFailure { Log.w(TAG, "initial state callback failed", it) }
            }
        }

        override fun unregisterCallback(callback: IVpnCallback) {
            synchronized(callbacks) { callbacks.unregister(callback) }
        }
    }

    companion object {
        private const val TAG = "MineVpnService"
        private const val LOG_MAX_BYTES = 4L * 1024 * 1024
        private const val LOG_CHECK_MS = 5 * 60_000L

        private const val NO_TARGET = "还没有选择要代理的应用，请先在「分应用代理」里勾选"

        /** Libbox.setup 每个进程只能调用一次。 */
        @Volatile private var libboxReady = false
    }
}
