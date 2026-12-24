package com.jarvis.pikra

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

/** 권한·설정 상태 확인과 설정 화면 열기. 화면(홈·설정 탭)이 함께 쓴다. */
object PikraPerms {

    fun hasMic(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun hasNotification(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasSms(context: Context): Boolean = PikraSms.hasSendPermission(context)

    /** 안경 Wi-Fi 연결에 필요한 런타임 권한(Android 13+ 근처 Wi-Fi 기기, 12 이하 위치). */
    fun requiredWifiPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> emptyArray()
    }

    fun hasWifiPermissions(context: Context): Boolean =
        requiredWifiPermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    fun isAccessibilityEnabled(context: Context): Boolean {
        val expected = ComponentName(context, PikraAccessibilityService::class.java).flattenToString()
        val expectedShort = ComponentName(context, PikraAccessibilityService::class.java).flattenToShortString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any {
            it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true)
        }
    }

    fun canDrawOverlays(context: Context): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (_: Exception) {
        false
    }

    fun hasFullScreenIntent(context: Context): Boolean = PikraNotify.canUseFullScreenIntent(context)

    fun hasDndAccess(context: Context): Boolean = try {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.isNotificationPolicyAccessGranted
    } catch (_: Exception) {
        false
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(context.packageName)
    } catch (_: Exception) {
        false
    }

    // ---- 설정 화면 열기 ----

    fun openAppDetails(context: Context) = safeStart(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    )

    fun openNotificationSettings(context: Context) {
        val ok = safeStart(
            context,
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        )
        if (!ok) openAppDetails(context)
    }

    fun openAccessibilitySettings(context: Context) {
        val ok = safeStart(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        if (!ok) safeStart(context, Intent(Settings.ACTION_SETTINGS))
    }

    fun openOverlaySettings(context: Context) {
        val ok = safeStart(
            context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
        )
        if (!ok) safeStart(context, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
    }

    fun openFullScreenIntentSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val ok = safeStart(
                context,
                Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:${context.packageName}")
                )
            )
            if (!ok) openNotificationSettings(context)
        } else {
            openNotificationSettings(context)
        }
    }

    fun openDndAccessSettings(context: Context) {
        val ok = safeStart(context, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        if (!ok) openNotificationSettings(context)
    }

    fun requestBatteryExemption(context: Context) {
        if (!isIgnoringBatteryOptimizations(context)) {
            val ok = safeStart(
                context,
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}")
                )
            )
            if (!ok) safeStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } else {
            safeStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun safeStart(context: Context, intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }
}
