package com.capsopasme.minereality.data

import java.net.URI
import java.net.URLDecoder

/**
 * 解析 `vless://` 分享链接。只接受 TCP + Reality + xtls-rprx-vision，
 * 其他组合给出具体原因而不是静默兼容。
 */
object VlessLink {

    class InvalidLinkException(message: String) : Exception(message)

    /** 文本里可能有多行链接，逐行解析；返回成功的节点和失败原因。 */
    fun parseAll(text: String): Pair<List<Node>, List<String>> {
        val nodes = mutableListOf<Node>()
        val errors = mutableListOf<String>()
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            try {
                nodes += parse(line)
            } catch (e: InvalidLinkException) {
                errors += e.message ?: "无法解析"
            }
        }
        if (nodes.isEmpty() && errors.isEmpty()) errors += "没有找到链接"
        return nodes to errors
    }

    fun parse(link: String): Node {
        if (!link.startsWith("vless://", ignoreCase = true)) fail("不是 vless:// 链接")
        val uri = try {
            URI(link.trim())
        } catch (e: Exception) {
            fail("链接格式错误：${e.message}")
        }

        val uuid = uri.rawUserInfo?.let(::decode)?.trim().orEmpty()
        if (uuid.isEmpty()) fail("缺少 UUID")

        val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.trim().orEmpty()
        if (host.isEmpty()) fail("缺少服务器地址")
        val port = uri.port
        if (port !in 1..65535) fail("端口无效")

        val q = query(uri.rawQuery)

        val security = q["security"].orEmpty().lowercase()
        if (security != "reality") fail("security=${security.ifEmpty { "空" }}，只支持 reality")

        val type = q["type"].orEmpty().lowercase()
        if (type.isNotEmpty() && type != "tcp" && type != "raw") {
            fail("传输类型 type=$type 不受支持，只支持 TCP")
        }
        val header = q["headerType"].orEmpty().lowercase()
        if (header.isNotEmpty() && header != "none") fail("headerType=$header 不受支持")

        val encryption = q["encryption"].orEmpty().lowercase()
        if (encryption.isNotEmpty() && encryption != "none") fail("encryption=$encryption 不受支持")

        val flow = q["flow"].orEmpty()
        if (flow != Node.FLOW) fail("flow=${flow.ifEmpty { "空" }}，只支持 ${Node.FLOW}")

        val pbk = q["pbk"].orEmpty().trim()
        if (pbk.isEmpty()) fail("缺少 Reality 公钥 pbk")

        val sni = q["sni"].orEmpty().trim().ifEmpty { q["serverName"].orEmpty().trim() }
        if (sni.isEmpty()) fail("缺少 SNI")

        val sid = q["sid"].orEmpty().trim()
        if (sid.length > 16 || !sid.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            fail("short id 格式错误")
        }

        val fp = q["fp"].orEmpty().lowercase().let { if (it in Node.FINGERPRINTS) it else Node.DEFAULT_FINGERPRINT }

        val name = uri.rawFragment?.let(::decode)?.trim().orEmpty()
            .ifEmpty { if (host.contains(':')) "[$host]:$port" else "$host:$port" }

        return Node(
            name = name,
            server = host,
            port = port,
            uuid = uuid,
            sni = sni,
            publicKey = pbk,
            shortId = sid,
            fingerprint = fp,
        )
    }

    private fun query(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return raw.split('&').mapNotNull { part ->
            if (part.isEmpty()) return@mapNotNull null
            val i = part.indexOf('=')
            if (i < 0) decode(part) to "" else decode(part.substring(0, i)) to decode(part.substring(i + 1))
        }.toMap()
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (ignored: Exception) {
        s
    }

    private fun fail(message: String): Nothing = throw InvalidLinkException(message)
}
