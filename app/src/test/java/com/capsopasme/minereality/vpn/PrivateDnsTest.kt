package com.capsopasme.minereality.vpn

import com.capsopasme.minereality.vpn.PrivateDns.Mode
import org.junit.Assert.assertEquals
import org.junit.Test

class PrivateDnsTest {
    private fun decide(setting: Result<String?>, specifier: String? = null, linkServer: String? = null, linkActive: Boolean = false) =
        PrivateDns.decide(setting, { specifier }, { linkServer }, { linkActive })

    /** 没有网络时网络属性是空的：以前会误报"关闭"，严格模式的提示也就不出现。 */
    @Test
    fun strictModeIsDetectedOffline() {
        assertEquals(Mode.Strict("dns.example.com"), decide(Result.success("hostname"), specifier = "dns.example.com"))
        assertEquals(Mode.Strict("dns.example.com"), decide(Result.success("hostname"), linkServer = "dns.example.com"))
        assertEquals(Mode.Strict("未知服务器"), decide(Result.success("hostname"), specifier = ""))
    }

    /** 刚关掉时网络属性还是旧的：以设置为准，不再闪一下过时的提示。 */
    @Test
    fun settingWinsOverStaleLinkProperties() {
        assertEquals(Mode.Off, decide(Result.success("off"), linkServer = "old.example.com", linkActive = true))
        assertEquals(Mode.Auto, decide(Result.success("opportunistic"), linkServer = "old.example.com"))
        assertEquals(Mode.Auto, decide(Result.success(null)))
    }

    @Test
    fun fallsBackToLinkPropertiesWhenSettingIsUnreadable() {
        for (unknown in listOf(Result.failure(SecurityException()), Result.success("something-new"))) {
            assertEquals(Mode.Strict("a"), decide(unknown, linkServer = "a", linkActive = true))
            assertEquals(Mode.Auto, decide(unknown, linkActive = true))
            assertEquals(Mode.Off, decide(unknown))
        }
    }
}
