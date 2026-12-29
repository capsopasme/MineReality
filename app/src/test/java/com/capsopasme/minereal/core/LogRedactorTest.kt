package com.capsopasme.minereal.core

import com.capsopasme.minereal.data.Node
import org.junit.Assert.assertEquals
import org.junit.Test

class LogRedactorTest {
    private val node = Node(
        id = "a", name = "n", server = "node.example.com", port = 443,
        uuid = "11111111-2222-3333-4444-555555555555", sni = "www.example.com", publicKey = "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0",
    )

    private fun check(input: String, expected: String) = assertEquals(expected, LogRedactor.redact(input, listOf(node)))

    /** 节点写的是域名时，日志里是解析后的真实 IP：以前会原样进剪贴板。 */
    @Test
    fun resolvedNodeAddress() = check(
        "ERROR [123 5.0s] connection: open connection to 198.51.100.9:443 using outbound/vless[proxy]: dial tcp 203.0.113.7:443: i/o timeout",
        "ERROR [123 5.0s] connection: open connection to <ip1>:443 using outbound/vless[proxy]: dial tcp <ip2>:443: i/o timeout",
    )

    @Test
    fun sameAddressSameNumber() = check("a 8.8.8.8 b 9.9.9.9 c 8.8.8.8", "a <ip1> b <ip2> c <ip1>")

    @Test
    fun ipv6() {
        check("dial tcp [2408:8000:1::7]:443: refused", "dial tcp [<ip1>]:443: refused")
        check("to 2606:4700:4700:0:0:0:0:1111 end", "to <ip1> end")
    }

    /** 只有 :: 和 ::1 不含信息，其余 :: 开头的地址同样要换掉。 */
    @Test
    fun ipv6StartingWithDoubleColon() {
        check("dial [::cb00:7107]:443, [::ffff:cb00:7107]:443", "dial [<ip1>]:443, [<ip2>]:443")
        check("from ::ffff:203.0.113.7 to ::ffff:192.168.1.1", "from ::ffff:<ip1> to ::ffff:192.168.1.1")
    }

    @Test
    fun shortId() {
        val full = node.copy(shortId = "0123456789abcdef")
        assertEquals("sid <sid>", LogRedactor.redact("sid 0123456789ABCDEF", listOf(full)))
        // 太短的不替换，否则时间、端口会被改得面目全非
        assertEquals("12:01:01 port 40123", LogRedactor.redact("12:01:01 port 40123", listOf(node.copy(shortId = "01"))))
    }

    /** 遥控返回的节点名：带地址的整个不给（包括已经删掉的节点），用户自己起的名字保持原样。 */
    @Test
    fun publicName() {
        fun name(s: String, nodes: List<Node> = listOf(node)) = LogRedactor.publicName(s, nodes)
        for (s in listOf("香港 01", "HK-01 (vision)", "日本", "")) assertEquals(s, name(s))
        for (s in listOf("node.example.com:443", "203.0.113.7:443", "[2001:db8::7]:443", "my_node.example.com:8443")) {
            assertEquals("", name(s))
            assertEquals("", name(s, emptyList()))
        }
        assertEquals("", name("203.0.113.7 香港"))
        assertEquals("", name("node.example.com 香港"))
    }

    @Test
    fun keepsWhatIsNotSensitive() {
        for (s in listOf(
            "+0800 2026-12-23 12:34:56 WARN sing-box 1.14.10",
            "listen 198.18.0.1:41234, dns 198.18.0.2, remote 1.1.1.1:53",
            "192.168.31.1 10.0.0.1 172.16.3.4 127.0.0.1 0.0.0.0 255.255.255.255 169.254.1.1",
            "[::]:0 ::1 fe80::1 fd00::1 ff02::fb 2001:2::1",
            "index 21, mac aa:bb:cc:dd:ee:ff, 999.1.2.3, 1.2.3.4.5",
        )) check(s, s)
    }

    @Test
    fun nodeFields() = check(
        "lookup Node.Example.com: uuid 11111111-2222-3333-4444-555555555555 other 99999999-2222-3333-4444-555555555555 sni www.example.com",
        "lookup <server>: uuid <uuid> other <uuid> sni <sni>",
    )

    @Test
    fun endOfSentence() = check("failed: 203.0.113.7.", "failed: <ip1>.")
}
