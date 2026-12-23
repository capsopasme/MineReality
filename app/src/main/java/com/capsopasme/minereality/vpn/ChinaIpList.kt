package com.capsopasme.minereality.vpn

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * 国内 IP 列表：随安装包发布，来源与核对见 `geoip.properties` 和 `scripts/check-geoip.sh`。App 不联网更新它。
 *
 * 内核只能按路径读文件，所以连接前从安装包里放一份出来。单独占一个目录：
 * 内核会监视这个文件所在的整个目录，和 box.log 放在一起的话，每写一行日志都会惊动它一次。
 */
object ChinaIpList {
    private const val NAME = "geoip-cn.srs"

    /** @return 内核可读的文件。内容与安装包一致时不写盘；升级 App 或文件损坏后自动换成安装包里的。 */
    fun install(context: Context): File =
        install(File(context.filesDir, "geo"), context.assets.open(NAME).use { it.readBytes() })

    internal fun install(dir: File, bytes: ByteArray): File {
        val target = File(dir, NAME)
        val same = runCatching { target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes) }.getOrDefault(false)
        if (same) return target
        // 不能在缺列表的情况下照常连接：那样"拦截"就成了摆设，用户却不知道
        try {
            dir.mkdirs()
            val tmp = File(dir, "$NAME.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) throw IOException("rename failed")
        } catch (e: IOException) {
            throw IOException("无法写入国内 IP 列表，请检查存储空间", e)
        }
        return target
    }
}
