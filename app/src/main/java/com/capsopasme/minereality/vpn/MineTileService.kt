package com.capsopasme.minereality.vpn

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.capsopasme.minereality.data.Store
import com.capsopasme.minereality.ui.MainActivity

/**
 * 控制中心磁贴（Active 模式）。
 *
 * - 与 VPN 服务同在 `:vpn` 进程，直接读 [VpnStatus]，不绑定任何服务；
 * - Active 模式下系统不会在每次下拉控制中心时唤起本服务，只在 VPN 状态变化
 *   （服务调用 [requestUpdate]）或用户点击时才运行。
 */
class MineTileService : TileService() {

    override fun onTileAdded() = refresh()

    override fun onStartListening() = refresh()

    override fun onClick() {
        when (VpnStatus.state) {
            VpnState.STARTED -> {
                startService(Intent(this, MineVpnService::class.java).setAction(VpnState.ACTION_STOP))
            }
            VpnState.STOPPED -> {
                if (Store.load(this).selected == null || VpnService.prepare(this) != null) {
                    // 没有节点或没有 VPN 授权：打开应用完成后自动连接。
                    openApp(connect = true)
                } else {
                    VpnStatus.state = VpnState.STARTING
                    refresh()
                    try {
                        startForegroundService(Intent(this, MineVpnService::class.java).setAction(VpnState.ACTION_START))
                    } catch (e: Exception) {
                        // 极少数情况下系统拒绝从磁贴直接启动前台服务：退回到打开应用连接。
                        VpnStatus.state = VpnState.STOPPED
                        refresh()
                        openApp(connect = true)
                    }
                }
            }
            else -> {} // 正在切换中，忽略重复点击
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val state = VpnStatus.state
        tile.state = when (state) {
            VpnState.STARTED -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.subtitle = when (state) {
            VpnState.STARTED -> VpnStatus.nodeName.ifEmpty { "已连接" }
            VpnState.STARTING -> "连接中…"
            VpnState.STOPPING -> "断开中…"
            else -> "未连接"
        }
        tile.updateTile()
    }

    private fun openApp(connect: Boolean) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (connect) action = MainActivity.ACTION_CONNECT }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestUpdate(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, MineTileService::class.java))
            }
        }
    }
}
