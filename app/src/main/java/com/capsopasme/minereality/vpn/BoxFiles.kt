package com.capsopasme.minereality.vpn

import android.content.Context
import java.io.File

/** 内核文件路径。单独放置，界面进程引用时不会加载任何 libbox 类。 */
object BoxFiles {
    fun workDir(context: Context) = File(context.filesDir, "box").apply { mkdirs() }

    fun logFile(context: Context) = File(workDir(context), "box.log")

    /** 传给内核的崩溃报告来源名，决定 [removeCrashReports] 里的文件名。 */
    const val CRASH_SOURCE = "vpn"

    /** 内核的崩溃输出（`CrashReport-*.log`）和它归档的历史报告（`crash_reports/`）。 */
    internal fun removeCrashReports(workDir: File) {
        for (name in listOf("CrashReport-$CRASH_SOURCE.log", "CrashReport-$CRASH_SOURCE.log.old", "crash_reports")) {
            File(workDir, name).deleteRecursively()
        }
    }
}
