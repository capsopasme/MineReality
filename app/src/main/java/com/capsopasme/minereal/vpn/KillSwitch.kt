package com.capsopasme.minereal.vpn

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.capsopasme.minereal.core.ConfigBuilder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 断网保护（需要 root）：用 iptables 拦下白名单应用「不经过 tun」的出站流量；
 * 同时做白名单隔离：白名单外的应用不能「主动绑定 tun」经代理发出（见 [table]）。
 *
 * VPN 正常时白名单应用的流量都走 tun，规则不会命中；`:vpn` 进程被杀、tun 消失后，
 * 这些应用的流量会落到物理网卡上，被规则当场拒绝，而不是用真实 IP 直连。
 * 规则在内核里，进程死了也还在，直到：手动断开、关闭本功能，或重启手机。
 *
 * 为什么不用系统的「屏蔽未使用 VPN 的连接」：它封锁 uid 0–99999 整段，放行名单只能按包名，
 * VPN 连着时 root 进程（模块脚本）和 adb shell 也会断网。
 *
 * - 只匹配白名单应用的 UID；其他应用、root、系统进程的数据包只多走几条 uid 比较规则。
 * - 本应用自身不拦：内核到节点的连接经 protect() 走物理网卡。
 * - 「局域网不走代理」打开时放行私有地址（这部分路由本来就不走 tun），但 DNS（53/853）除外。
 * - 用 iptables-restore 整表提交，规则和 OUTPUT 跳转在同一次提交里替换，中间没有不受保护的瞬间。
 *
 * 所有方法都会阻塞（启动 su），不要在主线程调用（[isActive]/[isConfirmed]/[sdkSandboxUid] 除外）。
 */
object KillSwitch {
    private const val TAG = "KillSwitch"
    private const val CHAIN = "mr_ks"
    private const val BLOCK = "mr_ks_b"
    /** 白名单隔离：只允许白名单 UID 从 tun 发出。 */
    private const val ISOLATE = "mr_ks_t"

    /** 系统私人 DNS（DoT）连接的属主 AID_DNS：白名单应用的加密 DNS 经 tun 发出时用它。 */
    private const val AID_DNS = 1051
    /**
     * 两个标记文件，内容都是写入时的开机次数（规则重启后消失，标记随之失效）：
     * - [MARKER]「规则可能在内核里」：保守，只在确认移除成功后才删。决定断开时要不要去移除、
     *   VPN 停止时是否显示"断网保护中"。任何失败路径都不能误删它，否则会留下没人管的孤儿规则。
     * - [CONFIRMED]「规则确认已完整生效」：只在写入成功时创建，任何写入/移除开始前先删。
     *   决定连接中是否提示"断网保护未生效"。
     */
    private const val MARKER = "killswitch"
    private const val CONFIRMED = "killswitch.ok"
    private const val TIMEOUT_S = 10L

    // 不含 100.64.0.0/10：那是运营商级 NAT 的地址段，不是局域网，放行只会让发往运营商内网的流量绕过代理
    private val LAN4 = listOf(
        "10.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.168.0.0/16",
        "224.0.0.0/4", "255.255.255.255/32",
    )
    private val LAN6 = listOf("fc00::/7", "fe80::/10", "ff00::/8")

    /**
     * 主用户的普通应用 UID（10000–19999）及其 SDK Sandbox UID（20000–29999，Android 13+ 系统会把
     * VPN 内应用的 sandbox 进程一并纳入 VPN）。全局模式下保护整个范围。
     */
    private const val APP_UID_RANGE = "10000-29999"

    /** 主用户以外的全部 UID：双开空间（user 999）、工作资料、手机分身等，每个用户占 [PER_USER_RANGE] 个。 */
    private const val OTHER_USERS_UID_RANGE = "100000-2147483647"

    /** 系统给 VPN 网卡起的名字。 */
    private val TUN_NAME = Regex("^tun\\d{1,4}$")

    class Result(val ok: Boolean, val message: String? = null)

    /**
     * 应用 UID 对应的 SDK Sandbox UID（同一用户内 appId + 10000）；不是普通应用 UID 时返回 null。
     * 与系统 Process.toSdkSandboxUid 的算法相同（那个接口不在公开 SDK 里，不直接调用）。
     */
    fun sdkSandboxUid(uid: Int): Int? {
        val appId = uid % PER_USER_RANGE
        return if (appId in 10000..19999) uid + 10000 else null
    }

    private const val PER_USER_RANGE = 100000

    /** 是否已检测到 root。 */
    fun checkRoot(): Result {
        val (code, out) = su("id -u")
        return if (code == 0 && out.trim().lines().lastOrNull()?.trim() == "0") {
            Result(true)
        } else {
            Result(false, rootError(code, out))
        }
    }

    /**
     * 写入（或替换）规则。
     * @param uids 要保护的应用 UID；null 表示全局模式（保护所有普通应用）。
     * @param ownUid 本应用 UID，永不拦截。
     * @param tunName 本应用 TUN 此刻的网卡名。重建 TUN 后会变，所以每次连接/重载都要重新写入规则。
     */
    fun apply(context: Context, uids: Set<Int>?, ownUid: Int, bypassLan: Boolean, tunName: String?): Result {
        // 要拼进 root 脚本，只认系统给 VPN 起的名字
        val tun = tunName?.takeIf { TUN_NAME.matches(it) }
        if (tun == null) Log.w(TAG, "unknown tun name, other users' VPNs stay blocked")
        val script = buildString {
            append(restore("iptables", table(uids, ownUid, if (bypassLan) LAN4 else emptyList(), ConfigBuilder.TUN_NET4, tun)))
            append(restore("ip6tables", table(uids, ownUid, if (bypassLan) LAN6 else emptyList(), ConfigBuilder.TUN_NET6, tun)))
            appendLine("exit 0")
        }
        val gen = generation.incrementAndGet()
        confirmed(context).delete()
        val (code, out) = su(script)
        if (code != 0) {
            Log.w(TAG, "apply failed ($code): $out")
            when (code) {
                // 脚本跑了一半（例如 IPv4 成功、IPv6 失败）：立即回滚，不留半成品规则。脚本很快，不会久等。
                // 回滚确认成功才清标记；回滚也失败时标记保留，断开时还会再试。
                CODE_PARTIAL -> {
                    writeMarker(context)
                    if (su(REMOVE_SCRIPT).first == 0) marker(context).delete()
                }
                // 超时：不知道执行到了哪一步。不在调用线程再等一轮（会把控制线程堵上 20 秒），
                // 先按"规则可能存在"记下标记，后台回滚。回滚轮到执行时若已有更新的写入/移除
                // （代际变了），就不再回滚——否则会把新写入的规则删掉。
                CODE_TIMEOUT -> {
                    writeMarker(context)
                    Thread({
                        synchronized(suLock) { if (generation.get() == gen) remove(context) }
                    }, "killswitch-rollback").apply { isDaemon = true }.start()
                }
                // 没有 root、被拒绝等：su 没有执行脚本，内核里原来有什么就还是什么，标记保持原样
                else -> {}
            }
            return Result(false, if (code == CODE_PARTIAL) "写入 iptables 规则失败" else rootError(code, out))
        }
        writeMarker(context)
        writeMarker(context, CONFIRMED)
        Log.i(TAG, "applied: ${uids?.size ?: "all"} uids, lan=$bypassLan")
        return Result(true)
    }

    /** 移除全部规则。没有规则时也安全。 */
    fun remove(context: Context): Result {
        generation.incrementAndGet()
        confirmed(context).delete()
        val (code, out) = su(REMOVE_SCRIPT)
        if (code != 0) {
            // 标记保留：规则可能还在，下次断开/解除时会再试
            Log.w(TAG, "remove failed ($code): $out")
            return Result(false, rootError(code, out))
        }
        marker(context).delete()
        Log.i(TAG, "removed")
        return Result(true)
    }

    /**
     * 规则可能在内核里（保守判断，见 [MARKER]；不启动 su，可在主线程调用）。
     * VPN 停止时为 true 即"断网保护中"，断开/解除时据此去移除。
     */
    fun isActive(context: Context): Boolean = validMarker(context, MARKER)

    /** 规则确认已完整生效（见 [CONFIRMED]）。连接中为 false 时应提示"断网保护未生效"。 */
    fun isConfirmed(context: Context): Boolean = validMarker(context, CONFIRMED)

    private fun validMarker(context: Context, name: String): Boolean {
        val f = File(context.filesDir, name)
        return f.exists() && markerValid(f, bootCount(context))
    }

    /**
     * 只读，绝不删除：界面进程读的时候，VPN 进程可能正写到一半（文件还是空的），或刚要换掉上次开机留下的旧标记。
     * 以前读到无效内容就删，会误删刚写好的标记，断开时就没人去移除规则了。
     * 过期的标记留着无害：开机次数对不上就不算数，下次写入或移除时自然处理掉。
     */
    internal fun markerValid(f: File, boot: Int): Boolean {
        val saved = runCatching { f.readText().trim().toInt() }.getOrNull() ?: return false
        // 读不到开机次数（-1）时不能判定"同一次开机"，否则标记会永远有效
        return saved >= 0 && saved == boot
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 一个协议族的写入脚本：[rules] 之后接上 OUTPUT 跳转，一次提交。
     * 已有几条旧跳转就先删几条再插到最前面，都在同一个事务里：以前是先删再插两条命令，
     * 中间有几毫秒没有挂上。-D 必须与实际条数相符，多一条整个事务都会失败，所以先数。
     */
    internal fun restore(tool: String, rules: String) = buildString {
        appendLine("n=\$($tool -w -S OUTPUT 2>/dev/null | grep -c -- '-j $CHAIN\$')")
        appendLine("{")
        appendLine("cat <<'MR_EOF'")
        append(rules)
        appendLine("MR_EOF")
        appendLine("while [ \"\${n:-0}\" -gt 0 ]; do echo '-D OUTPUT -j $CHAIN'; n=\$((n-1)); done")
        appendLine("echo '-I OUTPUT 1 -j $CHAIN'")
        appendLine("echo COMMIT")
        appendLine("} | $tool-restore -w --noflush || exit $CODE_PARTIAL")
    }

    /**
     * 自定义链的全部规则，不含结尾的 COMMIT（见 [restore]）。
     * @param tunNet 本应用 TUN 的网段（与 [lan] 同一协议族）。
     * @param tunName 本应用 TUN 的网卡名；null 表示不知道，此时不给其他用户的 VPN 放行，宁可误拦也不漏。
     */
    internal fun table(uids: Set<Int>?, ownUid: Int, lan: List<String>, tunNet: String, tunName: String?) = buildString {
        appendLine("*filter")
        // --noflush 下声明已存在的自定义链会先清空它，整张表在 COMMIT 时一次替换
        appendLine(":$CHAIN - [0:0]")
        appendLine(":$BLOCK - [0:0]")
        appendLine(":$ISOLATE - [0:0]")
        if (uids != null) {
            // 白名单隔离：Linux 5.7+ 允许普通应用 setsockopt(SO_BINDTODEVICE, "tun0")，白名单外的应用
            // 借此能把流量直接灌进 tun，经代理发出并拿到节点出口 IP（真机已复现）。
            // 这里只让白名单 UID、本应用和 AID_DNS 从 tun 发出；没有所属 socket 的内核包（TCP RST、ICMP 回应等）放行。
            appendLine("-A $CHAIN -o tun+ -j $ISOLATE")
            appendLine("-A $ISOLATE -m owner ! --socket-exists -j RETURN")
            appendLine("-A $ISOLATE -m owner --uid-owner $ownUid -j RETURN")
            appendLine("-A $ISOLATE -m owner --uid-owner $AID_DNS -j RETURN")
            for (uid in uids.sorted()) appendLine("-A $ISOLATE -m owner --uid-owner $uid -j RETURN")
            // 双开空间等其他用户可以有自己的 VPN（tun1），而 iptables 是全机共用的：不能把它们一起拦掉。
            // 必须同时满足"不是本应用的网卡"和"源地址不是本应用 TUN 的地址"：
            // - 只看源地址不够：应用绑定本应用的 tun 时可以自己指定源地址（例如 Wi-Fi 的），照样能从节点出去（已复现）；
            // - 只看网卡名不够：重建 TUN 时系统会在 tun0 / tun1 之间切换，到规则重写之前名字是旧的。
            if (tunName != null) {
                appendLine("-A $ISOLATE ! -s $tunNet ! -o $tunName -m owner --uid-owner $OTHER_USERS_UID_RANGE -j RETURN")
            }
            appendLine("-A $ISOLATE -j REJECT")
        }
        appendLine("-A $CHAIN -m owner --uid-owner $ownUid -j RETURN")
        if (uids == null) {
            appendLine("-A $CHAIN -m owner --uid-owner $APP_UID_RANGE -j $BLOCK")
        } else {
            for (uid in uids.sorted()) appendLine("-A $CHAIN -m owner --uid-owner $uid -j $BLOCK")
        }
        appendLine("-A $BLOCK -o lo -j RETURN")
        appendLine("-A $BLOCK -o tun+ -j RETURN")
        if (lan.isNotEmpty()) {
            // 局域网放行之前先拦 DNS：否则 VPN 断开后，域名查询会发到路由器（私有地址）再被明文转给运营商。
            // VPN 正常时也挡住绕过系统 DNS、直接问路由器的应用（路由层排除做不到按端口区分，这里可以）。
            appendLine("-A $BLOCK -p udp --dport 53 -j REJECT")
            appendLine("-A $BLOCK -p tcp --dport 53 -j REJECT")
            appendLine("-A $BLOCK -p tcp --dport 853 -j REJECT")
            appendLine("-A $BLOCK -p udp --dport 853 -j REJECT") // DNS over QUIC
        }
        for (dst in lan) appendLine("-A $BLOCK -d $dst -j RETURN")
        appendLine("-A $BLOCK -j REJECT")
    }

    private val REMOVE_SCRIPT = """
        for T in iptables ip6tables; do
          while ${'$'}T -w -D OUTPUT -j $CHAIN 2>/dev/null; do :; done
          ${'$'}T -w -F $CHAIN 2>/dev/null
          ${'$'}T -w -F $BLOCK 2>/dev/null
          ${'$'}T -w -F $ISOLATE 2>/dev/null
          ${'$'}T -w -X $CHAIN 2>/dev/null
          ${'$'}T -w -X $BLOCK 2>/dev/null
          ${'$'}T -w -X $ISOLATE 2>/dev/null
        done
        exit 0
    """.trimIndent()

    internal fun rootError(code: Int, out: String): String = when {
        code == CODE_NO_SU -> "没有 root：请在 KernelSU 管理器中授权 MineReal"
        code == CODE_TIMEOUT -> "root 命令超时"
        out.contains("denied", ignoreCase = true) || out.contains("not allowed", ignoreCase = true) ->
            "root 被拒绝：请在 KernelSU 管理器中授权 MineReal"
        else -> "root 命令失败（$code）"
    }

    /** 同一进程内的 su 串行执行：超时后的后台回滚不会和下一次写入交错。 */
    private val suLock = Any()

    /** 以 root 执行脚本（经 stdin 传入，不出现在进程参数里）。返回退出码和合并后的输出。 */
    internal fun su(script: String): Pair<Int, String> = synchronized(suLock) { suLocked(script) }

    private fun suLocked(script: String): Pair<Int, String> {
        val process = try {
            ProcessBuilder("su").redirectErrorStream(true).start()
        } catch (e: Exception) {
            return CODE_NO_SU to (e.message ?: "")
        }
        return try {
            // 输出在另一个线程里边读边收：先等退出再读，输出超过管道容量时双方会互相等到超时
            val output = StringBuilder()
            val reader = Thread({
                runCatching {
                    val text = process.inputStream.use { it.readBytes().decodeToString() }
                    synchronized(output) { output.append(text) }
                }
            }, "su-output").apply { isDaemon = true; start() }
            try {
                process.outputStream.use { it.write((script + "\n").toByteArray()) }
            } catch (e: java.io.IOException) {
                // Broken pipe：su 没读脚本就退出了（例如被拒绝）。照常取退出码和输出，不要当成"没有 su"。
                Log.w(TAG, "su exited before reading script", e)
            }
            if (!process.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return CODE_TIMEOUT to ""
            }
            reader.join(1000)
            process.exitValue() to synchronized(output) { output.toString() }
        } catch (e: Exception) {
            process.destroyForcibly()
            CODE_NO_SU to (e.message ?: "")
        }
    }

    private fun marker(context: Context) = File(context.filesDir, MARKER)

    private fun confirmed(context: Context) = File(context.filesDir, CONFIRMED)

    private fun writeMarker(context: Context, name: String = MARKER) {
        runCatching { File(context.filesDir, name).writeText(bootCount(context).toString()) }
    }

    /** 每次写入/移除加一：超时后的后台回滚据此判断自己是否已过时。 */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    private fun bootCount(context: Context): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private const val CODE_NO_SU = -1
    private const val CODE_TIMEOUT = -2
    /** 脚本自己的退出码：iptables-restore 失败。 */
    private const val CODE_PARTIAL = 3
}
