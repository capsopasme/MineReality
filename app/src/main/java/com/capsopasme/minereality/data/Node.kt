package com.capsopasme.minereality.data

import org.json.JSONObject
import java.util.UUID

/**
 * 一个 VLESS + Reality 节点。只描述 TCP + xtls-rprx-vision 这一种组合，
 * 其余字段（传输类型、加密方式）在导入时就已校验，不在这里保存。
 */
data class Node(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val server: String,
    val port: Int,
    val uuid: String,
    val sni: String,
    val publicKey: String,
    val shortId: String = "",
    val fingerprint: String = DEFAULT_FINGERPRINT,
) {
    val address: String
        get() = if (server.contains(':')) "[$server]:$port" else "$server:$port"

    /** 服务器写的是域名：连接前要经底层网络的 DNS（运营商）明文解析，会暴露这个域名。 */
    val usesDomain: Boolean
        get() = !isIpLiteral(server)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("server", server)
        .put("port", port)
        .put("uuid", uuid)
        .put("sni", sni)
        .put("pbk", publicKey)
        .put("sid", shortId)
        .put("fp", fingerprint)

    companion object {
        const val FLOW = "xtls-rprx-vision"
        const val DEFAULT_FINGERPRINT = "chrome"

        /**
         * 只用主流桌面浏览器的新版指纹。sing-box 支持的其余选项都更显眼，或者根本连不上：
         * `edge` 在内核里还是 2020 年的 Edge 85，握手里没有后量子密钥交换（X25519MLKEM768），
         * 新版 Xray 服务端会把它当成陌生访客转给伪装网站；
         * `randomized` 每次生成一个不属于任何真实浏览器的独特指纹，`random` 每次启动换一个，
         * `360` / `qq` / `android`（OkHttp）/ `ios` 在境外流量里罕见；`chrome_*` 变体内核里本来就等同 chrome。
         */
        val FINGERPRINTS = setOf("chrome", "firefox", "safari")

        /** 不在 [FINGERPRINTS] 里的一律回落到 chrome（包括旧版本导入时保存的值）。 */
        fun normalizeFingerprint(fp: String?): String =
            fp.orEmpty().trim().lowercase().takeIf { it in FINGERPRINTS } ?: DEFAULT_FINGERPRINT

        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$""")

        /** 是否为 IP 字面量（IPv6 含冒号）。 */
        fun isIpLiteral(host: String): Boolean = host.contains(':') || IPV4.matches(host)

        fun fromJson(o: JSONObject) = Node(
            id = o.getString("id"),
            name = o.getString("name"),
            server = o.getString("server"),
            port = o.getInt("port"),
            uuid = o.getString("uuid"),
            sni = o.getString("sni"),
            publicKey = o.getString("pbk"),
            shortId = o.optString("sid"),
            fingerprint = normalizeFingerprint(o.optString("fp", DEFAULT_FINGERPRINT)),
        )
    }
}
