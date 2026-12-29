package com.capsopasme.minereality.vpn

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BoxFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun removesCrashReportsButKeepsTheLog() {
        val dir = tmp.root
        for (n in listOf("box.log", "CrashReport-vpn.log", "CrashReport-vpn.log.old", "crash_reports/2026-12-29T00-00-00/go.log")) {
            File(dir, n).apply { parentFile!!.mkdirs() }.writeText("x")
        }
        BoxFiles.removeCrashReports(dir)
        assertEquals(listOf("box.log"), dir.list()!!.toList())
        BoxFiles.removeCrashReports(dir) // 本来就没有时也不出错
    }
}
