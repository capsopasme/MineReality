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

        /** sing-box 1.14 支持的 uTLS 指纹。 */
        val FINGERPRINTS = setOf(
            "chrome", "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle",
            "chrome_pq", "chrome_pq_psk", "firefox", "edge", "safari", "360", "qq",
            "ios", "android", "random", "randomized",
        )

        fun fromJson(o: JSONObject) = Node(
            id = o.getString("id"),
            name = o.getString("name"),
            server = o.getString("server"),
            port = o.getInt("port"),
            uuid = o.getString("uuid"),
            sni = o.getString("sni"),
            publicKey = o.getString("pbk"),
            shortId = o.optString("sid"),
            fingerprint = o.optString("fp", DEFAULT_FINGERPRINT),
        )
    }
}
