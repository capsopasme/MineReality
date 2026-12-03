package com.capsopasme.minereality.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process

object VpnNetworks {
    /**
     * establish() 返回时 VPN 网络还没登记完：ConnectivityService 要等 NetworkStack 进程异步建好
     * NetworkMonitor 后才把它加入网络列表。[MineVpnService] 在报告"已连接"前会等它出现
     * （[awaitOwnVpn]）；各处判断"已连接却没有 VPN 网络"时，状态变化后的这段时间内也不下结论。
     */
    const val GRACE_MS = 1500L

    /**
     * 等系统登记好本应用的 VPN 网络，最多 [timeoutMs]。通常几十毫秒内就出现。
     * 只在控制线程的连接/重载末尾调用。超时不算失败：照常报告，交给各处的宽限后检查。
     */
    fun awaitOwnVpn(context: Context, timeoutMs: Long = GRACE_MS): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (ownVpnUp(context)) return true
            if (android.os.SystemClock.elapsedRealtime() >= deadline) return false
            Thread.sleep(20)
        }
    }

    /**
     * 系统里是否存在本应用建立的 VPN 网络（本应用总在 VPN 内，能看到它和它的所有者）。
     * 查询失败时返回 true：不凭一次失败的查询推翻服务报告的状态。
     */
    fun ownVpnUp(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val uid = Process.myUid()
        @Suppress("DEPRECATION")
        cm.allNetworks.any { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && caps.ownerUid == uid
        }
    }.getOrDefault(true)
}
