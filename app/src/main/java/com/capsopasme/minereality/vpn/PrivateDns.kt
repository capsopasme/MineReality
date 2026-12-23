package com.capsopasme.minereality.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings

/**
 * 系统「私人 DNS」的状态。它的加密查询（DoT）由系统以 AID_DNS 身份代发，所有应用共用：
 * - 严格模式：白名单应用的查询经隧道直接发给用户填的服务器，不经过本应用的远端 DNS；
 * - 严格与自动两种模式下，VPN 意外断开后断网保护都拦不住这部分查询。
 */
object PrivateDns {
    sealed interface Mode {
        object Off : Mode
        object Auto : Mode
        data class Strict(val server: String) : Mode
    }

    fun mode(context: Context): Mode {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        networks.firstNotNullOfOrNull { cm.getLinkProperties(it)?.privateDnsServerName }?.let { return Mode.Strict(it) }

        val setting = runCatching { Settings.Global.getString(context.contentResolver, KEY) }
        if (setting.isSuccess) {
            when (setting.getOrNull()) {
                "off" -> return Mode.Off
                // 未设置（null）即系统默认的「自动」
                null, "opportunistic" -> return Mode.Auto
            }
        }
        // 设置项读不到时（系统限制），退回看底层网络上私人 DNS 是否正在生效
        val active = networks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false &&
                cm.getLinkProperties(n)?.isPrivateDnsActive == true
        }
        return if (active) Mode.Auto else Mode.Off
    }

    /** 用 root 改成「关闭」，与在系统设置里改是同一个开关。会阻塞（启动 su），不要在主线程调用。 */
    fun turnOff(): KillSwitch.Result {
        val (code, out) = KillSwitch.su("settings put global $KEY off")
        return if (code == 0) KillSwitch.Result(true) else KillSwitch.Result(false, KillSwitch.rootError(code, out))
    }

    private const val KEY = "private_dns_mode"
}
