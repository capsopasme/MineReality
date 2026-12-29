package com.capsopasme.minereality.data

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 用户可调的运行参数。 */
data class Settings(
    /** 白名单包名。为空且没有打开 [globalProxy] 时不允许连接（见 [hasTarget]）。 */
    val allowedApps: Set<String> = emptySet(),
    /**
     * 代理全部应用。必须由用户明确打开：以前用"白名单为空"表示全局，新装后直接连接、
     * 误点「清空」或配置损坏重置，都会让银行、支付、政务应用也从境外出口访问。
     */
    val globalProxy: Boolean = false,
    /** 服务端支持 IPv6 时才打开；关闭时 IPv6 进入 TUN 后立即拒绝，DNS 只返回 IPv4。 */
    val ipv6: Boolean = false,
    /** 屏蔽 UDP 443，迫使应用从 QUIC 回落到 TCP。 */
    val blockQuic: Boolean = true,
    /**
     * 白名单应用访问国内 IP 时：false = 拒绝（默认），true = 不经节点、用真实 IP 直连。
     * 两种都不会让流量经节点绕回国内。没有"照旧走节点"这一档：那正是要避免的。
     */
    val chinaDirect: Boolean = false,
    /** 局域网与私有地址在内核路由层排除。 */
    val bypassLan: Boolean = true,
    /** 详细日志（debug 级别），仅排查问题时打开。 */
    val debugLog: Boolean = false,
    /**
     * 到节点的 TCP 连接空闲多久后开始发保活探测（分钟）。上游默认 5。
     * 调大可减少空闲长连接对基带的唤醒；应用自己的心跳不受影响。0 表示关闭（disable_tcp_keep_alive）。
     * 探测只在连接空闲满这个时长后发一次，对端应答即重新计时；上游 75 秒间隔只用于无应答时的重试。
     */
    val keepAliveMinutes: Int = 5,
    /**
     * 断网保护（需要 root）：VPN 意外断开时白名单应用断网而不是直连；手动断开时解除。
     * 见 [com.capsopasme.minereality.vpn.KillSwitch]。
     */
    val killSwitch: Boolean = false,
) {
    /** 有没有要代理的对象。没有时不建立 VPN。 */
    val hasTarget: Boolean get() = globalProxy || allowedApps.isNotEmpty()

    fun toJson(): JSONObject = JSONObject()
        .put("allowedApps", JSONArray(allowedApps.sorted()))
        .put("globalProxy", globalProxy)
        .put("ipv6", ipv6)
        .put("blockQuic", blockQuic)
        .put("chinaDirect", chinaDirect)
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
                globalProxy = o.optBoolean("globalProxy", false),
                ipv6 = o.optBoolean("ipv6", false),
                blockQuic = o.optBoolean("blockQuic", true),
                chinaDirect = o.optBoolean("chinaDirect", false),
                bypassLan = o.optBoolean("bypassLan", true),
                debugLog = o.optBoolean("debugLog", false),
                keepAliveMinutes = o.optInt("keepAliveMinutes", 5).coerceIn(0, 60), // 0 = 关闭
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

    /** 读取结果：正常、文件损坏（附原始内容）、I/O 错误（可能是瞬时的）。 */
    private sealed interface Read {
        data class Ok(val profile: Profile) : Read
        class Corrupt(val raw: String) : Read
        object IoError : Read
    }

    /**
     * 只读调用方（磁贴、VPN 进程、页面初始化）：读不出来时按空配置处理，不写盘。
     * 损坏的文件原样留着，等下一次 [update] 另存备份后再替换。
     */
    fun load(context: Context): Profile = synchronized(lock) {
        (read(context) as? Read.Ok)?.profile ?: Profile()
    }

    private fun read(context: Context): Read {
        val text = try {
            file(context).readFully().decodeToString()
        } catch (ignored: java.io.FileNotFoundException) {
            return Read.Ok(Profile())
        } catch (e: java.io.IOException) {
            android.util.Log.w(TAG, "read failed", e)
            return Read.IoError
        }
        return try {
            val o = JSONObject(text)
            val arr = o.optJSONArray("nodes") ?: JSONArray()
            val nodes = (0 until arr.length()).mapNotNull { runCatching { Node.fromJson(arr.getJSONObject(it)) }.getOrNull() }
            Read.Ok(
                Profile(
                    nodes = nodes,
                    selectedId = o.optString("selected").ifEmpty { null },
                    settings = Settings.fromJson(o.optJSONObject("settings")),
                ),
            )
        } catch (e: Exception) {
            android.util.Log.w(TAG, "profile corrupt", e)
            Read.Corrupt(text)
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
     * 读-改-写在同一把锁内完成。
     * - 文件损坏：先把原内容另存为 `profile.json.<时间>.bad`，再在空配置上修改并写入。
     *   不能拒绝写入，否则损坏之后导入节点、改设置会永远静默失效。
     * - I/O 错误：重试一次，仍失败返回 null，什么都不写。调用方据此保持原样并提示，
     *   不能拿空配置当结果（例如删节点时会误判"节点删光了"而断开 VPN）。
     *
     * 删除了节点时，损坏备份也一并删除：里面可能还有这个节点的明文凭据。
     */
    fun update(context: Context, transform: (Profile) -> Profile): Profile? = synchronized(lock) {
        var r = read(context)
        if (r is Read.IoError) r = read(context)
        val current = when (r) {
            is Read.Ok -> r.profile
            is Read.Corrupt -> {
                if (!backup(context, r.raw)) return null
                Profile()
            }
            Read.IoError -> return null
        }
        val next = transform(current)
        try {
            save(context, next)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "save failed", e)
            return null
        }
        if (nodeRemoved(current, next)) deleteBackups(context.filesDir)
        next
    }

    /** 只保留最新一份损坏备份：里面是明文节点凭据，不能无限累积。 */
    private fun backup(context: Context, raw: String): Boolean = runCatching {
        val keep = File(context.filesDir, "$FILE.${System.currentTimeMillis()}.bad")
        keep.writeText(raw)
        deleteBackups(context.filesDir, keep)
    }.onFailure { android.util.Log.w(TAG, "backup failed", it) }.isSuccess

    internal fun nodeRemoved(before: Profile, after: Profile): Boolean {
        val kept = after.nodes.mapTo(HashSet()) { it.id }
        return before.nodes.any { it.id !in kept }
    }

    internal fun deleteBackups(dir: File, keep: File? = null) {
        dir.listFiles { f -> f.name.startsWith("$FILE.") && f.name.endsWith(".bad") && f != keep }?.forEach { it.delete() }
    }
}
