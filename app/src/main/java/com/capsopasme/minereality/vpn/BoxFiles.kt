package com.capsopasme.minereality.vpn

import android.content.Context
import java.io.File

/** 内核文件路径。单独放置，界面进程引用时不会加载任何 libbox 类。 */
object BoxFiles {
    fun workDir(context: Context) = File(context.filesDir, "box").apply { mkdirs() }

    fun logFile(context: Context) = File(workDir(context), "box.log")
}
