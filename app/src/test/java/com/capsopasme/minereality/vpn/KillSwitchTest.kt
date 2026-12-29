package com.capsopasme.minereality.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KillSwitchTest {
    private val table = KillSwitch.table(setOf(10123, 20123), 10200, listOf("192.168.0.0/16"), "198.18.0.0/30")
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
     * 但它们绑定本应用的 tun（源地址是本应用 TUN 的地址）仍要拦，主用户白名单外的应用照旧全拦。
     */
    @Test
    fun otherUsersVpnIsNotIsolated() {
        val other = lines.indexOf("-A mr_ks_t ! -s 198.18.0.0/30 -m owner --uid-owner 100000-2147483647 -j RETURN")
        assertTrue(other in 0 until lines.indexOf("-A mr_ks_t -j REJECT"))
        assertEquals("-A mr_ks_t -j REJECT", lines.last { it.startsWith("-A mr_ks_t") })
    }

    @Test
    fun globalModeCoversAllAppsWithoutIsolation() {
        val global = KillSwitch.table(null, 10200, emptyList(), "198.18.0.0/30")
        assertTrue(global.contains("-A mr_ks -m owner --uid-owner 10000-29999 -j mr_ks_b"))
        assertFalse(global.contains("-j mr_ks_t"))
    }

    @Test
    fun sandboxUid() {
        assertEquals(20123, KillSwitch.sdkSandboxUid(10123))
        assertEquals(null, KillSwitch.sdkSandboxUid(1000))
    }
}
