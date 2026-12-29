package com.jarvis.pikra

import android.graphics.Typeface
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/** 홈 탭 — 지금 상태(듣는 중/대기), 큰 상태 카드, 말로 시키기 안내, 권한 카드 목록, 실시간 진단. */
class HomeTab(private val activity: MainActivity) : PikraTab {

    private val ui = activity.ui
    private lateinit var statusBadge: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var listenButton: TextView
    private lateinit var diagStatus: TextView
    private lateinit var diagRms: TextView
    private lateinit var rmsBar: ProgressBar
    private lateinit var diagHeard: TextView
    private lateinit var diagMatched: TextView
    private lateinit var diagEngine: TextView
    private lateinit var diagAmplify: TextView
    private lateinit var diagInterlock: TextView
    private lateinit var recordsView: TextView
    private lateinit var micRow: View
    private lateinit var notifRow: View
    private lateinit var accessRow: View
    private lateinit var lockRow: View
    private lateinit var batteryRow: View
    private lateinit var smsRow: View

    override val view: View by lazy { build() }

    private fun build(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
            setPadding(ui.dp(20), ui.dp(28), ui.dp(20), ui.dp(28))
        }

        content.addView(ui.screenTitle("홈"))
        content.addView(ui.screenSubtitle("'피크라'라고 부르면 피클 통화를 바로 시작해요"))

        // ---- 큰 상태 카드 ----
        val statusCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20))
            background = ui.rounded(ui.primaryWeak, 22f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ui.dp(20) }
        }
        statusBadge = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, 0, 0, ui.dp(8))
        }
        statusTitle = TextView(activity).apply {
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ui.textColor)
        }
        statusDetail = TextView(activity).apply {
            textSize = 14f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(8), 0, ui.dp(16))
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        listenButton = ui.primaryButton("듣기 시작") { activity.toggleListening() }
        statusCard.addView(statusBadge)
        statusCard.addView(statusTitle)
        statusCard.addView(statusDetail)
        statusCard.addView(listenButton)
        content.addView(statusCard)

        // ---- 말로 시키기 ----
        content.addView(ui.sectionLabel("말로 시키기"))
        val voiceCard = ui.card()
        voiceCard.addView(ui.body("동영상 찍어 · 영상 찍어 · 녹화 시작", 17f).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        voiceCard.addView(ui.hint("말로 '동영상 찍어'라고 하면 안경이 찍어요 (안경 연결 필요)"))
        voiceCard.addView(ui.hint("'사진 찍어'는 사진, '그만'·'녹화 그만'은 녹화를 멈춰요"))
        voiceCard.addView(ui.hint("피클 통화 중에는 피클 채팅에 pikra:photo · pikra:video-start · pikra:video-stop 을 보내면 안경이 찍어요"))
        content.addView(voiceCard)

        // ---- 상태(권한) ----
        content.addView(ui.sectionLabel("상태"))
        val stateCard = ui.card(padV = 8)
        micRow = ui.listRow("마이크", INIT, actionLabel = "설정") {
            if (PikraPerms.hasMic(activity)) PikraPerms.openAppDetails(activity) else activity.requestMicPermission()
        }
        stateCard.addView(micRow)
        stateCard.addView(ui.divider())
        notifRow = ui.listRow("알림", INIT, actionLabel = "설정") {
            if (PikraPerms.hasNotification(activity)) PikraPerms.openNotificationSettings(activity)
            else activity.requestNotificationPermission()
        }
        stateCard.addView(notifRow)
        stateCard.addView(ui.divider())
        accessRow = ui.listRow("접근성 서비스 (통화 시작 버튼 자동 클릭)", INIT, actionLabel = "설정") {
            PikraPerms.openAccessibilitySettings(activity)
        }
        stateCard.addView(accessRow)
        stateCard.addView(ui.divider())
        lockRow = ui.listRow("잠금 화면 · 전체 화면 알림", INIT, actionLabel = "설정") {
            PikraPerms.openFullScreenIntentSettings(activity)
        }
        stateCard.addView(lockRow)
        stateCard.addView(ui.divider())
        batteryRow = ui.listRow("배터리 최적화 예외", INIT, actionLabel = "설정") {
            PikraPerms.requestBatteryExemption(activity)
        }
        stateCard.addView(batteryRow)
        stateCard.addView(ui.divider())
        smsRow = ui.listRow("문자 보내기 (채팅 신호)", INIT, actionLabel = "설정") {
            if (PikraPerms.hasSms(activity)) PikraPerms.openAppDetails(activity)
            else activity.requestSmsPermission()
        }
        stateCard.addView(smsRow)
        content.addView(stateCard)

        // ---- 진단 ----
        content.addView(ui.sectionLabel("진단 (실시간)"))
        val diagCard = ui.card()
        diagStatus = diagText(16f, ui.textColor)
        diagRms = diagText(13f, ui.textColor)
        rmsBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = RMS_DB_BAR_MAX
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(8)).apply {
                topMargin = ui.dp(4)
                bottomMargin = ui.dp(8)
            }
        }
        diagHeard = diagText(14f, ui.textColor)
        diagMatched = diagText(13f, ui.textColor)
        diagEngine = diagText(12f, ui.sub)
        diagAmplify = diagText(12f, ui.sub)
        diagInterlock = diagText(12f, ui.sub)
        diagCard.addView(diagStatus)
        diagCard.addView(diagRms)
        diagCard.addView(rmsBar)
        diagCard.addView(diagHeard)
        diagCard.addView(diagMatched)
        diagCard.addView(diagEngine)
        diagCard.addView(diagAmplify)
        diagCard.addView(diagInterlock)
        val logButtons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ui.dp(14), 0, 0)
        }
        logButtons.addView(ui.secondaryButton("진단 로그 복사") { PikraDiag.copy(activity) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        logButtons.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(8), 1) })
        logButtons.addView(ui.secondaryButton("공유") { PikraDiag.share(activity) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        diagCard.addView(logButtons)
        content.addView(diagCard)

        // ---- 최근 기록 ----
        content.addView(ui.sectionLabel("최근 기록"))
        val recordsCard = ui.card()
        recordsView = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setLineSpacing(ui.dp(4).toFloat(), 1f)
        }
        recordsCard.addView(recordsView)
        content.addView(recordsCard)

        content.addView(ui.spacer(24))

        return ScrollView(activity).apply {
            setBackgroundColor(ui.bg)
            isFillViewport = true
            addView(content)
        }
    }

    private fun diagText(size: Float, color: Int): TextView = TextView(activity).apply {
        textSize = size
        setTextColor(color)
        setPadding(0, ui.dp(1), 0, ui.dp(1))
    }

    override fun refresh() {
        if (!::statusTitle.isInitialized) return
        val listening = PikraState.isListening
        val standby = PikraState.isPowerSaveStandby
        val status = PikraState.displayEngineStatus()
        statusBadge.text = when {
            listening -> "● 듣는 중"
            standby -> "● 절전 대기"
            else -> "● 대기 중"
        }
        statusBadge.setTextColor(if (listening || standby) ui.primary else ui.sub)
        statusTitle.text = when {
            listening -> "피크라가 듣고 있어요"
            standby -> "절전 대기 중이에요"
            else -> "듣기가 꺼져 있어요"
        }
        val gbp = GlassesManager.batteryPercent
        val glassesLine = when {
            GlassesManager.connectionState == "connected" -> "안경 연결됨" + (if (gbp >= 0) " · 배터리 $gbp%" else "")
            else -> "안경 연결 안 됨"
        }
        statusDetail.text = "$status\n$glassesLine"
        listenButton.text = if (listening) "듣기 끄기" else "듣기 시작"

        setRow(micRow, "마이크", if (PikraPerms.hasMic(activity)) "허용됨" else "꺼짐 — 허용이 필요해요", PikraPerms.hasMic(activity), "설정")
        setRow(notifRow, "알림", if (PikraPerms.hasNotification(activity)) "허용됨" else "꺼짐 — 알림이 필요해요", PikraPerms.hasNotification(activity), "설정")
        setRow(accessRow, "접근성 서비스 (통화 시작 버튼 자동 클릭)", if (PikraPerms.isAccessibilityEnabled(activity)) "켜짐" else "꺼짐 — 설정에서 피크라를 켜 주세요", PikraPerms.isAccessibilityEnabled(activity), "설정")
        setRow(lockRow, "잠금 화면 · 전체 화면 알림", if (PikraPerms.hasFullScreenIntent(activity)) "허용됨" else "꺼짐 — 잠금 화면 통화에 필요", PikraPerms.hasFullScreenIntent(activity), "설정")
        setRow(batteryRow, "배터리 최적화 예외", if (PikraPerms.isIgnoringBatteryOptimizations(activity)) "적용됨" else "꺼짐 — 예외 권장", PikraPerms.isIgnoringBatteryOptimizations(activity), "설정")
        setRow(smsRow, "문자 보내기 (채팅 신호)", if (PikraPerms.hasSms(activity)) "허용됨" else "꺼짐 — 문자 신호에 필요", PikraPerms.hasSms(activity), "설정")

        val lines = PikraDiag.stateLines(activity)
        diagStatus.text = lines[0]
        diagRms.text = lines[1]
        diagHeard.text = lines[2]
        diagMatched.text = lines[3]
        diagEngine.text = lines[4] + " · " + lines[5]
        diagAmplify.text = lines[6]
        diagInterlock.text = lines[7]
        val rms = PikraState.lastRms
        if (PikraState.rmsIsDb) {
            rmsBar.max = RMS_DB_BAR_MAX
            rmsBar.progress = (rms * 10.0).toInt().coerceIn(0, RMS_DB_BAR_MAX)
        } else {
            rmsBar.max = RMS_RMS_BAR_MAX
            rmsBar.progress = rms.toInt().coerceIn(0, RMS_RMS_BAR_MAX)
        }
        recordsView.text = PikraDiag.recentRecords(activity)
    }

    /** 카드 안 한 줄의 값·색을 갱신한다(행을 다시 만들지 않는다). */
    private fun setRow(row: View, title: String, value: String, ok: Boolean, action: String) {
        val col = (row as? LinearLayout)?.getChildAt(0) as? LinearLayout ?: return
        val valueView = col.getChildAt(1) as? TextView ?: return
        valueView.text = value
        valueView.setTextColor(if (ok) ui.ok else ui.warn)
    }

    companion object {
        private const val INIT = "확인 중…"
        private const val RMS_DB_BAR_MAX = 100
        private const val RMS_RMS_BAR_MAX = 2000
    }
}
