package com.capsopasme.minereality.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process

object VpnNetworks {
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
