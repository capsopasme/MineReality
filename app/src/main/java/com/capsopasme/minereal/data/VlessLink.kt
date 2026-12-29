package com.capsopasme.minereal.data

import java.net.IDN
import java.net.URI
import java.net.URLDecoder

/**
 * 解析 `vless://` 分享链接。只接受 TCP + Reality + xtls-rprx-vision，
 * 其他组合给出具体原因而不是静默兼容。
 */
object VlessLink {

    class InvalidLinkException(message: String) : Exception(message)

    /**
     * 一次导入的结果。
     * @property failed 没成功的原始行，与 [errors]（合并过重复的原因）对应。
     * @property notices 不妨碍导入，但用户最好知道：可能连不上的原因，或少了一层校验。
     */
    class Result(val nodes: List<Node>, val errors: List<String>, val failed: List<String>, val notices: List<String>)

    /** 文本里可能有多行链接，逐行解析。 */
    fun parseAll(text: String): Result {
        val nodes = mutableListOf<Node>()
        val errors = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val notices = mutableListOf<String>()
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            try {
                nodes += parse(line, notices)
            } catch (e: InvalidLinkException) {
                errors += e.message ?: "无法解析"
                failed += line
            }
        }
        if (nodes.isEmpty() && errors.isEmpty()) errors += "没有找到链接"
        // 误粘了别的长文本时，每一行都是同一个错误，说一次就够
        return Result(nodes, errors.distinct(), failed, notices)
    }

    /**
     * 自己拆分而不用 java.net.URI：它遇到带下划线的主机名、中文域名会悄悄放弃解析（主机、端口、
     * 用户信息全是空的，报成"缺少 UUID"），用不到的参数里有个没编码的字符也会整条拒绝。
     */
    fun parse(link: String, notices: MutableList<String> = mutableListOf()): Node {
        val trimmed = link.trim()
        if (!trimmed.startsWith(SCHEME, ignoreCase = true)) fail("不是 vless:// 链接")
        val hash = trimmed.indexOf('#')
        val fragment = if (hash < 0) null else trimmed.substring(hash + 1)
        val body = trimmed.substring(SCHEME.length, if (hash < 0) trimmed.length else hash)
        val authority = body.substringBefore('?').substringBefore('/')

        val at = authority.lastIndexOf('@')
        val uuid = if (at < 0) "" else decode(authority.substring(0, at)).trim()
        if (uuid.isEmpty()) fail("缺少 UUID")

        // IPv6 写在方括号里，其中的冒号不是端口分隔符
        val address = authority.substring(at + 1)
        val colon = address.indexOf(':', address.indexOf(']') + 1)
        val host = host(if (colon < 0) address else address.substring(0, colon))
        val port = if (colon < 0) null else address.substring(colon + 1).toIntOrNull()
        if (port == null || port !in 1..65535) fail("端口无效")

        val q = query(body.substringAfter('?', ""))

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

        // X25519 公钥 32 字节。sing-box 只认无填充的 base64url（43 个字符），
        // 有些面板导出标准 Base64（+ / 和 = 填充）：先统一成 sing-box 认的写法再校验
        val pbk = normalizePublicKey(q["pbk"].orEmpty())
        if (pbk.isEmpty()) fail("缺少 Reality 公钥 pbk")
        if (!PBK.matches(pbk)) fail("Reality 公钥 pbk 格式错误")

        val sni = q["sni"].orEmpty().trim().ifEmpty { q["serverName"].orEmpty().trim() }
        if (sni.isEmpty()) fail("缺少 SNI")

        val sid = q["sid"].orEmpty().trim()
        // 十六进制、按字节对齐（偶数位）、最多 8 字节
        if (sid.length > 16 || sid.length % 2 != 0 || !sid.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            fail("short id 格式错误")
        }

        val fp = Node.normalizeFingerprint(q["fp"])

        val name = fragment?.let(::decode)?.trim().orEmpty()
            .ifEmpty { if (host.contains(':')) "[$host]:$port" else "$host:$port" }

        if (sid.isEmpty()) notices += "「$name」没有 short id：只有服务端允许空的 short id 才能连上"
        // 服务端配置了 ML-DSA-65 时仍会做普通的 Reality 校验，所以能用，只是少了抗量子的那一层
        if (q["pqv"].orEmpty().isNotBlank()) notices += "「$name」带有后量子校验（pqv），内核还不支持，只做普通的 Reality 校验"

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

    /** 校验主机部分。中文域名转成 DNS 能查的写法（xn--…）；下划线虽不规范，但确实有人在用，也能解析。 */
    private fun host(raw: String): String {
        val s = decode(raw).trim()
        if (s.isEmpty()) fail("缺少服务器地址")
        if (s.startsWith('[') && s.endsWith(']')) {
            // 只借 URI 校验 IPv6 的写法；它不做域名解析
            if (runCatching { URI("vless://$s").host }.getOrNull() == null) fail("服务器地址无效")
            return s.substring(1, s.length - 1)
        }
        val ascii = runCatching { IDN.toASCII(s) }.getOrNull().orEmpty()
        val dotted = ascii.all { it.isDigit() || it == '.' } // 只有数字和点，就必须是完整的 IPv4
        if (!HOST.matches(ascii) || (dotted && !Node.isIpLiteral(ascii))) fail("服务器地址无效")
        return ascii
    }

    private fun query(raw: String): Map<String, String> {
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

    private const val SCHEME = "vless://"
    private val HOST = Regex("""^[A-Za-z0-9._-]+$""")
    private val PBK = Regex("""^[A-Za-z0-9_-]{43}$""")

    /** 标准 Base64 → 无填充 base64url。已经是 base64url 的原样返回。 */
    fun normalizePublicKey(raw: String): String =
        raw.trim().trimEnd('=').replace('+', '-').replace('/', '_')
}
