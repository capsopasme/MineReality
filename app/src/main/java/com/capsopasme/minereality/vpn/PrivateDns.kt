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
        val networks by lazy { cm.allNetworks }
        return decide(
            setting = runCatching { Settings.Global.getString(context.contentResolver, KEY) },
            specifier = { runCatching { Settings.Global.getString(context.contentResolver, KEY_SPECIFIER) }.getOrNull() },
            linkServer = { networks.firstNotNullOfOrNull { cm.getLinkProperties(it)?.privateDnsServerName } },
            linkActive = {
                networks.any { n ->
                    cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false &&
                        cm.getLinkProperties(n)?.isPrivateDnsActive == true
                }
            },
        )
    }

    /**
     * 以系统设置为准：没有网络时网络属性里什么都没有，刚改完设置时网络属性还是旧的。
     * 设置项读不到（系统限制）或值不认识时，才退回看网络上正在生效的状态。
     */
    internal fun decide(
        setting: Result<String?>,
        specifier: () -> String?,
        linkServer: () -> String?,
        linkActive: () -> Boolean,
    ): Mode {
        if (setting.isSuccess) {
            when (setting.getOrNull()) {
                "off" -> return Mode.Off
                "hostname" -> return Mode.Strict(specifier()?.ifBlank { null } ?: linkServer() ?: "未知服务器")
                // 未设置（null）即系统默认的「自动」
                null, "opportunistic" -> return Mode.Auto
            }
        }
        linkServer()?.let { return Mode.Strict(it) }
        return if (linkActive()) Mode.Auto else Mode.Off
    }

    /** 用 root 改成「关闭」，与在系统设置里改是同一个开关。会阻塞（启动 su），不要在主线程调用。 */
    fun turnOff(): KillSwitch.Result {
        val (code, out) = KillSwitch.su("settings put global $KEY off")
        return if (code == 0) KillSwitch.Result(true) else KillSwitch.Result(false, KillSwitch.rootError(code, out))
    }

    private const val KEY = "private_dns_mode"
    private const val KEY_SPECIFIER = "private_dns_specifier"
}
