package com.capsopasme.minereality.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ChinaIpListTest {
    @get:Rule val tmp = TemporaryFolder()
    private val bytes = ByteArray(1000) { it.toByte() }

    @Test
    fun installsAndKeepsUnchangedFile() {
        val dir = File(tmp.root, "geo")
        val f = ChinaIpList.install(dir, bytes)
        assertArrayEquals(bytes, f.readBytes())
        // 目录里不能有别的文件：内核监视整个目录
        assertEquals(listOf("geoip-cn.srs"), dir.list()!!.toList())
        f.setLastModified(1_000_000)
        ChinaIpList.install(dir, bytes)
        assertEquals("内容没变不应写盘", 1_000_000, f.lastModified())
    }

    @Test
    fun replacesCorruptOrOldFile() {
        val dir = tmp.root
        for (bad in listOf(ByteArray(0), ByteArray(1000), bytes.copyOf(500))) {
            File(dir, "geoip-cn.srs").writeBytes(bad)
            assertArrayEquals(bytes, ChinaIpList.install(dir, bytes).readBytes())
        }
    }

    /** 写不进去必须报错，不能返回一个不存在的文件让连接照常进行。 */
    @Test
    fun failsLoudly() {
        val notADir = tmp.newFile("geo")
        assertThrows(IOException::class.java) { ChinaIpList.install(notADir, bytes) }
    }
}
