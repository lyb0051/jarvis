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
    private lateinit var fullScreenIntentView: TextView
    private lateinit var dndAccessView: TextView
    private lateinit var batteryView: TextView
    private lateinit var logView: TextView
    private lateinit var listenButton: Button
    private lateinit var wakeToneButton: Button
    private lateinit var amplifyButton: Button

    // v0.1.1 실시간 진단 섹션
    private lateinit var diagStatusView: TextView
    private lateinit var diagRmsTextView: TextView
    private lateinit var diagRmsBar: ProgressBar
    private lateinit var diagHeardView: TextView
    private lateinit var diagMatchedView: TextView
    private lateinit var diagEngineView: TextView
    private lateinit var diagSourceView: TextView
    private lateinit var diagAmplifyView: TextView

    // 스마트 안경(HeyCyan) BLE 연결 섹션
    private lateinit var glassesStatusView: TextView
    private lateinit var glassesBatteryView: TextView
    private lateinit var glassesPermView: TextView
    private lateinit var glassesScanMessageView: TextView
    private lateinit var glassesDevicesContainer: LinearLayout
    private lateinit var glassesFindButton: Button
    private lateinit var glassesDisconnectButton: Button
    private lateinit var glassesReconnectButton: Button
    private lateinit var glassesBatteryButton: Button
    private var glassesDevicesSignature: String = ""
    private var pendingBleScanAfterPermission = false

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
        GlassesManager.init(this)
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
        wakeToneButton = Button(this).apply {
            textSize = 13f
            setOnClickListener { toggleWakeTone() }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(6)
            layoutParams = lp
        }
        amplifyButton = Button(this).apply {
            textSize = 13f
            setOnClickListener { toggleWakeAmplify() }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(6)
            layoutParams = lp
        }
        card.addView(listeningView)
        card.addView(listenButton)
        card.addView(wakeToneButton)
        card.addView(amplifyButton)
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
        diagEngineView = diagTextView(12f)
        diagCard.addView(diagEngineView)
        diagSourceView = diagTextView(12f)
        diagCard.addView(diagSourceView)
        diagAmplifyView = diagTextView(12f)
        diagCard.addView(diagAmplifyView)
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

        fullScreenIntentView = statusTextView()
        root.addView(statusRow("전체 화면 알림 (잠금 화면 통화 열기)", fullScreenIntentView, "설정") {
            openFullScreenIntentSettings()
        })
        root.addView(hint("화면이 꺼졌거나 잠겼을 때 화면을 켜고 피클 통화 화면을 띄우는 데 써요. '다른 앱 위에 표시'와 함께 허용해 주세요."))

        dndAccessView = statusTextView()
        root.addView(statusRow("방해 금지 모드 액세스 (알림음 끄기)", dndAccessView, "설정") {
            openDndAccessSettings()
        })
        root.addView(hint("구글 음성인식이 다시 시작될 때 나는 '띠룽' 알림음을 잠깐 음소거하는 데 써요(허용 안 해도 시스템 음량은 따로 음소거를 시도해요)."))

        batteryView = statusTextView()
        root.addView(statusRow("배터리 최적화 예외", batteryView, "설정 열기") {
            requestBatteryExemption()
        })
        root.addView(hint("화면이 꺼져도 계속 듣게 해요"))

        // ---- 스마트 안경(HeyCyan 계열) BLE 연결 ----
        root.addView(sectionTitle("스마트 안경 (HeyCyan)"))
        val glassesCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = rounded(BG_CARD, 18f)
        }
        glassesStatusView = diagTextView(14f)
        glassesCard.addView(glassesStatusView)
        glassesBatteryView = diagTextView(13f)
        glassesCard.addView(glassesBatteryView)
        glassesPermView = diagTextView(12f)
        glassesCard.addView(glassesPermView)

        val gRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        glassesFindButton = Button(this).apply {
            text = "안경 찾기"
            textSize = 13f
            setOnClickListener { onGlassesFindClicked() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        glassesDisconnectButton = Button(this).apply {
            text = "연결 끊기"
            textSize = 13f
            setOnClickListener { GlassesManager.disconnect() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        gRow1.addView(glassesFindButton)
        gRow1.addView(glassesDisconnectButton)
        glassesCard.addView(gRow1)

        val gRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        glassesReconnectButton = Button(this).apply {
            text = "최근 안경 다시 연결"
            textSize = 13f
            setOnClickListener { GlassesManager.reconnectSaved(this@MainActivity) }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        glassesBatteryButton = Button(this).apply {
            text = "배터리 확인"
            textSize = 13f
            setOnClickListener { GlassesManager.requestBattery(this@MainActivity) }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        gRow2.addView(glassesReconnectButton)
        gRow2.addView(glassesBatteryButton)
        glassesCard.addView(gRow2)

        glassesScanMessageView = diagTextView(12f)
        glassesScanMessageView.setTextColor(TEXT_SUB)
        glassesCard.addView(glassesScanMessageView)

        glassesDevicesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        glassesCard.addView(glassesDevicesContainer)
        root.addView(glassesCard)
        root.addView(hint("안경 설명서: 앱에 연결되지 않은 상태가 3분 지속되면 자동으로 꺼져요. 피크라가 BLE로 붙어 있는 동안 안 꺼지는지 확인해 보세요."))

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
        val rawStatus = PikraState.displayEngineStatus()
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
        val engine = PikraState.engineName.takeIf { it.isNotBlank() } ?: "-"
        val rmsLine = if (PikraState.rmsIsDb) {
            String.format(Locale.US, "마이크 소리(dB): %.1f (0~10, 클수록 큼)", rms)
        } else {
            String.format(Locale.US, "마이크 소리(RMS): %.0f (게이트 %.0f)", rms, PikraService.MIC_GATE_RMS)
        }
        return listOf(
            "상태: $status",
            rmsLine,
            "방금 들은 말: $heard",
            "호출어 매칭: $matched",
            "인식 엔진: $engine",
            "마이크 소스: $source",
            amplifyDiagLine()
        )
    }

    /** 화면 꺼짐 호출어 소리 증폭 상태 한 줄 — 설정·현재 화면 상태·최근 경로·게인·입출력 RMS. */
    private fun amplifyDiagLine(): String {
        val enabled = PikraState.isWakeAmplifyEnabled(this)
        val screenOn = try {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        } catch (_: Exception) {
            true
        }
        val mode = PikraState.amplifyMode.takeIf { it.isNotBlank() } ?: "-"
        val gain = if (PikraState.amplifyGain > 0.0) {
            String.format(Locale.US, "%.1f배", PikraState.amplifyGain)
        } else "-"
        val inRms = String.format(Locale.US, "%.0f", PikraState.amplifyInputRms)
        val outRms = String.format(Locale.US, "%.0f", PikraState.amplifyOutputRms)
        val note = PikraState.amplifyNote.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
        return "호출어 증폭: ${if (enabled) "켜짐(화면 꺼짐만)" else "꺼짐"}" +
            " · 화면 ${if (screenOn) "켜짐" else "꺼짐"}" +
            " · 최근 경로: $mode" +
            " · 평균 게인 $gain · 입력RMS $inRms → 출력RMS $outRms$note"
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
        val rmsIsDb = PikraState.rmsIsDb
        if (!rmsIsDb && listening && rms > 0.0 && rms < PikraService.MIC_GATE_RMS) {
            rmsLine += "  — 너무 작아서 묵음 처리됨"
        }
        diagRmsTextView.text = rmsLine
        if (rmsIsDb) {
            // SpeechRecognizer onRmsChanged(dB, 대략 0~10) → 막대 0~100
            diagRmsBar.max = RMS_DB_BAR_MAX
            diagRmsBar.progress = (rms * 10.0).toInt().coerceIn(0, RMS_DB_BAR_MAX)
        } else {
            diagRmsBar.max = RMS_BAR_MAX
            diagRmsBar.progress = rms.toInt().coerceIn(0, RMS_BAR_MAX)
        }

        diagHeardView.text = lines[2]
        diagHeardView.setTextColor(
            if (heardAt > 0L && now - heardAt < 15_000L) TEXT else TEXT_SUB
        )
        diagMatchedView.text = lines[3]
        diagEngineView.text = lines[4]
        diagEngineView.setTextColor(TEXT_SUB)
        diagSourceView.text = lines[5]
        diagSourceView.setTextColor(TEXT_SUB)
        diagAmplifyView.text = lines[6]
        diagAmplifyView.setTextColor(TEXT_SUB)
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
        sb.appendLine("전체 화면 알림: ${if (hasFullScreenIntentPermission()) "허용" else "꺼짐"}")
        sb.appendLine("방해 금지 모드 액세스: ${if (hasDndAccess()) "허용" else "꺼짐"}")
        sb.appendLine("호출 확인음(띵): ${if (PikraState.isWakeToneEnabled(this)) "켜짐" else "꺼짐"}")
        sb.appendLine("호출어 소리 증폭(화면 꺼짐): ${if (PikraState.isWakeAmplifyEnabled(this)) "켜짐" else "꺼짐"}")
        sb.appendLine("배터리 최적화 예외: ${if (isIgnoringBatteryOptimizations()) "적용됨" else "꺼짐"}")
        sb.appendLine("[안경 (HeyCyan BLE)]")
        sb.appendLine("상태: ${GlassesManager.statusText}")
        sb.appendLine(
            "연결: ${GlassesManager.connectionState} · 기기: ${GlassesManager.activeName.ifBlank { "-" }}" +
                " (${GlassesManager.activeMac.ifBlank { "-" }})"
        )
        sb.appendLine("계열: ${GlassesManager.familyText.ifBlank { "-" }} · 서비스: ${GlassesManager.serviceListText.ifBlank { "-" }}")
        val gbp = GlassesManager.batteryPercent
        val gbatt = if (gbp >= 0) {
            "$gbp%" + (if (GlassesManager.batteryCharging) " (충전 중)" else "")
        } else "확인 전"
        sb.appendLine("배터리: $gbatt · 원문: ${GlassesManager.batteryRawHex.ifBlank { "-" }}")
        sb.appendLine("마지막 notify: ${GlassesManager.lastNotifyHex.ifBlank { "-" }} (${GlassesManager.lastNotifyAt})")
        val gbtnAt = GlassesManager.lastButtonAt
        sb.appendLine(
            "마지막 안경 버튼: " + (if (gbtnAt > 0L) "${formatTime(gbtnAt)} (0x59: ${GlassesManager.lastButtonHex.take(80)})" else "아직 없음")
        )
        sb.appendLine("블루투스 권한: ${if (GlassesManager.hasBlePermissions(this)) "허용" else "꺼짐"}")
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

        val fsiOk = hasFullScreenIntentPermission()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            fullScreenIntentView.text = if (fsiOk) "허용됨" else "꺼짐 — 잠금 화면에서 통화 화면을 띄우려면 필요"
        } else {
            fullScreenIntentView.text = "허용됨 (설치 시 기본)"
        }
        fullScreenIntentView.setTextColor(if (fsiOk) OK_COLOR else OFF_COLOR)

        val dndOk = hasDndAccess()
        dndAccessView.text = if (dndOk) "허용됨" else "꺼짐 — 선택(알림음까지 조용히)"
        dndAccessView.setTextColor(if (dndOk) OK_COLOR else OFF_COLOR)

        val wakeToneOn = PikraState.isWakeToneEnabled(this)
        wakeToneButton.text = if (wakeToneOn) "호출 확인음(띵): 켜짐 — 누르면 끄기" else "호출 확인음(띵): 꺼짐 — 누르면 켜기"
        val amplifyOn = PikraState.isWakeAmplifyEnabled(this)
        amplifyButton.text = if (amplifyOn) {
            "화면 꺼짐 호출어 증폭: 켜짐 — 누르면 끄기"
        } else {
            "화면 꺼짐 호출어 증폭: 꺼짐 — 누르면 켜기"
        }

        val batteryOk = isIgnoringBatteryOptimizations()
        batteryView.text = if (batteryOk) "예외 적용됨" else "꺼짐 — 예외 권장"
        batteryView.setTextColor(if (batteryOk) OK_COLOR else OFF_COLOR)

        val listening = PikraState.isListening
        listeningView.text = if (listening) "듣는 중 — '피크라'라고 불러 보세요" else "듣기 꺼짐"
        listeningView.setTextColor(if (listening) OK_COLOR else TEXT)
        listenButton.text = if (listening) "듣기 끄기" else "듣기 시작"

        logView.text = buildLog()
        refreshGlasses()
    }

    // ---------------- 스마트 안경(HeyCyan BLE) UI ----------------

    private fun onGlassesFindClicked() {
        if (GlassesManager.scanning) {
            GlassesManager.stopScan()
            refreshGlasses()
            return
        }
        if (!GlassesManager.hasBlePermissions(this)) {
            pendingBleScanAfterPermission = true
            requestPermissions(GlassesManager.requiredBlePermissions(), REQUEST_BLE)
            return
        }
        if (!GlassesManager.isBluetoothEnabled()) {
            Toast.makeText(this, "Bluetooth를 먼저 켜 주세요", Toast.LENGTH_SHORT).show()
            try {
                startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) {
            }
            return
        }
        GlassesManager.startScan(this)
        refreshGlasses()
    }

    private fun onGlassesDeviceConnectClicked(mac: String, name: String) {
        if (!GlassesManager.hasBlePermissions(this)) {
            pendingBleScanAfterPermission = true
            requestPermissions(GlassesManager.requiredBlePermissions(), REQUEST_BLE)
            return
        }
        // 안경 연결은 PikraService(포그라운드 서비스) 수명 동안 유지되므로, 꺼져 있으면 서비스를 켠다.
        if (!PikraState.isListening) {
            try {
                PikraService.start(this)
            } catch (_: Exception) {
            }
        }
        GlassesManager.connect(this, mac, name)
        refreshGlasses()
    }

    private fun refreshGlasses() {
        if (!::glassesStatusView.isInitialized) return
        val permOk = GlassesManager.hasBlePermissions(this)
        val btOn = GlassesManager.isBluetoothEnabled()
        val connected = GlassesManager.connectionState == "connected"

        glassesStatusView.text = "상태: ${GlassesManager.statusText}"
        glassesStatusView.setTextColor(if (connected) OK_COLOR else TEXT)

        val bp = GlassesManager.batteryPercent
        glassesBatteryView.text = when {
            bp >= 0 -> "배터리: $bp%" + (if (GlassesManager.batteryCharging) " (충전 중)" else "")
            connected && GlassesManager.batteryRawHex.isNotBlank() -> "배터리: 응답 원문 ${GlassesManager.batteryRawHex}"
            connected -> "배터리: 아직 확인 전"
            else -> "배터리: —"
        }
        glassesBatteryView.setTextColor(if (bp >= 0) TEXT else TEXT_SUB)

        glassesPermView.text = when {
            !GlassesManager.isSupported() -> "이 기기는 Bluetooth LE를 지원하지 않아요"
            !permOk -> "블루투스 권한이 필요해요 — '안경 찾기'를 누르면 권한을 요청해요"
            !btOn -> "Bluetooth가 꺼져 있어요"
            else -> "블루투스 권한: 허용됨 · 기기: ${GlassesManager.activeMac.ifBlank { "연결 전" }}"
        }
        glassesPermView.setTextColor(if (permOk && btOn) OK_COLOR else OFF_COLOR)

        glassesScanMessageView.text = GlassesManager.scanMessage
        glassesFindButton.text = if (GlassesManager.scanning) "찾는 중… (누르면 중지)" else "안경 찾기 (10초)"
        glassesDisconnectButton.isEnabled = connected || GlassesManager.connectionState == "connecting" || GlassesManager.autoConnect
        glassesReconnectButton.isEnabled = GlassesManager.savedMac.isNotBlank() && !connected
        glassesBatteryButton.isEnabled = connected

        val devices = GlassesManager.snapshotDevices()
        val sig = devices.joinToString("|") { "${it.mac}:${it.name}:${it.rssi / 10}" }
        if (sig != glassesDevicesSignature) {
            glassesDevicesSignature = sig
            glassesDevicesContainer.removeAllViews()
            for (d in devices.take(25)) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                val label = StringBuilder()
                label.append(if (d.name.isNotBlank()) d.name else "(이름 없음)")
                if (d.heycyanAdvertised) label.append(" · HeyCyan 광고")
                label.append("\n${d.mac} · ${d.rssi} dBm")
                row.addView(TextView(this).apply {
                    text = label.toString()
                    textSize = 12f
                    setTextColor(TEXT)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(Button(this).apply {
                    text = "연결"
                    textSize = 12f
                    setOnClickListener { onGlassesDeviceConnectClicked(d.mac, d.name) }
                })
                glassesDevicesContainer.addView(row)
            }
        }
    }

    private fun buildLog(): String {
        val lines = mutableListOf<String>()
        val kgStatus = PikraState.lastKeyguardStatus
        if (kgStatus.isNotBlank()) {
            lines.add("최근 잠금 상태: $kgStatus")
        }
        val buttonAt = GlassesManager.lastButtonAt
        if (buttonAt > 0L) {
            lines.add("마지막 안경 버튼: ${formatTime(buttonAt)} — 피클 통화 열기")
        }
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

    private fun hasFullScreenIntentPermission(): Boolean = PikraNotify.canUseFullScreenIntent(this)

    private fun hasDndAccess(): Boolean = try {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.isNotificationPolicyAccessGranted
    } catch (_: Exception) {
        false
    }

    private fun openFullScreenIntentSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:$packageName")
                    )
                )
            } else {
                openNotificationSettings()
            }
        } catch (_: Exception) {
            openNotificationSettings()
        }
    }

    private fun openDndAccessSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        } catch (_: Exception) {
            openNotificationSettings()
        }
    }

    private fun toggleWakeTone() {
        val next = !PikraState.isWakeToneEnabled(this)
        PikraState.setWakeToneEnabled(this, next)
        Toast.makeText(
            this,
            if (next) "호출 확인음(띵)을 켰어요" else "호출 확인음(띵)을 껐어요",
            Toast.LENGTH_SHORT
        ).show()
        refresh()
    }

    private fun toggleWakeAmplify() {
        val next = !PikraState.isWakeAmplifyEnabled(this)
        PikraState.setWakeAmplifyEnabled(this, next)
        Toast.makeText(
            this,
            if (next) "화면 꺼짐 호출어 증폭을 켰어요 (다음 인식부터 적용)"
            else "화면 꺼짐 호출어 증폭을 껐어요 (기본 마이크 경로)",
            Toast.LENGTH_SHORT
        ).show()
        refresh()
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
        if (requestCode == REQUEST_BLE) {
            val wantScan = pendingBleScanAfterPermission
            pendingBleScanAfterPermission = false
            if (GlassesManager.hasBlePermissions(this)) {
                if (wantScan) GlassesManager.startScan(this)
            } else {
                Toast.makeText(this, "블루투스 권한이 없으면 안경을 찾을 수 없어요", Toast.LENGTH_SHORT).show()
            }
        }
        refresh()
    }

    companion object {
        private const val REQUEST_MIC = 100
        private const val REQUEST_NOTIF = 101
        private const val REQUEST_BLE = 102
        private const val RMS_BAR_MAX = 2000
        private const val RMS_DB_BAR_MAX = 100
        private val BG = Color.parseColor("#FFF6EC")
        private val BG_CARD = Color.parseColor("#FFFFFF")
        private val TEXT = Color.parseColor("#2B2118")
        private val TEXT_SUB = Color.parseColor("#7A6A5A")
        private val OK_COLOR = Color.parseColor("#2B7A3D")
        private val OFF_COLOR = Color.parseColor("#B23A2E")
    }
}
