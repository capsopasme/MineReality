package com.capsopasme.minereality.core

import com.capsopasme.minereality.data.Node
import com.capsopasme.minereality.data.Settings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class ConfigBuilderTest {
    private val ipNode = Node(
        id = "a", name = "ip", server = "203.0.113.7", port = 443,
        uuid = "11111111-2222-3333-4444-555555555555", sni = "www.example.com",
        publicKey = "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0", shortId = "0123abcd",
    )
    private val domainNode = ipNode.copy(id = "b", name = "domain", server = "node.example.com", shortId = "")
    private val v6Node = ipNode.copy(id = "c", name = "v6", server = "2001:db8::7", fingerprint = "firefox")

    private val chinaIp = File("src/main/assets/geoip-cn.srs").absolutePath

    /** 所有会影响配置的开关组合，各写一份交给真正的内核校验（scripts/check-config.sh）。 */
    @Test
    fun writeSamples() {
        val dir = File(System.getProperty("configSamplesDir")!!).apply { deleteRecursively(); mkdirs() }
        val bools = listOf(false, true)
        var n = 0
        for (node in listOf(ipNode, domainNode, v6Node)) for (ipv6 in bools) for (quic in bools) for (lan in bools) for (direct in bools) for (keepAlive in listOf(0, 5)) {
            val s = Settings(ipv6 = ipv6, blockQuic = quic, bypassLan = lan, chinaDirect = direct, keepAliveMinutes = keepAlive, debugLog = keepAlive == 0)
            File(dir, "${node.name}-v6_$ipv6-quic_$quic-lan_$lan-direct_$direct-ka_$keepAlive.json")
                .writeText(ConfigBuilder.build(node, s, File(dir, "box.log").path, chinaIp))
            n++
        }
        assertEquals(n, dir.listFiles()!!.size)
    }

    private fun build(node: Node = ipNode, s: Settings = Settings()) = JSONObject(ConfigBuilder.build(node, s, "/tmp/box.log", chinaIp))

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
    private fun JSONArray.strings() = (0 until length()).map { getString(it) }

    @Test
    fun everythingGoesThroughProxy() {
        val c = build()
        assertEquals(listOf("proxy"), c.getJSONArray("outbounds").objects().map { it.getString("tag") })
        assertEquals("proxy", c.getJSONObject("route").getString("final"))
        assertEquals("remote", c.getJSONObject("dns").getString("final"))
        assertEquals("proxy", c.getJSONObject("dns").getJSONArray("servers").objects().first { it.getString("tag") == "remote" }.getString("detour"))
    }

    /** 默认拦截时，配置里不能有任何绕开节点的出口（上面的用例已断言只有 proxy）。 */
    @Test
    fun chinaIpIsRejectedByDefault() {
        val rules = build().getJSONObject("route").getJSONArray("rules").objects()
        assertEquals("reject", rules.last().getString("action"))
        assertEquals("china-ip", rules.last().getString("rule_set"))
        // 写死国内 DNS 的应用仍要能解析：劫持必须在前
        assertTrue(rules.indexOfFirst { it.optString("action") == "hijack-dns" } < rules.size - 1)
        assertEquals(chinaIp, build().getJSONObject("route").getJSONArray("rule_set").getJSONObject(0).getString("path"))
    }

    /** 直连只对国内 IP 生效，默认出口仍是节点。 */
    @Test
    fun chinaDirectOnlyAddsOneExit() {
        val c = build(s = Settings(chinaDirect = true))
        assertEquals(listOf("proxy", "direct"), c.getJSONArray("outbounds").objects().map { it.getString("tag") })
        val rules = c.getJSONObject("route").getJSONArray("rules").objects()
        assertEquals(1, rules.count { it.optString("outbound") == "direct" })
        assertEquals("china-ip", rules.first { it.optString("outbound") == "direct" }.getString("rule_set"))
        assertEquals("proxy", c.getJSONObject("route").getString("final"))
    }

    /** 应用的 DNS 只给 IPv4；节点自己的域名必须能拿到 AAAA，否则只有 IPv6 的节点永远连不上。 */
    @Test
    fun nodeDomainDoesNotInheritIpv4Only() {
        val c = build(domainNode)
        assertEquals("ipv4_only", c.getJSONObject("dns").getString("strategy"))
        val r = c.getJSONArray("outbounds").getJSONObject(0).getJSONObject("domain_resolver")
        assertEquals("local", r.getString("server"))
        assertEquals("prefer_ipv4", r.getString("strategy"))
        assertTrue(r.getBoolean("disable_optimistic_cache"))
        assertEquals("remote", c.getJSONObject("route").getString("default_domain_resolver"))
    }

    /** 非公网地址无论怎么设置都不能到达节点：那会变成访问节点机器自己的内网（元数据、Docker、同机房主机）。 */
    @Test
    fun nonPublicAddressesNeverReachTheNode() {
        val inside = listOf(
            "169.254.169.254", "100.100.100.200", "fd00:ec2::254", // 云元数据
            "10.0.0.1", "172.17.0.1", "192.168.1.1", "fc00::1", "fd12::1",
            "100.64.0.1", "100.100.2.136", "100.127.255.255",
            "224.0.0.251", "240.0.0.1", "255.255.255.255", "fe80::1", "ff02::fb",
        )
        val outside = listOf("8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.0.1", "172.32.0.1", "192.167.0.1", "223.255.255.255", "2606:4700::1111")
        for (lan in listOf(true, false)) for (direct in listOf(true, false)) for (v6 in listOf(true, false)) {
            val rules = build(s = Settings(bypassLan = lan, chinaDirect = direct, ipv6 = v6)).getJSONObject("route").getJSONArray("rules").objects()
            val i = rules.indexOfFirst { it.has("ip_cidr") }
            assertEquals("reject", rules[i].getString("action"))
            // 只能排在 DNS 劫持之后：在它前面放行任何东西都会漏
            assertEquals(1, i)
            val cidrs = rules[i].getJSONArray("ip_cidr").strings()
            for (ip in inside) assertTrue(ip, cidrs.any { contains(it, ip) })
            for (ip in outside) assertFalse(ip, cidrs.any { contains(it, ip) })
        }
    }

    private fun contains(cidr: String, ip: String): Boolean {
        val net = InetAddress.getByName(cidr.substringBefore('/')).address
        val addr = InetAddress.getByName(ip).address
        val bits = cidr.substringAfter('/').toInt()
        return net.size == addr.size && (0 until bits).all { b -> (net[b / 8].toInt() xor addr[b / 8].toInt()) shr (7 - b % 8) and 1 == 0 }
    }

    /** edge 在内核里是 2020 年的旧指纹，新版 Xray 服务端不认：已保存的节点也要在生成配置时换掉。 */
    @Test
    fun edgeFingerprintFallsBackToChrome() {
        fun fp(name: String) = build(ipNode.copy(fingerprint = name)).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("tls").getJSONObject("utls").getString("fingerprint")
        assertEquals("chrome", fp("edge"))
        assertEquals("safari", fp("safari"))
        assertEquals("firefox", fp("firefox"))
    }

    /** DNS 劫持必须排在拒绝规则前面：TUN 的 DNS 地址就在被拒绝的网段里。 */
    @Test
    fun dnsHijackComesFirst() {
        val rules = build().getJSONObject("route").getJSONArray("rules").objects()
        assertEquals("hijack-dns", rules.first().getString("action"))
    }

    @Test
    fun lanDomainsOnlyWhenLanIsDirect() {
        fun hasLanRule(lan: Boolean) = build(s = Settings(bypassLan = lan)).getJSONObject("dns").getJSONArray("rules").objects().any { it.has("domain_suffix") }
        assertTrue(hasLanRule(true))
        assertFalse(hasLanRule(false))
    }

    /** 与 VpnService 的约定：TUN 地址不能落在被排除的网段里，否则它自己的 DNS 也被排除。回环会让系统抛异常。 */
    @Test
    fun excludedRoutes() {
        val ex = build().getJSONArray("inbounds").getJSONObject(0).getJSONArray("route_exclude_address").strings()
        assertFalse(ex.any { it.startsWith("127.") || it.startsWith("198.18.") || it.startsWith("2001:2:") })
        assertFalse(build(s = Settings(bypassLan = false)).getJSONArray("inbounds").getJSONObject(0).has("route_exclude_address"))
    }

    @Test
    fun settingsRoundTrip() {
        assertFalse(Settings().hasTarget)
        assertFalse(Settings.fromJson(JSONObject("{}")).hasTarget) // 旧版本留下的空白名单不再等于全局
        assertTrue(Settings(allowedApps = setOf("a")).hasTarget)
        val s = Settings(allowedApps = setOf("a", "b"), globalProxy = true, chinaDirect = true, killSwitch = true, keepAliveMinutes = 0)
        assertEquals(s, Settings.fromJson(s.toJson()))
    }
}
