package com.capsopasme.minereal.core

import com.capsopasme.minereal.data.Node

/**
 * 给要离开本应用的文本（复制的日志、logcat、遥控返回的错误）去掉能定位节点的信息。节点名见 [publicName]。
 *
 * 只按现存节点的字段替换是不够的：节点写的是域名时，内核日志里出现的是解析出来的真实 IP。
 * 所以公网 IP 一律换成编号，同一个地址编号相同，排查问题时仍能看出"是不是同一个目标"。
 * 私有地址、TUN 自身和 1.1.1.1 不含隐私，保留原样。
 */
object LogRedactor {
    private val UUID = Regex("""\b[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\b""")
    private val IPV4 = Regex("""(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.]*\d)""")
    /** 先宽松地找出候选，再由 [isIpv6] 排除 12:34:56 这样的时间。末尾带 IPv4 的写法（::ffff:192.168.1.1）不能只截前半段。 */
    private val IPV6 = Regex("""(?<![0-9A-Za-z:])[0-9a-fA-F:]{2,39}(?![0-9A-Za-z:]|\.\d)""")

    /** 没有备注的节点名："地址:端口"。 */
    private val ADDRESS_NAME = Regex("""(?:\[[0-9A-Fa-f:.]+]|[A-Za-z0-9._-]+):\d{1,5}""")

    /**
     * 遥控返回的节点名。名字里带节点地址时整个不给，而不是换成 `<server>`：
     * 调用方会原样显示，变成「已打开 VPN（<server>:443）」；返回空就只显示「已打开 VPN」。
     */
    fun publicName(name: String, nodes: List<Node>): String =
        if (ADDRESS_NAME.matches(name) || redact(name, nodes) != name) "" else name

    fun redact(text: String, nodes: List<Node>): String {
        val secrets = nodes.flatMap { n ->
            listOf(
                n.uuid to "<uuid>", n.publicKey to "<pbk>", n.server to "<server>", n.sni to "<sni>",
                // 太短的（如 01、ab）会误伤时间、端口等正常内容，本身也认不出是哪个节点
                n.shortId.takeIf { it.length >= 8 }.orEmpty() to "<sid>",
            )
        }.filter { it.first.isNotBlank() }.distinct().sortedByDescending { it.first.length }
        var out = text
        for ((value, mask) in secrets) out = out.replace(value, mask, ignoreCase = true)

        val numbers = LinkedHashMap<String, Int>()
        fun number(ip: String) = "<ip${numbers.getOrPut(ip.lowercase()) { numbers.size + 1 }}>"
        out = UUID.replace(out, "<uuid>")
        out = IPV4.replace(out) { m -> if (isPublicV4(m.value)) number(m.value) else m.value }
        out = IPV6.replace(out) { m -> if (isIpv6(m.value) && isPublicV6(m.value)) number(m.value) else m.value }
        return out
    }

    private fun isPublicV4(s: String): Boolean {
        val p = s.split('.').map { it.toInt() }
        if (p.any { it > 255 }) return false
        return when {
            s == "1.1.1.1" -> false // 固定的远端 DNS
            p[0] == 0 || p[0] == 10 || p[0] == 127 || p[0] >= 224 -> false
            p[0] == 169 && p[1] == 254 -> false
            p[0] == 172 && p[1] in 16..31 -> false
            p[0] == 192 && p[1] == 168 -> false
            p[0] == 198 && p[1] in 18..19 -> false // TUN
            else -> true
        }
    }

    private fun isIpv6(s: String): Boolean {
        val groups = s.split(':')
        if (groups.any { it.length > 4 }) return false
        val compressed = s.windowed(2).count { it == "::" }
        return if (compressed == 0) groups.size == 8 && groups.all { it.isNotEmpty() } else compressed == 1 && groups.size <= 9
    }

    private fun isPublicV6(s: String): Boolean {
        val head = s.substringBefore(':').padStart(4, '0').lowercase()
        return when {
            s == "::" || s == "::1" -> false // 未指定、回环
            s.equals("::ffff:", ignoreCase = true) -> false // IPv4 映射地址的前缀，后面的 IPv4 已经换成编号
            head.startsWith("fc") || head.startsWith("fd") || head.startsWith("ff") -> false
            head.startsWith("fe") && head[2] in '8'..'b' -> false
            s.startsWith("2001:2::", ignoreCase = true) -> false // TUN
            else -> true
        }
    }
}
