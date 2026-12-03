package com.capsopasme.minereality.data

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 用户可调的运行参数（M2/M4 再加界面）。 */
data class Settings(
    /** 白名单包名；为空时全局代理（仅 M1 过渡用，M2 起默认要求选择应用）。 */
    val allowedApps: Set<String> = emptySet(),
    /** 服务端支持 IPv6 时才打开；关闭时 IPv6 进入 TUN 后立即拒绝，DNS 只返回 IPv4。 */
    val ipv6: Boolean = false,
    /** 屏蔽 UDP 443，迫使应用从 QUIC 回落到 TCP。 */
    val blockQuic: Boolean = true,
    /** 局域网与私有地址在内核路由层排除。 */
    val bypassLan: Boolean = true,
    /** 详细日志（debug 级别），仅排查问题时打开。 */
    val debugLog: Boolean = false,
    /**
     * 到节点的 TCP 连接空闲多久后开始发保活探测（分钟）。上游默认 5。
     * 调大可减少空闲长连接对基带的唤醒；应用自己的心跳不受影响。
     */
    val keepAliveMinutes: Int = 5,
    /**
     * 断网保护（需要 root）：VPN 意外断开时白名单应用断网而不是直连；手动断开时解除。
     * 见 [com.capsopasme.minereality.vpn.KillSwitch]。
     */
    val killSwitch: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("allowedApps", JSONArray(allowedApps.sorted()))
        .put("ipv6", ipv6)
        .put("blockQuic", blockQuic)
        .put("bypassLan", bypassLan)
        .put("debugLog", debugLog)
        .put("keepAliveMinutes", keepAliveMinutes)
        .put("killSwitch", killSwitch)

    companion object {
        fun fromJson(o: JSONObject?): Settings {
            if (o == null) return Settings()
            val apps = o.optJSONArray("allowedApps")
            return Settings(
                allowedApps = buildSet { if (apps != null) for (i in 0 until apps.length()) add(apps.getString(i)) },
                ipv6 = o.optBoolean("ipv6", false),
                blockQuic = o.optBoolean("blockQuic", true),
                bypassLan = o.optBoolean("bypassLan", true),
                debugLog = o.optBoolean("debugLog", false),
                keepAliveMinutes = o.optInt("keepAliveMinutes", 5).coerceIn(1, 60),
                killSwitch = o.optBoolean("killSwitch", false),
            )
        }
    }
}

data class Profile(
    val nodes: List<Node> = emptyList(),
    val selectedId: String? = null,
    val settings: Settings = Settings(),
) {
    val selected: Node? get() = nodes.firstOrNull { it.id == selectedId } ?: nodes.firstOrNull()
}

/**
 * 全部配置存在一个 JSON 文件里。界面进程写、VPN 进程只在启动/重载时读，
 * 用 AtomicFile 保证跨进程读到的永远是完整文件。
 */
object Store {
    private const val TAG = "Store"
    private const val FILE = "profile.json"
    private val lock = Any()

    private fun file(context: Context) = AtomicFile(File(context.filesDir, FILE))

    fun load(context: Context): Profile {
        synchronized(lock) {
            return readOrNull(context) ?: Profile()
        }
    }

    /**
     * @return null 表示文件存在但读不出来（损坏或 I/O 错误）。没有文件时返回空配置。
     * 读不出来时把原文件另存一份，方便找回。
     */
    private fun readOrNull(context: Context): Profile? {
        val f = file(context)
        val text = try {
            f.readFully().decodeToString()
        } catch (ignored: java.io.FileNotFoundException) {
            return Profile()
        } catch (e: java.io.IOException) {
            android.util.Log.w(TAG, "read failed", e)
            return null
        }
        return try {
            val o = JSONObject(text)
            val arr = o.optJSONArray("nodes") ?: JSONArray()
            val nodes = (0 until arr.length()).mapNotNull { runCatching { Node.fromJson(arr.getJSONObject(it)) }.getOrNull() }
            Profile(
                nodes = nodes,
                selectedId = o.optString("selected").ifEmpty { null },
                settings = Settings.fromJson(o.optJSONObject("settings")),
            )
        } catch (e: Exception) {
            android.util.Log.w(TAG, "profile corrupt", e)
            runCatching {
                val bad = File(context.filesDir, "$FILE.bad")
                if (!bad.exists()) bad.writeText(text)
            }
            null
        }
    }

    fun save(context: Context, profile: Profile): Unit = synchronized(lock) {
        val o = JSONObject()
            .put("version", 1)
            .put("nodes", JSONArray().apply { profile.nodes.forEach { put(it.toJson()) } })
            .put("selected", profile.selectedId ?: "")
            .put("settings", profile.settings.toJson())
        val f = file(context)
        val out = f.startWrite()
        try {
            out.write(o.toString(2).encodeToByteArray())
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            throw e
        }
    }

    /**
     * 读-改-写在同一把锁内完成。读不出现有配置时不写入：
     * 以前会拿空配置改完再保存，一次读失败就会清空全部节点和设置。
     */
    fun update(context: Context, transform: (Profile) -> Profile): Profile = synchronized(lock) {
        val current = readOrNull(context) ?: return Profile()
        val next = transform(current)
        save(context, next)
        next
    }
}
