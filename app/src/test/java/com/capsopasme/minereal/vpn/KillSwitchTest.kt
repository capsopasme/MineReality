package com.capsopasme.minereal.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KillSwitchTest {
    @get:Rule val tmp = TemporaryFolder()

    private val table = KillSwitch.table(setOf(10123, 20123), 10200, listOf("192.168.0.0/16"), "198.18.0.0/30", "tun1")
    private val lines = table.lines()

    /** 跳转必须和规则在同一次提交里，COMMIT 只能出现一次且在最后。 */
    @Test
    fun jumpIsPartOfTheTransaction() {
        assertFalse(table.contains("COMMIT"))
        val script = KillSwitch.restore("iptables", table)
        assertEquals(1, Regex("COMMIT").findAll(script).count())
        assertTrue(script.indexOf("-I OUTPUT 1 -j mr_ks") in script.indexOf("*filter")..script.indexOf("COMMIT"))
        assertFalse(script.contains("iptables -w -D"))
    }

    /** DNS 拦截要排在局域网放行之前，否则断网后域名会经路由器明文泄漏。 */
    @Test
    fun dnsIsBlockedBeforeLanIsAllowed() {
        val dns = lines.indexOf("-A mr_ks_b -p udp --dport 53 -j REJECT")
        val lan = lines.indexOf("-A mr_ks_b -d 192.168.0.0/16 -j RETURN")
        assertTrue(dns in 0 until lan)
        assertEquals("-A mr_ks_b -j REJECT", lines.last { it.startsWith("-A mr_ks_b") })
    }

    /** 本应用（到节点的连接）永不拦截，且排在所有拦截规则之前。 */
    @Test
    fun ownUidIsExempt() {
        val own = lines.indexOf("-A mr_ks -m owner --uid-owner 10200 -j RETURN")
        assertTrue(own in 0 until lines.indexOf("-A mr_ks -m owner --uid-owner 10123 -j mr_ks_b"))
    }

    /**
     * 双开空间等其他用户自己的 VPN 也叫 tunN，不能被白名单隔离一起拦掉；
     * 但它们绑定本应用的 tun 时仍要拦，哪怕自己指定了别的源地址：网卡名和源地址两个条件缺一不可。
     */
    @Test
    fun otherUsersVpnIsNotIsolated() {
        val other = lines.filter { it.contains("--uid-owner 100000-") }
        assertEquals(listOf("-A mr_ks_t ! -s 198.18.0.0/30 ! -o tun1 -m owner --uid-owner 100000-2147483647 -j RETURN"), other)
        assertTrue(lines.indexOf(other.single()) < lines.indexOf("-A mr_ks_t -j REJECT"))
        assertEquals("-A mr_ks_t -j REJECT", lines.last { it.startsWith("-A mr_ks_t") })
    }

    /** 不知道网卡名时宁可误拦其他用户的 VPN，也不能放宽到只看源地址。 */
    @Test
    fun unknownTunNameFailsClosed() {
        val strict = KillSwitch.table(setOf(10123), 10200, emptyList(), "198.18.0.0/30", null)
        assertFalse(strict.contains("100000-"))
        assertTrue(strict.contains("-A mr_ks_t -j REJECT"))
    }

    @Test
    fun globalModeCoversAllAppsWithoutIsolation() {
        val global = KillSwitch.table(null, 10200, emptyList(), "198.18.0.0/30", "tun1")
        assertTrue(global.contains("-A mr_ks -m owner --uid-owner 10000-29999 -j mr_ks_b"))
        assertFalse(global.contains("-j mr_ks_t"))
    }

    /** 只有本次开机写的标记有效；读到什么都不能删，另一个进程可能正写到一半。 */
    @Test
    fun readingMarkersNeverDeletesThem() {
        val f = tmp.newFile("killswitch")
        for ((content, valid) in listOf("7" to true, "7\n" to true, "6" to false, "-1" to false, "" to false, "x" to false)) {
            f.writeText(content)
            assertEquals(content, valid, KillSwitch.markerValid(f, 7))
            assertFalse(content, content == "-1" && KillSwitch.markerValid(f, -1))
            assertTrue(content, f.exists())
        }
        assertFalse(KillSwitch.markerValid(java.io.File(tmp.root, "missing"), 7))
    }

    @Test
    fun sandboxUid() {
        assertEquals(20123, KillSwitch.sdkSandboxUid(10123))
        assertEquals(null, KillSwitch.sdkSandboxUid(1000))
    }
}
