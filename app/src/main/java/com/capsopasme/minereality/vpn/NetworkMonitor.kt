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
import java.net.NetworkInterface

/**
 * 跟踪系统默认（底层）网络，通知 sing-box 切换出站接口。
 *
 * - 用 registerBestMatchingNetworkCallback：只拿到"那一个"默认网络，而不是所有满足条件的网络；
 *   请求默认带 NOT_VPN，不会把自己的 TUN 当成默认网络。
 * - HyperOS 双通道加速等会频繁触发 onCapabilitiesChanged：只有网络/网卡/地址真的变化才通知内核，
 *   避免无谓地重置连接（重置连接本身会唤醒基带）。
 */
class NetworkMonitor(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val thread = HandlerThread("network-monitor").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    var defaultNetwork: Network? = null
        private set

    // 与上游客户端一致：不加锁（内核在持有自身锁时回调这里，加锁有死锁风险），
    // 去重字段只是优化，偶发竞争最多多通知一次。
    @Volatile private var listener: InterfaceUpdateListener? = null
    @Volatile private var lastName: String? = null
    @Volatile private var lastIndex = -2
    @Volatile private var lastNetwork: Network? = null
    @Volatile private var lastAddresses: Set<String> = emptySet()
    private var registered = false

    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        .build()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            defaultNetwork = network
            notifyListener(force = false)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network == defaultNetwork) notifyListener(force = false)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            // 同一网络上地址变化（例如移动数据重新分配 IP）：旧连接已失效，需要内核重置。
            if (network == defaultNetwork) notifyListener(force = false)
        }

        override fun onLost(network: Network) {
            if (network == defaultNetwork) {
                defaultNetwork = null
                notifyListener(force = false)
            }
        }
    }

    /** 在服务控制线程调用；先同步取一次当前网络，保证内核启动时立即拿到默认接口。 */
    fun start() {
        if (registered) return
        defaultNetwork = connectivity.activeNetwork
        connectivity.registerBestMatchingNetworkCallback(request, callback, handler)
        registered = true
    }

    fun stop() {
        if (!registered) return
        runCatching { connectivity.unregisterNetworkCallback(callback) }
        registered = false
        listener = null
        lastName = null
        lastIndex = -2
        lastNetwork = null
        lastAddresses = emptySet()
    }

    fun quit() {
        stop()
        thread.quitSafely()
    }

    /** 内核启动监听时同步回调一次当前默认网络（与上游行为一致）。 */
    fun setListener(newListener: InterfaceUpdateListener?) {
        listener = newListener
        lastName = null
        lastIndex = -2
        lastNetwork = null
        lastAddresses = emptySet()
        if (newListener != null) notifyListener(force = true)
    }

    private fun notifyListener(force: Boolean) {
        val l = listener ?: return
        val network = defaultNetwork
        if (network == null) {
            if (force || lastIndex != -1) {
                lastName = ""
                lastIndex = -1
                lastNetwork = null
                lastAddresses = emptySet()
                l.updateDefaultInterface("", -1, false, false)
            }
            return
        }
        // 新网络刚出现时 LinkProperties / 网卡索引可能还没就绪，短暂重试。
        repeat(10) {
            val link = connectivity.getLinkProperties(network)
            val name = link?.interfaceName
            val index = name?.let { runCatching { NetworkInterface.getByName(it)?.index }.getOrNull() }
            if (link != null && name != null && index != null) {
                // 只比较 IPv4：移动网络的 IPv6 临时地址会定期轮换，但不影响已有连接，不应触发重置。
                val addresses = link.linkAddresses.map { it.address }
                    .let { all -> all.filterIsInstance<java.net.Inet4Address>().ifEmpty { all } }
                    .mapTo(HashSet()) { it.hostAddress.orEmpty() }
                // 只有"真的换了网络"才通知：网络对象、网卡或地址变化。
                // 换 Wi-Fi 热点时网卡名不变但网络对象变了，也必须通知。
                val changed = network != lastNetwork || name != lastName || index != lastIndex || addresses != lastAddresses
                if (force || changed) {
                    lastName = name
                    lastIndex = index
                    lastNetwork = network
                    lastAddresses = addresses
                    Log.i(TAG, "default interface: $name ($index)")
                    l.updateDefaultInterface(name, index, false, false)
                }
                return
            }
            Thread.sleep(100)
        }
        Log.w(TAG, "default network has no usable interface yet")
    }

    companion object {
        private const val TAG = "NetworkMonitor"
    }
}
