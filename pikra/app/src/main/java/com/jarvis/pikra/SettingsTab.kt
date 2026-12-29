package com.jarvis.pikra

import android.graphics.Typeface
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/** 설정 탭 — 권한·잠금 화면·배터리·호출음·증폭·문자·진단 로그·앱 정보를 토스식 섹션 목록으로. */
class SettingsTab(private val activity: MainActivity) : PikraTab {

    private val ui = activity.ui
    private lateinit var wakeToneRow: LinearLayout
    private lateinit var beepMuteRow: LinearLayout
    private lateinit var alwaysOfflineRow: LinearLayout
    private lateinit var amplifyRow: LinearLayout
    private lateinit var glassesButtonRow: LinearLayout
    private lateinit var powerSaveRow: LinearLayout
    private lateinit var glassesDeleteRow: LinearLayout
    private lateinit var autoSyncRow: LinearLayout
    private lateinit var engineAutoRow: LinearLayout
    private lateinit var engineVoskRow: LinearLayout
    private lateinit var micAutoRow: LinearLayout
    private lateinit var micBuiltinRow: LinearLayout
    private lateinit var sensSensitiveRow: LinearLayout
    private lateinit var sensSaveRow: LinearLayout
    private lateinit var geminiKeyInput: EditText
    private lateinit var geminiKeyStatus: TextView
    private var geminiStatusMessage: String? = null
    private var geminiStatusOk: Boolean = false
    private var geminiTestInFlight: Boolean = false
    private lateinit var versionView: TextView
    private lateinit var soundVolumeTitle: TextView
    private lateinit var soundVolumeSeek: SeekBar

    override val view: View by lazy { build() }

    private fun build(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
            setPadding(ui.dp(20), ui.dp(28), ui.dp(20), ui.dp(28))
        }
        content.addView(ui.screenTitle("설정"))
        content.addView(ui.screenSubtitle("권한과 알림, 진단 도구"))

        // ---- 잠금 화면·알림 ----
        content.addView(ui.sectionLabel("잠금 화면 · 알림"))
        val lockCard = ui.card(padV = 6)
        addRow(lockCard, "전체 화면 알림", { PikraPerms.hasFullScreenIntent(activity) }, "허용됨", "꺼짐 — 잠금 화면 통화에 필요") {
            PikraPerms.openFullScreenIntentSettings(activity)
        }
        lockCard.addView(ui.divider())
        addRow(lockCard, "다른 앱 위에 표시", { PikraPerms.canDrawOverlays(activity) }, "허용됨", "꺼짐 — 화면 꺼짐·다른 앱 사용 중 바로 열기") {
            PikraPerms.openOverlaySettings(activity)
        }
        lockCard.addView(ui.divider())
        addRow(lockCard, "방해 금지 모드 액세스", { PikraPerms.hasDndAccess(activity) }, "허용됨", "꺼짐 — 선택(알림음까지 조용히)") {
            PikraPerms.openDndAccessSettings(activity)
        }
        lockCard.addView(ui.divider())
        addRow(lockCard, "배터리 최적화 예외", { PikraPerms.isIgnoringBatteryOptimizations(activity) }, "적용됨", "꺼짐 — 화면 꺼져도 계속 듣기") {
            PikraPerms.requestBatteryExemption(activity)
        }
        content.addView(lockCard)

        // ---- 권한 ----
        content.addView(ui.sectionLabel("권한"))
        val permCard = ui.card(padV = 6)
        addRow(permCard, "마이크", { PikraPerms.hasMic(activity) }, "허용됨", "꺼짐 — 허용이 필요해요") {
            if (PikraPerms.hasMic(activity)) PikraPerms.openAppDetails(activity) else activity.requestMicPermission()
        }
        permCard.addView(ui.divider())
        addRow(permCard, "알림", { PikraPerms.hasNotification(activity) }, "허용됨", "꺼짐 — 알림이 필요해요") {
            if (PikraPerms.hasNotification(activity)) PikraPerms.openNotificationSettings(activity)
            else activity.requestNotificationPermission()
        }
        permCard.addView(ui.divider())
        addRow(permCard, "접근성 서비스 (자동 클릭·채팅 신호)", { PikraPerms.isAccessibilityEnabled(activity) }, "켜짐", "꺼짐 — 설정에서 피크라를 켜 주세요") {
            PikraPerms.openAccessibilitySettings(activity)
        }
        permCard.addView(ui.divider())
        addRow(permCard, "문자 보내기 (SMS)", { PikraPerms.hasSms(activity) }, "허용됨", "꺼짐 — 문자 신호에 필요") {
            if (PikraPerms.hasSms(activity)) PikraPerms.openAppDetails(activity) else activity.requestSmsPermission()
        }
        permCard.addView(ui.divider())
        addRow(permCard, "안경 Wi-Fi (근처 Wi-Fi 기기)", { PikraPerms.hasWifiPermissions(activity) }, "허용됨", "꺼짐 — 안경 사진 가져오기에 필요") {
            activity.requestWifiPermissions()
        }
        permCard.addView(ui.divider())
        addRow(permCard, "블루투스", { GlassesManager.hasBlePermissions(activity) }, "허용됨", "꺼짐 — 안경 연결에 필요") {
            activity.requestBlePermissions { activity.toast("블루투스 권한을 허용했어요") }
        }
        content.addView(permCard)

        // ---- 안경 ----
        content.addView(ui.sectionLabel("안경"))
        val glassesCard = ui.card(padV = 6)
        glassesButtonRow = toggleRow(
            "안경 버튼으로 통화 열기",
            "켜면 안경 뒤쪽 버튼(0x59 신호)으로 피클 통화를 열어요 · 끄면 안경이 스스로 보내는 신호로는 통화가 열리지 않아요(통화 중 버튼으로 끊기는 건 그대로) · 아래 '절전 대기'가 켜져 있으면 절전 대기 중에는 이 설정과 상관없이 0x59로 통화가 열려요"
        ) {
            val next = !PikraState.isGlassesButtonCallEnabled(activity)
            PikraState.setGlassesButtonCallEnabled(activity, next)
            activity.toast(
                if (next) "안경 버튼으로 통화 열기를 켰어요 (0x59로도 통화가 열려요)"
                else "안경 버튼으로 통화 열기를 껐어요 (안경 신호로 통화가 열리지 않아요)"
            )
            refresh()
        }
        glassesCard.addView(glassesButtonRow)
        glassesCard.addView(ui.divider())
        powerSaveRow = toggleRow(
            "절전 대기 (안경 버튼으로만 부르기)",
            "통화가 끝나고 10초 뒤 폰 마이크를 끄고, 안경 버튼·'헤이사이언'으로 다시 걸어요. 폰 마이크가 꺼져 있어 배터리를 아껴요 · 절전 대기 중에는 위 '안경 버튼으로 통화 열기' 설정과 상관없이 안경 신호로 통화가 열려요 · 끄면 예전처럼 듣기를 끄면 안경도 끊겨요 (기본 켜짐)"
        ) {
            val next = !PikraState.isPowerSaveStandbyEnabled(activity)
            PikraState.setPowerSaveStandbyEnabled(activity, next)
            activity.toast(
                if (next) "절전 대기를 켰어요 (통화 종료 10초 뒤 마이크를 끄고 안경으로 불러요)"
                else "절전 대기를 껐어요 (듣기를 끄면 안경도 끊기는 예전 동작)"
            )
            if (PikraState.isListening || PikraState.isPowerSaveStandby) PikraService.reapplyPath(activity)
            refresh()
        }
        glassesCard.addView(powerSaveRow)
        glassesCard.addView(ui.divider())
        glassesDeleteRow = toggleRow(
            "가져온 뒤 안경에서 삭제",
            "폰에 저장이 확인된 사진·동영상만 안경에서 지워요 · 실패한 파일은 절대 지우지 않아요 (기본 켜짐)"
        ) {
            val next = !PikraState.isDeleteAfterDownloadEnabled(activity)
            PikraState.setDeleteAfterDownloadEnabled(activity, next)
            activity.toast(
                if (next) "가져온 뒤 안경에서 삭제를 켰어요 (저장 성공한 파일만)"
                else "가져온 뒤 안경에서 삭제를 껐어요"
            )
            refresh()
        }
        glassesCard.addView(glassesDeleteRow)
        glassesCard.addView(ui.divider())
        autoSyncRow = toggleRow(
            "매일 자동 가져오기 (날짜 변경 시)",
            "날짜가 바뀌거나 안경이 다시 연결될 때·Wi-Fi가 켜질 때 그날 안경에서 찍은 사진·영상을 전부 폰 갤러리로 자동으로 옮겨요 · '가져온 뒤 안경에서 삭제' 설정을 그대로 따라요"
        ) {
            val next = !PikraState.isAutoSyncEnabled(activity)
            PikraState.setAutoSyncEnabled(activity, next)
            activity.toast(
                if (next) "매일 자동 가져오기를 켰어요 (날짜가 바뀌면 자동으로 가져와요)"
                else "매일 자동 가져오기를 껐어요"
            )
            if (next) {
                PikraState.setAutoSyncPending(activity, true)
                PikraAutoSync.maybeRun(activity, "설정 켜짐")
            }
            refresh()
        }
        glassesCard.addView(autoSyncRow)
        content.addView(glassesCard)

        // ---- 음성 인식 (호출어) ----
        content.addView(ui.sectionLabel("음성 인식 (호출어)"))

        val engineCard = ui.card(padV = 6)
        engineAutoRow = choiceRow(
            "자동 (Gemini Live → 오프라인)",
            "Gemini API 키가 있으면 무료 Gemini Transcribe Live 1로, 키가 없거나 오프라인이면 오프라인 Vosk로 들어요 (기본)"
        ) { selectEngine(PikraState.WAKE_ENGINE_AUTO) }
        engineCard.addView(engineAutoRow)
        engineCard.addView(ui.divider())
        engineVoskRow = choiceRow(
            "오프라인(Vosk)만",
            "인터넷을 쓰지 않고 폰 안의 오프라인 Vosk로만 들어요"
        ) { selectEngine(PikraState.WAKE_ENGINE_VOSK) }
        engineCard.addView(engineVoskRow)
        content.addView(engineCard)

        // ---- 호출어 마이크 (기본: 자동 / 필요할 때만 폰 내장 고정) ----
        val micCard = ui.card(padV = 6)
        micAutoRow = choiceRow(
            "호출어 마이크: 자동 (기본)",
            "안드로이드가 고르는 마이크로 들어요 · 폰이 떨어져 있어도 안경 마이크로 들을 수 있어요"
        ) { selectMic(PikraState.WAKE_MIC_AUTO) }
        micCard.addView(micAutoRow)
        micCard.addView(ui.divider())
        micBuiltinRow = choiceRow(
            "호출어 마이크: 폰 내장 고정",
            "항상 폰 내장 마이크로만 들어요 · 통화 뒤 안경 블루투스와 부딪혀 '위응' 소리가 날 때만 켜세요 (폰이 5m쯤 떨어져 있으면 잘 안 들려요)"
        ) { selectMic(PikraState.WAKE_MIC_BUILTIN) }
        micCard.addView(micBuiltinRow)
        content.addView(micCard)

        // ---- 호출어 민감도 (기본: 민감 = 2026-12-26 2배 상향값 유지 / 절약 = 이전 게이트 40) ----
        val sensCard = ui.card(padV = 6)
        sensSensitiveRow = choiceRow(
            "호출어 민감도: 민감 (기본 · RMS 게이트 22)",
            "잠금 화면·작은 목소리도 잘 들어요 (2026-12-26 2배 상향한 기본값). Gemini 서버 전송이 좀 더 자주 일어나요"
        ) { selectSensitivity(PikraState.WAKE_SENS_SENSITIVE) }
        sensCard.addView(sensSensitiveRow)
        sensCard.addView(ui.divider())
        sensSaveRow = choiceRow(
            "호출어 민감도: 절약 (RMS 게이트 40)",
            "조용한 소리는 거의 보내지 않아 배터리·데이터를 아껴요 — 대신 작은 목소리의 호출어는 덜 잡혀요"
        ) { selectSensitivity(PikraState.WAKE_SENS_SAVE) }
        sensCard.addView(sensSaveRow)
        content.addView(sensCard)

        val geminiCard = ui.card()
        geminiCard.addView(ui.body("Gemini API 키", 16f).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        geminiCard.addView(ui.body("Google AI Studio에서 무료로 발급받은 Gemini API 키를 붙여넣어 주세요. 키는 이 폰 안에만 저장돼요.", 13f).apply {
            setTextColor(ui.sub)
            setPadding(0, ui.dp(4), 0, ui.dp(10))
        })
        geminiKeyInput = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            setSingleLine(true)
            textSize = 15f
            setTextColor(ui.textColor)
            setHintTextColor(ui.sub)
            hint = if (PikraState.hasGeminiApiKey(activity)) "저장됨 · 바꾸려면 새 키를 붙여넣으세요" else "Gemini API 키 붙여넣기"
            background = ui.rounded(ui.surface, 12f, ui.line, 1f)
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        }
        geminiCard.addView(geminiKeyInput)
        val geminiBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ui.dp(10) }
        }
        geminiBtnRow.addView(smallBtn("저장") { saveGeminiKey() })
        geminiBtnRow.addView(smallBtn("연결 테스트") { testGeminiKey() })
        geminiBtnRow.addView(smallBtn("지우기") { clearGeminiKey() })
        geminiCard.addView(geminiBtnRow)
        geminiKeyStatus = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(10), 0, 0)
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        geminiCard.addView(geminiKeyStatus)
        content.addView(geminiCard)
        content.addView(
            ui.hint(
                "키를 넣으면 무료 Gemini Transcribe Live 1로 더 정확하게 들어요(일일 횟수 제한 없음). " +
                    "무료 티어 오디오는 구글 제품 개선에 쓰일 수 있고, 키는 이 폰에만 저장돼요."
            )
        )

        // ---- 소리 ----
        content.addView(ui.sectionLabel("소리"))
        val soundCard = ui.card(padV = 6)
        wakeToneRow = toggleRow("호출 확인음(띵)", "호출어를 들었을 때 짧은 소리") {
            val next = !PikraState.isWakeToneEnabled(activity)
            PikraState.setWakeToneEnabled(activity, next)
            activity.toast(if (next) "호출 확인음을 켰어요" else "호출 확인음을 껐어요")
            refresh()
        }
        soundCard.addView(wakeToneRow)
        soundCard.addView(ui.divider())
        beepMuteRow = toggleRow(
            "시스템 효과음(띠룽) 억제",
            "켜면 듣는 동안 시스템·알림 효과음만 조용히 해요 · 미디어/블루투스 볼륨은 건드리지 않아요"
        ) {
            val next = !PikraState.isMuteRecognizerBeepEnabled(activity)
            PikraState.setMuteRecognizerBeepEnabled(activity, next)
            activity.toast(
                if (next) "효과음 억제를 켰어요 (듣는 동안 시스템·알림 효과음만 조용히)"
                else "효과음 억제를 껐어요 (볼륨을 건드리지 않아요)"
            )
            refresh()
        }
        soundCard.addView(beepMuteRow)
        soundCard.addView(ui.divider())
        alwaysOfflineRow = toggleRow(
            "상시 오프라인 호출어 대기 (띠롱 없음)",
            "켜면 화면 켜짐·꺼짐 모두 구글 인식 없이 오프라인 Vosk로 '피크라' 호출어와 '사진 찍어'·'동영상 찍어' 같은 안경 음성 명령을 감시해요 · 재시작 없음, 초록 마이크 깜빡임·띠롱 없음"
        ) {
            val next = !PikraState.isAlwaysOfflineWakeEnabled(activity)
            PikraState.setAlwaysOfflineWakeEnabled(activity, next)
            activity.toast(
                if (next) "상시 오프라인 대기를 켰어요 (화면 켜짐·꺼짐 모두 Vosk로 호출어·음성 명령 감시)"
                else "상시 오프라인 대기를 껐어요 (화면 켜짐엔 구글 음성인식으로 들어요)"
            )
            PikraService.reapplyPath(activity)
            refresh()
        }
        soundCard.addView(alwaysOfflineRow)
        soundCard.addView(ui.divider())
        amplifyRow = toggleRow(
            "화면 꺼짐 호출어 증폭",
            "상시 오프라인 대기를 끈 상태에서, 화면이 꺼져 있을 때만 작은 소리도 키워 오프라인 Vosk로 호출어를 감지해요(구글 인식 대신)"
        ) {
            val next = !PikraState.isWakeAmplifyEnabled(activity)
            PikraState.setWakeAmplifyEnabled(activity, next)
            activity.toast(
                if (next) "화면 꺼짐 호출어 증폭을 켰어요 (화면 꺼짐·잠금 시 오프라인 감지)"
                else "화면 꺼짐 호출어 증폭을 껐어요 (화면 꺼짐에도 구글 인식으로 들어요)"
            )
            PikraService.reapplyPath(activity)
            refresh()
        }
        soundCard.addView(amplifyRow)
        soundCard.addView(ui.divider())
        // ---- 피크라 소리 크기 (통역 출력·차임·호출 확인음에 같은 비율로 적용) ----
        soundVolumeTitle = TextView(activity).apply {
            text = "피크라 소리 크기 · ${PikraState.getPikraSoundVolumePercent(activity)}%"
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ui.textColor)
        }
        val soundVolumeHint = ui.body("통역 출력·종료 차임·호출 확인음에 모두 같은 비율로 적용해요 (100% = 원래 크기, 0% = 무음)", 13f).apply {
            setTextColor(ui.sub)
            setPadding(0, ui.dp(3), 0, ui.dp(4))
        }
        soundVolumeSeek = SeekBar(activity).apply {
            max = 100
            progress = PikraState.getPikraSoundVolumePercent(activity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    PikraState.setPikraSoundVolumePercent(activity, progress)
                    soundVolumeTitle.text = "피크라 소리 크기 · $progress%"
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}

                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        val soundVolumeBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(10))
        }
        soundVolumeBox.addView(soundVolumeTitle)
        soundVolumeBox.addView(soundVolumeHint)
        soundVolumeBox.addView(soundVolumeSeek)
        soundCard.addView(soundVolumeBox)
        content.addView(soundCard)

        // ---- 진단 ----
        content.addView(ui.sectionLabel("진단"))
        val diagCard = ui.card(padV = 6)
        diagCard.addView(ui.listRow("진단 로그 복사", "권한·안경·Wi-Fi·문자 기록을 한 번에", actionLabel = "복사") {
            PikraDiag.copy(activity)
        })
        diagCard.addView(ui.divider())
        diagCard.addView(ui.listRow("진단 로그 공유", "다른 앱으로 바로 보내기", actionLabel = "공유") {
            PikraDiag.share(activity)
        })
        diagCard.addView(ui.divider())
        diagCard.addView(ui.listRow("지금 피클 통화 열기", "접근성 자동 클릭 테스트", actionLabel = "열기") {
            try {
                PikraService.testLaunch(activity)
            } catch (_: Exception) {
                activity.toast("피클 통화를 열지 못했어요")
            }
        })
        content.addView(diagCard)

        // ---- 앱 정보 ----
        content.addView(ui.sectionLabel("앱 정보"))
        val infoCard = ui.card()
        infoCard.addView(ui.body("피크라", 17f).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) })
        versionView = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(6), 0, 0)
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        infoCard.addView(versionView)
        infoCard.addView(ui.hint("'피크라'라고 부르면 피클 통화를 열고 '통화 시작'을 대신 눌러요. 안경 뒤쪽 버튼(0x59)으로도 열 수 있어요(기본 꺼짐 · 위 '안경 버튼으로 통화 열기'에서 켜기). 절전 대기(기본 켜짐) 중에는 안경 버튼·'헤이사이언'으로 부르면 '사진 찍어'는 사진만 찍고 그 밖에는 피클 통화를 열어요."))
        content.addView(infoCard)

        content.addView(ui.spacer(24))
        return ScrollView(activity).apply {
            setBackgroundColor(ui.bg)
            isFillViewport = true
            addView(content)
        }
    }

    private fun addRow(
        parent: LinearLayout,
        title: String,
        okProvider: () -> Boolean,
        okText: String,
        offText: String,
        onClick: () -> Unit
    ) {
        val row = ui.listRow(title, "확인 중…", actionLabel = "설정", onClick = onClick)
        parent.addView(row)
        // 값 텍스트를 직접 갱신하기 위해 뷰 참조를 보관한다.
        val col = row.getChildAt(0) as LinearLayout
        val valueView = col.getChildAt(1) as TextView
        row.tag = valueView
        rowStatus.add { applyRow(row, valueView, okProvider(), okText, offText) }
        applyRow(row, valueView, okProvider(), okText, offText)
    }

    private fun applyRow(row: View, valueView: TextView, ok: Boolean, okText: String, offText: String) {
        valueView.text = if (ok) okText else offText
        valueView.setTextColor(if (ok) ui.ok else ui.warn)
    }

    private fun choiceRow(title: String, description: String, onClick: () -> Unit): LinearLayout {
        val row = ui.listRow(title, description, actionLabel = null, onClick = onClick)
        val stateView = ui.badge("선택 안 함", false)
        row.addView(stateView)
        row.tag = stateView
        return row
    }

    private fun smallBtn(label: String, onClick: () -> Unit): TextView =
        ui.smallButton(label, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ui.dp(8)
            }
        }

    private fun applyChoiceBadge(badge: TextView, selected: Boolean) {
        badge.text = if (selected) "선택됨" else "선택 안 함"
        badge.setTextColor(if (selected) ui.ok else ui.sub)
        badge.background = ui.rounded(if (selected) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
    }

    private fun selectEngine(mode: String) {
        PikraState.setWakeEngineMode(activity, mode)
        activity.toast(
            if (mode == PikraState.WAKE_ENGINE_VOSK) "호출어 엔진: 오프라인(Vosk)만"
            else "호출어 엔진: 자동 (Gemini Live → 오프라인)"
        )
        PikraService.reapplyPath(activity)
        refresh()
    }

    private fun selectMic(mode: String) {
        PikraState.setWakeMicMode(activity, mode)
        activity.toast(
            if (mode == PikraState.WAKE_MIC_BUILTIN) "호출어 마이크: 폰 내장 고정"
            else "호출어 마이크: 자동 (기본)"
        )
        PikraService.reapplyMic(activity)
        refresh()
    }

    private fun selectSensitivity(mode: String) {
        PikraState.setWakeSensitivity(activity, mode)
        activity.toast(
            if (mode == PikraState.WAKE_SENS_SAVE) "호출어 민감도: 절약 (RMS 게이트 40)"
            else "호출어 민감도: 민감 (RMS 게이트 22, 기본)"
        )
        PikraService.reapplyPath(activity)
        refresh()
    }

    private fun saveGeminiKey() {
        val key = geminiKeyInput.text.toString().trim()
        if (key.isEmpty()) {
            activity.toast("Gemini API 키를 먼저 붙여넣어 주세요")
            return
        }
        if (key.length < 20) {
            activity.toast("키가 너무 짧아요 — 전체 키를 붙여넣어 주세요")
            return
        }
        PikraState.setGeminiApiKey(activity, key)
        geminiKeyInput.setText("")
        geminiStatusMessage = "저장됨 — 자동 설정이면 잠시 뒤 Gemini Live로 들어요"
        geminiStatusOk = true
        activity.toast("Gemini API 키를 저장했어요")
        if (PikraState.getWakeEngineMode(activity) == PikraState.WAKE_ENGINE_AUTO) {
            PikraService.reapplyPath(activity)
        }
        refresh()
    }

    private fun clearGeminiKey() {
        if (!PikraState.hasGeminiApiKey(activity)) {
            activity.toast("저장된 Gemini API 키가 없어요")
            return
        }
        PikraState.clearGeminiApiKey(activity)
        geminiKeyInput.setText("")
        geminiStatusMessage = "키를 지웠어요 — 이제 오프라인 Vosk로 들어요"
        geminiStatusOk = false
        activity.toast("Gemini API 키를 지웠어요")
        if (PikraState.getWakeEngineMode(activity) == PikraState.WAKE_ENGINE_AUTO) {
            PikraService.reapplyPath(activity)
        }
        refresh()
    }

    private fun testGeminiKey() {
        if (geminiTestInFlight) return
        val typed = geminiKeyInput.text.toString().trim()
        val key = if (typed.isNotEmpty()) typed else PikraState.getGeminiApiKey(activity)
        if (key.isEmpty()) {
            activity.toast("먼저 Gemini API 키를 입력해 주세요")
            return
        }
        geminiTestInFlight = true
        geminiStatusMessage = "연결 테스트 중… (Gemini Transcribe Live 1)"
        geminiStatusOk = false
        refresh()
        val sourceNote = if (typed.isNotEmpty()) " (입력란의 키로 테스트 — 저장은 안 했어요)" else ""
        GeminiLiveWakeClient.testConnection(key) { ok, message ->
            activity.runOnUiThread {
                geminiTestInFlight = false
                geminiStatusMessage = message + sourceNote
                geminiStatusOk = ok
                activity.toast(if (ok) "연결 성공 — Gemini Live를 쓸 수 있어요" else "연결 실패: $message")
                refresh()
            }
        }
    }

    private fun toggleRow(title: String, description: String, onClick: () -> Unit): LinearLayout {
        val row = ui.listRow(title, description, actionLabel = null, onClick = onClick)
        val stateView = ui.badge("꺼짐", false)
        row.addView(stateView)
        row.tag = stateView
        return row
    }

    override fun refresh() {
        if (!::versionView.isInitialized) return
        for (f in rowStatus) f()
        val tone = PikraState.isWakeToneEnabled(activity)
        (wakeToneRow.tag as? TextView)?.let {
            it.text = if (tone) "켜짐" else "꺼짐"
            it.setTextColor(if (tone) ui.ok else ui.sub)
            it.background = ui.rounded(if (tone) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val beepMute = PikraState.isMuteRecognizerBeepEnabled(activity)
        (beepMuteRow.tag as? TextView)?.let {
            it.text = if (beepMute) "켜짐" else "꺼짐"
            it.setTextColor(if (beepMute) ui.ok else ui.sub)
            it.background = ui.rounded(if (beepMute) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val alwaysOffline = PikraState.isAlwaysOfflineWakeEnabled(activity)
        (alwaysOfflineRow.tag as? TextView)?.let {
            it.text = if (alwaysOffline) "켜짐" else "꺼짐"
            it.setTextColor(if (alwaysOffline) ui.ok else ui.sub)
            it.background = ui.rounded(if (alwaysOffline) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val amp = PikraState.isWakeAmplifyEnabled(activity)
        (amplifyRow.tag as? TextView)?.let {
            it.text = if (amp) "켜짐" else "꺼짐"
            it.setTextColor(if (amp) ui.ok else ui.sub)
            it.background = ui.rounded(if (amp) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val glassesButton = PikraState.isGlassesButtonCallEnabled(activity)
        (glassesButtonRow.tag as? TextView)?.let {
            it.text = if (glassesButton) "켜짐" else "꺼짐"
            it.setTextColor(if (glassesButton) ui.ok else ui.sub)
            it.background = ui.rounded(if (glassesButton) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val powerSave = PikraState.isPowerSaveStandbyEnabled(activity)
        (powerSaveRow.tag as? TextView)?.let {
            it.text = if (powerSave) "켜짐" else "꺼짐"
            it.setTextColor(if (powerSave) ui.ok else ui.sub)
            it.background = ui.rounded(if (powerSave) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val deleteAfter = PikraState.isDeleteAfterDownloadEnabled(activity)
        (glassesDeleteRow.tag as? TextView)?.let {
            it.text = if (deleteAfter) "켜짐" else "꺼짐"
            it.setTextColor(if (deleteAfter) ui.ok else ui.sub)
            it.background = ui.rounded(if (deleteAfter) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val autoSync = PikraState.isAutoSyncEnabled(activity)
        (autoSyncRow.tag as? TextView)?.let {
            it.text = if (autoSync) "켜짐" else "꺼짐"
            it.setTextColor(if (autoSync) ui.ok else ui.sub)
            it.background = ui.rounded(if (autoSync) ui.blend(ui.ok, 0.14f) else ui.surface, 10f)
        }
        val engineMode = PikraState.getWakeEngineMode(activity)
        (engineAutoRow.tag as? TextView)?.let { applyChoiceBadge(it, engineMode == PikraState.WAKE_ENGINE_AUTO) }
        (engineVoskRow.tag as? TextView)?.let { applyChoiceBadge(it, engineMode == PikraState.WAKE_ENGINE_VOSK) }
        val micMode = PikraState.getWakeMicMode(activity)
        (micAutoRow.tag as? TextView)?.let { applyChoiceBadge(it, micMode == PikraState.WAKE_MIC_AUTO) }
        (micBuiltinRow.tag as? TextView)?.let { applyChoiceBadge(it, micMode == PikraState.WAKE_MIC_BUILTIN) }
        val sensMode = PikraState.getWakeSensitivity(activity)
        (sensSensitiveRow.tag as? TextView)?.let { applyChoiceBadge(it, sensMode == PikraState.WAKE_SENS_SENSITIVE) }
        (sensSaveRow.tag as? TextView)?.let { applyChoiceBadge(it, sensMode == PikraState.WAKE_SENS_SAVE) }
        if (::soundVolumeSeek.isInitialized) {
            val vol = PikraState.getPikraSoundVolumePercent(activity)
            if (soundVolumeSeek.progress != vol) soundVolumeSeek.progress = vol
            soundVolumeTitle.text = "피크라 소리 크기 · $vol%"
        }
        if (::geminiKeyStatus.isInitialized) {
            val saved = PikraState.hasGeminiApiKey(activity)
            geminiKeyInput.hint =
                if (saved) "저장됨 · 바꾸려면 새 키를 붙여넣으세요" else "Gemini API 키 붙여넣기"
            val override = geminiStatusMessage
            when {
                override != null -> {
                    geminiKeyStatus.text = override
                    geminiKeyStatus.setTextColor(if (geminiStatusOk) ui.ok else ui.sub)
                }
                saved -> {
                    geminiKeyStatus.text = "저장됨 — 자동 설정이면 Gemini Live로 들어요"
                    geminiKeyStatus.setTextColor(ui.ok)
                }
                else -> {
                    geminiKeyStatus.text = "아직 키가 없어요 — 오프라인 Vosk로 들어요"
                    geminiKeyStatus.setTextColor(ui.sub)
                }
            }
        }
        val versionName = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        versionView.text = "v$versionName · ${activity.packageName}\nAndroid ${android.os.Build.VERSION.RELEASE}"
    }

    private val rowStatus = ArrayList<() -> Unit>()
}
