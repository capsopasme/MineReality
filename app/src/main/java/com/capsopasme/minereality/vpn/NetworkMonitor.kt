package com.capsopasme.minereality.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import io.nekohasekai.libbox.InterfaceUpdateListener
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 跟踪系统默认（底层）网络，通知 sing-box 切换出站接口。
 *
 * - 用 registerBestMatchingNetworkCallback：只拿到"那一个"默认网络，而不是所有满足条件的网络；
 *   请求默认带 NOT_VPN，不会把自己的 TUN 当成默认网络。
 * - 不处理 onCapabilitiesChanged：它主要由信号强度、验证状态等变化触发（移动网络下很频繁），
 *   与出站接口无关。换网络走 onAvailable，换地址走 onLinkPropertiesChanged。
 * - 只有网络/网卡/地址真的变化才通知内核，避免无谓地重置连接（重置连接本身会唤醒基带）。
 * - 新网络刚出现时网卡可能还没就绪：在监听线程上延迟重试，不睡眠、不阻塞任何线程。
 * - 网络事件去抖 [DEBOUNCE_MS]：Wi-Fi 边缘、双通道切换时成串到来的 onLost/onAvailable/地址变化只处理最后一次，
 *   不会连续重置连接。内核启动时的那次同步回调（[setListener]）不去抖。
 * - 同一网卡上换了网络、IPv4 地址或 IPv6 前缀：sing-box 只按网卡名+序号判断，会忽略这次通知，
 *   由 [onSameInterfaceChange] 让服务主动重置连接。
 * - 不调用 setUnderlyingNetworks：出站 socket 只做 protect、不绑定到某个 Network，
 *   此时系统默认就让 VPN 跟随当前默认网络（计费、断网状态即时同步）；自己设置反而会带上去抖的延迟。
 *
 * @param onSameInterfaceChange 在监听线程调用，调用方自行切到自己的线程。
 */
class NetworkMonitor(context: Context, private val onSameInterfaceChange: () -> Unit) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val thread = HandlerThread("network-monitor").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var defaultNetwork: Network? = null

    /** 只用来等待/唤醒 [awaitDefaultNetwork]，持锁期间不调用任何外部代码。 */
    private val networkLock = ReentrantLock()
    private val networkArrived = networkLock.newCondition()

    // 与上游客户端一致：不加锁（内核在持有自身锁时回调这里，加锁有死锁风险），
    // 去重字段只是优化，偶发竞争最多多通知一次。
    @Volatile private var listener: InterfaceUpdateListener? = null
    @Volatile private var lastName: String? = null
    @Volatile private var lastIndex = -2
    @Volatile private var lastNetwork: Network? = null
    @Volatile private var lastAddresses: Set<String> = emptySet()
    /** 这两个只用于判断要不要重置连接：IPv6 临时地址轮换不算（见 [attempt]）。 */
    @Volatile private var lastV4: Set<String> = emptySet()
    @Volatile private var lastPrefixes: Set<String> = emptySet()
    private var registered = false

    // 只在监听线程访问
    private var retries = 0
    private val retry = object : Runnable {
        override fun run() {
            if (attempt(force = false)) return
            if (++retries < MAX_RETRIES) {
                handler.postDelayed(this, RETRY_DELAY_MS)
            } else {
                Log.w(TAG, "default network has no usable interface yet")
            }
        }
    }

    /** 去抖后的网络事件处理（监听线程）。 */
    private val settle = Runnable {
        if (!attempt(force = false)) scheduleRetry() else handler.removeCallbacks(retry)
    }

    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        .build()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            setDefaultNetwork(network)
            onNetworkEvent()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            // 同一网络上地址变化（例如移动数据重新分配 IP）：旧连接已失效，需要内核重置。
            if (network == defaultNetwork) onNetworkEvent()
        }

        override fun onLost(network: Network) {
            if (network == defaultNetwork) {
                setDefaultNetwork(null)
                onNetworkEvent()
            }
        }
    }

    /** 在服务控制线程调用；先同步取一次当前网络，保证内核启动时立即拿到默认接口。 */
    fun start() {
        if (registered) return
        // 此时自己的 TUN 还没建立，但若有别的 VPN 刚被接管还没拆除，activeNetwork 会是它：不能当成底层网络
        setDefaultNetwork(
            connectivity.activeNetwork?.takeUnless { n ->
                connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != false
            },
        )
        connectivity.registerBestMatchingNetworkCallback(request, callback, handler)
        registered = true
    }

    fun stop() {
        if (!registered) return
        runCatching { connectivity.unregisterNetworkCallback(callback) }
        registered = false
        listener = null
        handler.removeCallbacks(retry)
        handler.removeCallbacks(settle)
        resetDedup()
    }

    fun quit() {
        stop()
        thread.quitSafely()
    }

    private fun setDefaultNetwork(network: Network?) = networkLock.withLock {
        defaultNetwork = network
        if (network != null) networkArrived.signalAll()
    }

    /** 当前默认网络；此刻没有就最多等 [timeoutMs]。会阻塞，不要在监听线程或主线程调用。 */
    fun awaitDefaultNetwork(timeoutMs: Long): Network? {
        defaultNetwork?.let { return it }
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        networkLock.withLock {
            while (defaultNetwork == null) {
                if (left <= 0) return null
                left = networkArrived.awaitNanos(left)
            }
            return defaultNetwork
        }
    }

    /**
     * 内核启动监听时同步回调一次当前默认网络（与上游行为一致）。在内核线程调用：
     * 只尝试一次，没就绪就交给监听线程重试，绝不在这里等待。
     */
    fun setListener(newListener: InterfaceUpdateListener?) {
        listener = newListener
        resetDedup()
        if (newListener != null && !attempt(force = true)) {
            handler.post { scheduleRetry() }
        }
    }

    /** 监听线程。 */
    private fun onNetworkEvent() {
        handler.removeCallbacks(retry)
        handler.removeCallbacks(settle)
        handler.postDelayed(settle, DEBOUNCE_MS)
    }

    /** 监听线程。 */
    private fun scheduleRetry() {
        handler.removeCallbacks(retry)
        retries = 0
        handler.postDelayed(retry, RETRY_DELAY_MS)
    }

    private fun resetDedup() {
        lastName = null
        lastIndex = -2
        lastNetwork = null
        lastAddresses = emptySet()
        lastV4 = emptySet()
        lastPrefixes = emptySet()
    }

    /** @return false 表示默认网络的网卡还没就绪，需要稍后重试。 */
    private fun attempt(force: Boolean): Boolean {
        val l = listener ?: return true
        val network = defaultNetwork
        if (network == null) {
            if (force || lastIndex != -1) {
                lastName = ""
                lastIndex = -1
                lastNetwork = null
                lastAddresses = emptySet()
                lastV4 = emptySet()
                lastPrefixes = emptySet()
                l.updateDefaultInterface("", -1, false, false)
            }
            return true
        }
        val link = connectivity.getLinkProperties(network) ?: return false
        val name = link.interfaceName ?: return false
        val index = runCatching { NetworkInterface.getByName(name)?.index }.getOrNull() ?: return false
        // 只比较 IPv4：移动网络的 IPv6 临时地址会定期轮换，但不影响已有连接，不应触发重置。
        val all = link.linkAddresses.map { it.address }
        val v4 = all.filterIsInstance<java.net.Inet4Address>().mapTo(HashSet()) { it.hostAddress.orEmpty() }
        val addresses = v4.ifEmpty { all.mapTo(HashSet()) { it.hostAddress.orEmpty() } }
        // IPv6 只看 /64 前缀：临时地址轮换只变后 64 位。原来的前缀一个都不剩才算换了地址
        // （光猫重新拨号、运营商重新分配），走旧地址的连接已经不可能再收到回包。
        val prefixes = globalPrefixes(all)
        val renumbered = prefixesReplaced(lastPrefixes, prefixes)
        // 前缀短暂消失时保留旧值，等新前缀出现再比较：不会漏掉，也不会重置两次
        lastPrefixes = if (network == lastNetwork) prefixes.ifEmpty { lastPrefixes } else prefixes
        // 只有"真的换了网络"才通知：网络对象、网卡或地址变化。
        // 换 Wi-Fi 热点时网卡名不变但网络对象变了，也必须通知。
        val changed = network != lastNetwork || name != lastName || index != lastIndex || addresses != lastAddresses || renumbered
        if (force || changed) {
            // 网卡名和序号都没变，只是换了网络对象或地址：内核会忽略这次通知，需要额外重置连接。
            val sameInterface = !force && lastIndex >= 0 && name == lastName && index == lastIndex &&
                (network != lastNetwork || v4 != lastV4 || renumbered)
            lastName = name
            lastIndex = index
            lastNetwork = network
            lastAddresses = addresses
            lastV4 = v4
            Log.i(TAG, "default interface: $name ($index)")
            l.updateDefaultInterface(name, index, false, false)
            if (sameInterface) onSameInterfaceChange()
        }
        return true
    }

    companion object {
        private const val TAG = "NetworkMonitor"
        private const val MAX_RETRIES = 10
        private const val RETRY_DELAY_MS = 100L
        private const val DEBOUNCE_MS = 400L

        /** 公网 IPv6 地址的 /64 前缀（十六进制）。链路本地、fc00::/7 等不算。 */
        internal fun globalPrefixes(addresses: List<InetAddress>): Set<String> =
            addresses.filterIsInstance<Inet6Address>()
                .map { it.address }
                .filter { it[0].toInt() and 0xe0 == 0x20 } // 2000::/3
                .mapTo(HashSet()) { a -> a.take(8).joinToString("") { "%02x".format(it) } }

        /** 之前有前缀、现在也有，但没有一个是之前的。 */
        internal fun prefixesReplaced(before: Set<String>, now: Set<String>): Boolean =
            before.isNotEmpty() && now.isNotEmpty() && now.none { it in before }
    }
}
