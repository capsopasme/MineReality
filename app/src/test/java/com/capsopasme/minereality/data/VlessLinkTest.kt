package com.capsopasme.minereality.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VlessLinkTest {
    private val pbk = "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0"
    private fun link(q: String = "", host: String = "203.0.113.7") =
        "vless://11111111-2222-3333-4444-555555555555@$host:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=$pbk&sni=www.example.com&sid=01ab$q#我的 节点|1"

    @Test
    fun parses() {
        val n = VlessLink.parse(link("&fp=randomized"))
        assertEquals("203.0.113.7", n.server)
        assertEquals("我的 节点|1", n.name)
        assertEquals("chrome", n.fingerprint)
        assertEquals("2001:db8::7", VlessLink.parse(link(host = "[2001:db8::7]")).server)
    }

    @Test
    fun standardBase64KeyIsNormalized() =
        assertEquals(pbk, VlessLink.normalizePublicKey(pbk.replace('-', '+').replace('_', '/') + "="))

    @Test
    fun rejectsUnsupported() {
        assertThrows(VlessLink.InvalidLinkException::class.java) { VlessLink.parse(link().replace("type=tcp", "type=ws")) }
        assertThrows(VlessLink.InvalidLinkException::class.java) { VlessLink.parse(link().replace("sid=01ab", "sid=01a")) }
    }
}
