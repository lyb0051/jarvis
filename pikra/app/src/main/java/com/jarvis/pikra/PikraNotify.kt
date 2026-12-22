package com.jarvis.pikra

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/** 피크라 알림 채널과 상태 알림. */
object PikraNotify {
    const val MIC_CHANNEL_ID = "pikra_mic_channel"
    const val ALERT_CHANNEL_ID = "pikra_alert_channel"
    const val ALERT_NOTIFICATION_ID = 3002

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    MIC_CHANNEL_ID,
                    "피크라 상시 듣기",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "피크라가 마이크로 호출어를 듣는 동안 보이는 알림"
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "피크라 알림",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "피클 통화 시작·자동 클릭 결과 알림"
                }
            )
        }
    }

    fun postAlert(context: Context, text: String) {
        try {
            ensureChannels(context)
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                10,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                .setContentTitle("피크라")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(R.drawable.ic_stat_pikra)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()
            manager.notify(ALERT_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }
}
