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
    const val STANDBY_CHANNEL_ID = "pikra_standby_channel"
    const val ALERT_CHANNEL_ID = "pikra_alert_channel"
    const val CALL_CHANNEL_ID = "pikra_call_channel"
    const val ALERT_NOTIFICATION_ID = 3002

    /** 잠금 화면에서 화면을 켜고 PikraWakeActivity를 띄우는 풀스크린 인텐트 알림(짧게 유지 후 자동 취소). */
    const val WAKE_NOTIFICATION_ID = 3003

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
                    STANDBY_CHANNEL_ID,
                    "피크라 절전 대기",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "피크라가 폰 마이크를 끄고 안경 연결만 유지하는 동안 보이는 알림"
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
            // 잠금 화면에서 화면을 켜고 통화를 열기 위한 풀스크린 인텐트용 채널(소리·진동 없음).
            manager.createNotificationChannel(
                NotificationChannel(
                    CALL_CHANNEL_ID,
                    "피크라 잠금 화면 통화 열기",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "화면이 꺼져 있거나 잠겼을 때 피클 통화 화면을 띄우는 알림"
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    setShowBadge(false)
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

    /** Android 14+ 에서 '전체 화면 알림' 권한이 허용됐는지. 13 이하는 설치 시 부여된 것으로 본다. */
    fun canUseFullScreenIntent(context: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.canUseFullScreenIntent()
        } else {
            true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * 화면이 꺼져 있거나 잠겼을 때: 풀스크린 인텐트 알림을 띄워 시스템이 화면을 켜고
     * PikraWakeActivity를 잠금 화면 위로 띄우게 한다.
     * '전체 화면 알림' 권한이 없으면 평소 알림처럼 표시되고, 사용자가 누르면 같은 화면이 열린다.
     */
    fun postWakeFullScreenIntent(context: Context, wakeIntent: Intent) {
        try {
            ensureChannels(context)
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val launchIntent = Intent(wakeIntent).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                20,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, CALL_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_pikra)
                .setContentTitle("피크라")
                .setContentText("피클 통화 여는 중… (누르면 통화 화면 열기)")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(pendingIntent)
                .setFullScreenIntent(pendingIntent, true)
                .setSound(null)
                .setVibrate(null)
                .setAutoCancel(true)
                .setTimeoutAfter(WAKE_NOTIFICATION_TIMEOUT_MS)
                .build()
            manager.notify(WAKE_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    fun cancelWakeFullScreenIntent(context: Context) {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(WAKE_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    private const val WAKE_NOTIFICATION_TIMEOUT_MS = 12_000L
}
