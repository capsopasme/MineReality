package com.capsopasme.minereality.vpn

import android.content.Context
import android.os.PowerManager
import android.util.Log

/**
 * 用 root 恢复系统级的后台豁免。
 *
 * HyperOS 的电量管家会在后台把应用移出系统 Doze 白名单（真机：未重装、未改设置，约 20 分钟后被移出），
 * 之后深度休眠时网络可能被挂起。这里只做两件有公开语义的事：
 * - `dumpsys deviceidle whitelist +包名`：等同于「忽略电池优化」；
 * - `cmd appops set 包名 RUN_ANY_IN_BACKGROUND allow`：解除系统的「后台限制」。
 *
 * 不碰 MIUI 私有的自启动 op 和 `MILLET_NO_RESTRICT_APP`：没有文档，写了也可能被电量管家同步回去。
 * 没有任何定时器：只在用户点击，或每次连接时（已授权 root 且确实被移出时）顺带执行一次。
 *
 * 会阻塞（启动 su），不要在主线程调用。
 */
object BackgroundExemption {
    private const val TAG = "BackgroundExemption"

    fun isExempt(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun restore(context: Context): KillSwitch.Result {
        val pkg = context.packageName
        val script = buildString {
            appendLine("fail=0")
            appendLine("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1 || fail=1")
            appendLine("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || fail=1")
            appendLine("exit \$fail")
        }
        val (code, out) = KillSwitch.su(script)
        // 以系统查询结果为准：脚本里第二条失败（个别系统没有该 op）不影响"忽略电池优化"本身
        if (isExempt(context)) {
            if (code != 0) Log.w(TAG, "restore partially failed ($code): $out")
            Log.i(TAG, "restored")
            return KillSwitch.Result(true)
        }
        Log.w(TAG, "restore failed ($code): $out")
        return KillSwitch.Result(false, if (code == 0 || code == 1) "系统没有接受修改" else KillSwitch.rootError(code, out))
    }
}
