package com.capsopasme.minereal.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.system.OsConstants
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.Inet6Address
import java.net.InterfaceAddress
import java.net.NetworkInterface
import io.nekohasekai.libbox.NetworkInterface as BoxInterface

/**
 * libbox 平台接口。只实现 VLESS-Reality 客户端需要的部分：
 * TUN、socket protect、默认网络监听、网卡枚举、本地 DNS。
 * Shell / Bridge / Tailscale / 邻居发现 / Wi-Fi 状态一律不支持。
 */
class BoxPlatform(
    private val service: MineVpnService,
    private val monitor: NetworkMonitor,
    private val resolver: LocalResolver,
) : PlatformInterface {

    private val connectivity = service.getSystemService(ConnectivityManager::class.java)

    override fun localDNSTransport(): LocalDNSTransport = resolver

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    /** 内核的每个出站 socket 都要 protect，否则会被路由回自己的 TUN。 */
    override fun autoDetectInterfaceControl(fd: Int) {
        if (!service.protect(fd)) error("protect socket failed")
    }

    override fun openTun(options: TunOptions): Int = service.openTun(options)

    /**
     * 安卓平台下内核会对每个新连接查询所属应用（仅用于连接列表展示），每次都是一次到
     * system_server 的 Binder 调用。分应用已由系统内核完成、我们也不展示连接列表，
     * 所以直接返回"未知"，省掉每个连接的一次 IPC。
     */
    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner = ConnectionOwner().apply { userId = -1 }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        monitor.setListener(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        monitor.setListener(null)
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val javaInterfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        val result = mutableListOf<BoxInterface>()
        @Suppress("DEPRECATION")
        for (network in connectivity.allNetworks) {
            val link = connectivity.getLinkProperties(network) ?: continue
            val caps = connectivity.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val name = link.interfaceName ?: continue
            val nif = javaInterfaces.firstOrNull { it.name == name } ?: continue
            var flags = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (nif.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (nif.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (nif.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            result += BoxInterface().apply {
                this.name = name
                index = nif.index
                runCatching { mtu = nif.mtu }
                addresses = StringArray(nif.interfaceAddresses.map { it.toPrefix() })
                dnsServer = StringArray(link.dnsServers.mapNotNull { it.hostAddress })
                gateway = StringArray(
                    link.routes.filter { it.destination.prefixLength == 0 }
                        .mapNotNull { it.gateway }
                        .filterNot { it.isAnyLocalAddress }
                        .mapNotNull { it.hostAddress },
                )
                type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                this.flags = flags
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        }
        return InterfaceArray(result)
    }

    private fun InterfaceAddress.toPrefix(): String {
        val host = if (address is Inet6Address) {
            Inet6Address.getByAddress(address.address).hostAddress
        } else {
            address.hostAddress
        }
        return "$host/$networkPrefixLength"
    }

    override fun underNetworkExtension(): Boolean = false

    /** 1.14.9 新增：苹果 App Store 版的限制，安卓上固定为 false。 */
    override fun underAppStore(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    /** 不使用 Wi-Fi 规则，避免申请定位权限。 */
    override fun readWIFIState(): WIFIState? = null

    override fun clearDNSCache() {}

    override fun sendNotification(notification: Notification) = service.sendCoreNotification(notification)

    override fun cancelNotification(identifier: String?, typeID: Int) {}

    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}

    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}

    /** 内核每次建好 TUN 后报告它的网卡名（直接问的 fd，一定是当前这一个）。断网保护要用。 */
    override fun registerMyInterface(name: String?) {
        service.tunName = name
    }

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() {
        error("not supported")
    }

    override fun openShellSession(
        user: PlatformUser?,
        command: String?,
        environ: StringIterator?,
        term: String?,
        rows: Int,
        cols: Int,
    ): ShellSession = error("not supported")

    override fun lookupUser(username: String?): PlatformUser = error("not supported")

    override fun lookupSFTPServer(): String = error("not supported")

    override fun readSystemSSHHostKey(): String = error("not supported")

    override fun tailscaleHostname(): String = ""

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: BridgeOptions?): BridgeSession = error("not supported")
}
