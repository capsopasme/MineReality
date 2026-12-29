package com.capsopasme.minereal.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VlessLinkTest {
    private val pbk = "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0"
    private fun link(q: String = "", host: String = "203.0.113.7") =
        "vless://11111111-2222-3333-4444-555555555555@$host:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=$pbk&sni=www.example.com&sid=01ab$q#我的 节点|1"

    private fun error(link: String): String =
        assertThrows(VlessLink.InvalidLinkException::class.java) { VlessLink.parse(link) }.message.orEmpty()

    @Test
    fun parses() {
        val n = VlessLink.parse(link("&fp=randomized"))
        assertEquals("11111111-2222-3333-4444-555555555555", n.uuid)
        assertEquals("203.0.113.7", n.server)
        assertEquals(443, n.port)
        assertEquals("我的 节点|1", n.name)
        assertEquals("chrome", n.fingerprint)
        assertEquals("2001:db8::7", VlessLink.parse(link(host = "[2001:db8::7]")).server)
        // 端口后面带斜杠、开头有空白、协议名大写，都是见过的写法
        assertEquals(443, VlessLink.parse(link().replace(":443?", ":443/?")).port)
        assertEquals("203.0.113.7", VlessLink.parse("  " + link().replace("vless://", "VLESS://") + "\n").server)
    }

    @Test
    fun nameDefaultsToAddress() {
        fun name(host: String) = VlessLink.parse(link(host = host).substringBefore('#')).name
        assertEquals("203.0.113.7:443", name("203.0.113.7"))
        assertEquals("[2001:db8::7]:443", name("[2001:db8::7]"))
    }

    /** java.net.URI 遇到这些主机名会悄悄返回空，以前报成"缺少 UUID"。 */
    @Test
    fun unusualHostNames() {
        assertEquals("my_node.example.com", VlessLink.parse(link(host = "my_node.example.com")).server)
        assertEquals("xn--fsqu00a.xn--0zwm56d", VlessLink.parse(link(host = "例子.测试")).server)
        assertEquals("xn--fsqu00a.xn--0zwm56d", VlessLink.parse(link(host = "%E4%BE%8B%E5%AD%90.%E6%B5%8B%E8%AF%95")).server)
    }

    /** 用不到的参数里有没编码的字符，不该让整条链接作废。 */
    @Test
    fun ignoresOddCharactersInUnusedParameters() =
        assertEquals("www.example.com", VlessLink.parse(link("&spx=/a|1 [x]{y}^%zz")).sni)

    @Test
    fun errorsNameTheRealProblem() {
        assertEquals("缺少 UUID", error(link().replace("11111111-2222-3333-4444-555555555555@", "")))
        assertEquals("缺少服务器地址", error(link(host = "")))
        for (bad in listOf("a b.com", "exa\"mple.com", "1.2.3", "1.2.3.999", "[1.2.3.4]", "[2001:db8::zz]", "[::1", "a..b")) {
            assertEquals(bad, "服务器地址无效", error(link(host = bad)))
        }
        for (bad in listOf(":443?" to "?", ":443?" to ":?", ":443?" to ":0?", ":443?" to ":65536?", ":443?" to ":x?")) {
            assertEquals(bad.second, "端口无效", error(link().replace(bad.first, bad.second)))
        }
        assertEquals("不是 vless:// 链接", error("https://example.com/sub"))
    }

    @Test
    fun standardBase64KeyIsNormalized() =
        assertEquals(pbk, VlessLink.normalizePublicKey(pbk.replace('-', '+').replace('_', '/') + "="))

    @Test
    fun rejectsUnsupported() {
        assertThrows(VlessLink.InvalidLinkException::class.java) { VlessLink.parse(link().replace("type=tcp", "type=ws")) }
        assertThrows(VlessLink.InvalidLinkException::class.java) { VlessLink.parse(link().replace("sid=01ab", "sid=01a")) }
    }

    /** 能用但打了折扣的链接照常导入，同时说明原因；普通链接不打扰。 */
    @Test
    fun notices() {
        assertTrue(VlessLink.parseAll(link()).notices.isEmpty())
        val pqv = VlessLink.parseAll(link("&pqv=AbCd"))
        assertEquals(1, pqv.nodes.size)
        assertTrue(pqv.notices.single().contains("pqv"))
        for (noSid in listOf(link().replace("&sid=01ab", ""), link().replace("sid=01ab", "sid="))) {
            val r = VlessLink.parseAll(noSid)
            assertEquals("", r.nodes.single().shortId)
            assertTrue(r.notices.single().contains("short id"))
        }
    }

    @Test
    fun parseAllKeepsGoodLinesAndMergesRepeatedErrors() {
        val r = VlessLink.parseAll("aGVsbG8=\n\n${link()}\nhttps://example.com/sub\n")
        assertEquals(1, r.nodes.size)
        assertEquals(listOf("不是 vless:// 链接"), r.errors)
        assertEquals(listOf("没有找到链接"), VlessLink.parseAll(" \n").errors)
    }

    /** 部分失败时输入框里只留失败的行：再导入一次不能把已经成功的重复添加。 */
    @Test
    fun retryingFailedLinesDoesNotDuplicate() {
        val bad = link().replace("sid=01ab", "sid=01a")
        val first = VlessLink.parseAll("${link()}\n$bad\n  https://example.com/sub ")
        assertEquals(1, first.nodes.size)
        assertEquals(listOf(bad, "https://example.com/sub"), first.failed)
        assertTrue(VlessLink.parseAll(first.failed.joinToString("\n")).nodes.isEmpty())
        assertTrue(VlessLink.parseAll(link()).failed.isEmpty())
    }
}
