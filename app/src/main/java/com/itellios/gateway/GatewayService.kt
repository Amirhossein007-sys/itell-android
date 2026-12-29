package com.itellios.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class GatewayService : Service(), Gateway.Listener {
    private var lastNotifText = ""

    override fun onCreate() {
        super.onCreate()
        Gateway.init(application)
        createChannel()
        Gateway.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            Gateway.lastError = "اجرای سرویس پیش‌زمینه ناموفق بود: ${e.message}"
        }
        if (!Gateway.running) Gateway.start()
        return START_STICKY
    }

    override fun onDestroy() {
        Gateway.removeListener(this)
        Gateway.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onChanged() {
        val text = notifText()
        if (text == lastNotifText) return
        lastNotifText = text
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun notifText(): String = when {
        Gateway.secureLink && Gateway.audioActive ->
            "آیفون متصل است — صدا: " + if (Gateway.audioMode == "lan") "Wi-Fi" else "بلوتوث"
        Gateway.secureLink -> "آیفون متصل است"
        Gateway.advertising -> "در انتظار اتصال آیفون (آگهی‌دهی بلوتوث فعال)"
        else -> "در حال آماده‌سازی بلوتوث…"
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "iTell Gateway", NotificationManager.IMPORTANCE_LOW)
        channel.description = "ارتباط با آیفون از طریق بلوتوث"
        channel.setShowBadge(false)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String = notifText()): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GatewayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("iTell Gateway فعال است")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        try {
            @Suppress("DEPRECATION")
            builder.addAction(
                Notification.Action.Builder(android.R.drawable.ic_media_pause, "توقف", stopIntent).build()
            )
        } catch (_: Exception) {
        }
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "itell_gateway"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.itellios.gateway.STOP"
    }
}
