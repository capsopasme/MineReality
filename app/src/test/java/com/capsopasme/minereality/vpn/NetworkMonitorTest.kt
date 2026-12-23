package com.capsopasme.minereality.vpn

import com.capsopasme.minereality.vpn.NetworkMonitor.Companion.globalPrefixes
import com.capsopasme.minereality.vpn.NetworkMonitor.Companion.prefixesReplaced
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NetworkMonitorTest {
    private fun prefixes(vararg ip: String) = globalPrefixes(ip.map { InetAddress.getByName(it) })

    @Test
    fun onlyGlobalIpv6Counts() {
        assertEquals(emptySet<String>(), prefixes("192.168.1.2", "fe80::1", "fd00::1"))
        assertEquals(setOf("2408800000010002"), prefixes("10.0.0.2", "2408:8000:1:2::1", "2408:8000:1:2:aaaa:bbbb:cccc:dddd"))
    }

    /** 临时地址轮换只变后 64 位：不能重置连接，否则每天白白唤醒几次基带。 */
    @Test
    fun temporaryAddressRotationIsIgnored() =
        assertFalse(prefixesReplaced(prefixes("2408:8000:1:2::1"), prefixes("2408:8000:1:2::ffff")))

    @Test
    fun overlapDuringRenumberingIsIgnored() =
        assertFalse(prefixesReplaced(prefixes("2408:8000:1:2::1"), prefixes("2408:8000:1:2::1", "2408:8000:9:9::1")))

    @Test
    fun newPrefixResets() =
        assertTrue(prefixesReplaced(prefixes("2408:8000:1:2::1"), prefixes("2408:8000:9:9::1")))

    @Test
    fun missingPrefixIsNotAChange() {
        assertFalse(prefixesReplaced(emptySet(), prefixes("2408:8000:1:2::1")))
        assertFalse(prefixesReplaced(prefixes("2408:8000:1:2::1"), emptySet()))
    }
}
