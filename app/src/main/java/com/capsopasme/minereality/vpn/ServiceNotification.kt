package com.capsopasme.minereality.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import com.capsopasme.minereality.R
import com.capsopasme.minereality.ui.MainActivity

/**
 * 前台服务通知：最低重要性（不在状态栏显示图标）、内容静态、从不周期刷新。
 */
class ServiceNotification(private val service: Service) {
    private val manager = service.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "VPN 状态", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                // 锁屏不显示（渠道设置只在首次创建时生效，所以下面每条通知也单独设置）
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            },
        )
    }

    fun build(title: String, text: String?, withStopAction: Boolean): Notification {
        val open = PendingIntent.getActivity(
            service, 0,
            Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (text != null) builder.setContentText(text)
        if (withStopAction) {
            val stop = PendingIntent.getService(
                service, 1,
                Intent(service, MineVpnService::class.java).setAction(VpnState.ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(Icon.createWithResource(service, R.drawable.ic_stat), "断开", stop).build(),
            )
        }
        return builder.build()
    }

    fun update(notification: Notification) = manager.notify(ID, notification)

    companion object {
        const val ID = 1
        private const val CHANNEL = "service"
    }
}
