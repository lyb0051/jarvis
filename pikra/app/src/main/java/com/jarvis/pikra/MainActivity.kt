package com.jarvis.pikra

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 피크라 첫 화면(v0.1.1).
 * 권한 상태와 각 설정 화면 바로가기, 듣기 시작/끄기, 실시간 진단(엔진 상태·RMS·들은 말·호출어 매칭),
 * 최근 호출·자동 클릭 기록, 진단 로그 복사/공유를 보여 준다.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var listeningView: TextView
    private lateinit var micView: TextView
    private lateinit var notifView: TextView
    private lateinit var accessibilityView: TextView
    private lateinit var overlayView: TextView
    private lateinit var batteryView: TextView
    private lateinit var logView: TextView
    private lateinit var listenButton: Button

    // v0.1.1 실시간 진단 섹션
    private lateinit var diagStatusView: TextView
    private lateinit var diagRmsTextView: TextView
    private lateinit var diagRmsBar: ProgressBar
    private lateinit var diagHeardView: TextView
    private lateinit var diagMatchedView: TextView
    private lateinit var diagSourceView: TextView

    private val diagRunnable = object : Runnable {
        override fun run() {
            refreshDiagnostics()
            handler.postDelayed(this, 500L)
        }
    }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.statusBarColor = Color.parseColor("#FFF6EC")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        } catch (_: Exception) {
        }
        PikraNotify.ensureChannels(this)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshRunnable)
        handler.post(diagRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
        handler.removeCallbacks(diagRunnable)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(color)
        }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
            setBackgroundColor(BG)
            fitsSystemWindows = true
        }

        root.addView(TextView(this).apply {
            text = "피크라"
            textSize = 28f
            setTypeface(null, Typeface.BOLD)
            setTextColor(TEXT)
        })
        root.addView(TextView(this).apply {
            text = "'피크라'라고 부르면 피클 통화를 바로 시작해요"
            textSize = 15f
            setTextColor(TEXT_SUB)
            setPadding(0, dp(4), 0, dp(18))
        })

        // 듣기 상태 카드
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = rounded(BG_CARD, 18f)
        }
        listeningView = TextView(this).apply {
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(TEXT)
        }
        listenButton = Button(this).apply {
            textSize = 18f
            setOnClickListener { toggleListening() }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        card.addView(listeningView)
        card.addView(listenButton)
        root.addView(card)

        // 진단 카드 (0.5초마다 갱신) — 화면 캡처 한 장으로 원인을 볼 수 있게
        val diagCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = rounded(BG_CARD, 18f)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(12)
            layoutParams = lp
        }
        diagCard.addView(TextView(this).apply {
            text = "진단 (실시간)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(TEXT_SUB)
            setPadding(0, 0, 0, dp(4))
        })
        diagStatusView = diagTextView(15f)
        diagCard.addView(diagStatusView)
        diagRmsTextView = diagTextView(13f)
        diagCard.addView(diagRmsTextView)
        diagRmsBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = RMS_BAR_MAX
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(6)
            }
        }
        diagCard.addView(diagRmsBar)
        diagHeardView = diagTextView(14f)
        diagCard.addView(diagHeardView)
        diagMatchedView = diagTextView(13f)
        diagCard.addView(diagMatchedView)
        diagSourceView = diagTextView(12f)
        diagCard.addView(diagSourceView)
        root.addView(diagCard)

        root.addView(sectionTitle("권한과 설정"))

        micView = statusTextView()
        root.addView(statusRow("마이크", micView, "마이크 허용") {
            if (!hasMicPermission()) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            } else {
                openAppDetailsSettings()
            }
        })

        notifView = statusTextView()
        root.addView(statusRow("알림", notifView, "알림 허용") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission()) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIF)
            } else {
                openNotificationSettings()
            }
        })

        accessibilityView = statusTextView()
        root.addView(statusRow("접근성 서비스 (자동 클릭)", accessibilityView, "설정 열기") {
            openAccessibilitySettings()
        })
        root.addView(hint("설정 → 접근성 → 설치된 앱 → 피크라 → 사용을 켜 주세요"))

        overlayView = statusTextView()
        root.addView(statusRow("다른 앱 위에 표시", overlayView, "허용") {
            openOverlaySettings()
        })
        root.addView(hint("다른 앱을 쓰거나 화면이 꺼져 있을 때도 피클 통화 화면을 바로 열어요"))

        batteryView = statusTextView()
        root.addView(statusRow("배터리 최적화 예외", batteryView, "설정 열기") {
            requestBatteryExemption()
        })
        root.addView(hint("화면이 꺼져도 계속 듣게 해요"))

        root.addView(sectionTitle("기록"))
        logView = TextView(this).apply {
            textSize = 13f
            setTextColor(TEXT_SUB)
            setPadding(0, dp(4), 0, dp(14))
        }
        root.addView(logView)

        val exportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val copyButton = Button(this).apply {
            text = "진단 로그 복사"
            textSize = 14f
            setOnClickListener { copyDiagnosticLog() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val shareButton = Button(this).apply {
            text = "진단 로그 공유"
            textSize = 14f
            setOnClickListener { shareDiagnosticLog() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        exportRow.addView(copyButton)
        exportRow.addView(shareButton)
        root.addView(exportRow)

        val testButton = Button(this).apply {
            text = "지금 피클 통화 열기 (접근성 테스트)"
            textSize = 14f
            setOnClickListener {
                try {
                    PikraService.testLaunch(this@MainActivity)
                } catch (_: Exception) {
                }
            }
        }
        root.addView(testButton)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            addView(root)
        }
        return scroll
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTypeface(null, Typeface.BOLD)
        setTextColor(TEXT_SUB)
        setPadding(0, dp(22), 0, dp(4))
    }

    private fun hint(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(TEXT_SUB)
        setPadding(0, 0, 0, dp(4))
    }

    private fun statusTextView(): TextView = TextView(this).apply {
        textSize = 13f
        setPadding(0, dp(2), 0, 0)
    }

    private fun diagTextView(size: Float): TextView = TextView(this).apply {
        textSize = size
        setTextColor(TEXT)
        setPadding(0, dp(1), 0, dp(1))
    }

    /** 진단 카드에서 보여 주는 실시간 상태를 글자로 만든다(화면 표시와 복사·공유가 같은 내용을 쓰게). */
    private fun buildDiagnosticState(): List<String> {
        val now = System.currentTimeMillis()
        val listening = PikraState.isListening
        val rawStatus = PikraState.engineStatus
        val status = if (rawStatus.isNotBlank()) rawStatus else if (listening) "듣는 중" else "듣기 꺼짐"
        val rms = PikraState.lastRms
        val heardAt = PikraState.lastHeardAt
        val heard = if (heardAt > 0L && PikraState.lastHeardText.isNotBlank()) {
            "\"${PikraState.lastHeardText}\" (${agoText(now - heardAt)})"
        } else "(아직 없음)"
        val matchedAt = PikraState.lastMatchedAt
        val matched = if (matchedAt > 0L) {
            "\"${PikraState.lastMatchedText}\" (${formatTime(matchedAt)})"
        } else "아직 없음"
        val source = PikraState.audioSourceName.takeIf { it.isNotBlank() } ?: "-"
        return listOf(
            "상태: $status",
            String.format(Locale.US, "마이크 소리(RMS): %.0f (게이트 %.0f)", rms, PikraService.MIC_GATE_RMS),
            "방금 들은 말: $heard",
            "호출어 매칭: $matched",
            "마이크 소스: $source"
        )
    }

    private fun refreshDiagnostics() {
        val lines = buildDiagnosticState()
        val listening = PikraState.isListening
        val rms = PikraState.lastRms
        val heardAt = PikraState.lastHeardAt
        val now = System.currentTimeMillis()

        diagStatusView.text = lines[0]
        diagStatusView.setTextColor(if (listening) TEXT else TEXT_SUB)

        var rmsLine = lines[1]
        if (listening && rms > 0.0 && rms < PikraService.MIC_GATE_RMS) {
            rmsLine += "  — 너무 작아서 묵음 처리됨"
        }
        diagRmsTextView.text = rmsLine
        diagRmsBar.progress = rms.toInt().coerceIn(0, RMS_BAR_MAX)

        diagHeardView.text = lines[2]
        diagHeardView.setTextColor(
            if (heardAt > 0L && now - heardAt < 15_000L) TEXT else TEXT_SUB
        )
        diagMatchedView.text = lines[3]
        diagSourceView.text = lines[4]
        diagSourceView.setTextColor(TEXT_SUB)
    }

    private fun agoText(ms: Long): String = when {
        ms < 1_500L -> "방금"
        ms < 60_000L -> "${ms / 1000}초 전"
        ms < 3_600_000L -> "${ms / 60_000}분 전"
        else -> "${ms / 3_600_000L}시간 전"
    }

    /** 화면의 실시간 진단 + 기록 + 권한/기기 정보를 한 덩어리 텍스트로 만든다. */
    private fun buildDiagnosticText(): String {
        val sb = StringBuilder()
        sb.appendLine("=== 피크라 진단 로그 ===")
        sb.appendLine("시각: ${formatTime(System.currentTimeMillis())}")
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        val versionCode = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionCode
        } catch (_: Exception) {
            -1
        }
        sb.appendLine("앱: 피크라 v$versionName (code $versionCode)")
        sb.appendLine("기기: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("듣기: ${if (PikraState.isListening) "켜짐" else "꺼짐"}")
        sb.appendLine("[실시간 진단]")
        for (line in buildDiagnosticState()) sb.appendLine(line)
        sb.appendLine("[기록]")
        sb.appendLine(buildLog())
        sb.appendLine("[권한]")
        sb.appendLine("마이크: ${if (hasMicPermission()) "허용" else "꺼짐"}")
        sb.appendLine("알림: ${if (hasNotificationPermission()) "허용" else "꺼짐"}")
        sb.appendLine("접근성 서비스: ${if (isAccessibilityEnabled()) "켜짐" else "꺼짐"}")
        val overlayOk = try {
            Settings.canDrawOverlays(this)
        } catch (_: Exception) {
            false
        }
        sb.appendLine("다른 앱 위에 표시: ${if (overlayOk) "허용" else "꺼짐"}")
        sb.appendLine("배터리 최적화 예외: ${if (isIgnoringBatteryOptimizations()) "적용됨" else "꺼짐"}")
        return sb.toString().trimEnd()
    }

    private fun copyDiagnosticLog() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("피크라 진단 로그", buildDiagnosticText()))
            Toast.makeText(this, "진단 로그를 복사했어요", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "복사하지 못했어요", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareDiagnosticLog() {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "피크라 진단 로그")
                putExtra(Intent.EXTRA_TEXT, buildDiagnosticText())
            }
            startActivity(Intent.createChooser(send, "피크라 진단 로그 공유"))
        } catch (_: Exception) {
            copyDiagnosticLog()
        }
    }

    private fun statusRow(
        title: String,
        statusView: TextView,
        buttonText: String,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(TEXT)
        })
        col.addView(statusView)
        row.addView(col)
        row.addView(Button(this).apply {
            text = buttonText
            textSize = 13f
            setOnClickListener { onClick() }
        })
        return row
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, PikraAccessibilityService::class.java).flattenToString()
        val expectedShort = ComponentName(this, PikraAccessibilityService::class.java).flattenToShortString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any {
            it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean = try {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(packageName)
    } catch (_: Exception) {
        false
    }

    private fun refresh() {
        val micOk = hasMicPermission()
        micView.text = if (micOk) "허용됨" else "꺼짐 — 허용이 필요해요"
        micView.setTextColor(if (micOk) OK_COLOR else OFF_COLOR)

        val notifOk = hasNotificationPermission()
        notifView.text = if (notifOk) "허용됨" else "꺼짐 — 알림이 필요해요"
        notifView.setTextColor(if (notifOk) OK_COLOR else OFF_COLOR)

        val accOk = isAccessibilityEnabled()
        accessibilityView.text = if (accOk) "켜짐" else "꺼짐 — 설정에서 피크라를 켜 주세요"
        accessibilityView.setTextColor(if (accOk) OK_COLOR else OFF_COLOR)

        val overlayOk = try {
            Settings.canDrawOverlays(this)
        } catch (_: Exception) {
            false
        }
        overlayView.text = if (overlayOk) "허용됨" else "꺼짐 — 권장(화면 꺼짐·다른 앱 사용 중 바로 열기)"
        overlayView.setTextColor(if (overlayOk) OK_COLOR else OFF_COLOR)

        val batteryOk = isIgnoringBatteryOptimizations()
        batteryView.text = if (batteryOk) "예외 적용됨" else "꺼짐 — 예외 권장"
        batteryView.setTextColor(if (batteryOk) OK_COLOR else OFF_COLOR)

        val listening = PikraState.isListening
        listeningView.text = if (listening) "듣는 중 — '피크라'라고 불러 보세요" else "듣기 꺼짐"
        listeningView.setTextColor(if (listening) OK_COLOR else TEXT)
        listenButton.text = if (listening) "듣기 끄기" else "듣기 시작"

        logView.text = buildLog()
    }

    private fun buildLog(): String {
        val lines = mutableListOf<String>()
        val launchAt = PikraState.lastLaunchAt(this)
        if (launchAt > 0L) {
            val pkg = PikraState.lastLaunchPkg(this)
            lines.add(
                "마지막 피클 통화 열기: ${formatTime(launchAt)}" +
                    if (pkg.isNotBlank()) " ($pkg)" else ""
            )
        }
        val clickAt = PikraState.lastClickAt(this)
        if (clickAt > 0L) {
            val label = PikraState.lastClickText(this)
            lines.add(
                "마지막 자동 클릭: ${formatTime(clickAt)} — " +
                    (if (PikraState.lastClickOk(this)) "성공" else "실패") +
                    if (label.isNotBlank()) " ('$label')" else ""
            )
        }
        val unavailableAt = PikraState.lastUnavailableAt(this)
        if (unavailableAt > 0L) {
            lines.add(
                "마지막 문제: ${formatTime(unavailableAt)} — ${PikraState.lastUnavailableReason(this)}"
            )
        }
        if (lines.isEmpty()) lines.add("아직 호출 기록이 없어요.")
        return lines.joinToString("\n")
    }

    private fun formatTime(epochMs: Long): String =
        SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date(epochMs))

    private fun toggleListening() {
        if (PikraState.isListening) {
            PikraService.stop(this)
            return
        }
        if (!hasMicPermission()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        try {
            PikraService.start(this)
        } catch (e: Exception) {
            PikraNotify.postAlert(this, "피크라를 시작하지 못했어요: ${e.javaClass.simpleName}")
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
        }
    }

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (_: Exception) {
            openAppDetailsSettings()
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Exception) {
            }
        }
    }

    private fun requestBatteryExemption() {
        try {
            if (!isIgnoringBatteryOptimizations()) {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } else {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    companion object {
        private const val REQUEST_MIC = 100
        private const val REQUEST_NOTIF = 101
        private const val RMS_BAR_MAX = 2000
        private val BG = Color.parseColor("#FFF6EC")
        private val BG_CARD = Color.parseColor("#FFFFFF")
        private val TEXT = Color.parseColor("#2B2118")
        private val TEXT_SUB = Color.parseColor("#7A6A5A")
        private val OK_COLOR = Color.parseColor("#2B7A3D")
        private val OFF_COLOR = Color.parseColor("#B23A2E")
    }
}
