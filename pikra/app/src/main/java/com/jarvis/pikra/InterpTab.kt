package com.jarvis.pikra

import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 통역 탭 — 실시간 통역.
 *  · 듣는 언어(기본 자동 감지) / 번역할 언어(기본 한국어) 를 탭해서 고른다.
 *  · 큰 버튼 하나(통역 시작 ↔ 통역 중지)와 상태 한 줄. 나머지 화면은 두지 않는다.
 *  · 통역 중에는 호출어 듣기가 잠시 멈추고, 받아쓴 원문·번역문은 저장하지 않는다.
 */
class InterpTab(private val activity: MainActivity) : PikraTab {

    private val ui = activity.ui
    private lateinit var sourceValue: TextView
    private lateinit var targetValue: TextView
    private lateinit var toggleButton: TextView
    private lateinit var statusView: TextView
    private lateinit var debugView: TextView

    override val view: View by lazy { build() }

    private fun build(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
            setPadding(ui.dp(20), ui.dp(28), ui.dp(20), ui.dp(28))
        }
        content.addView(ui.screenTitle("통역"))
        content.addView(ui.screenSubtitle("들리는 말을 알아서 번역해서 읽어 줘요"))

        // ---- 듣는 언어 / 번역할 언어 ----
        val langCard = ui.cardWithMargin(24)
        val srcPair = languageRow("듣는 언어") { pickSource() }
        sourceValue = srcPair.second
        langCard.addView(srcPair.first)
        langCard.addView(ui.divider())
        val tgtPair = languageRow("번역할 언어") { pickTarget() }
        targetValue = tgtPair.second
        langCard.addView(tgtPair.first)
        content.addView(langCard)

        // ---- 큰 시작/중지 버튼 ----
        toggleButton = ui.primaryButton("통역 시작") { onToggle() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ui.dp(22) }
        }
        content.addView(toggleButton)

        statusView = TextView(activity).apply {
            textSize = 15f
            setTextColor(ui.sub)
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(14), 0, 0)
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        content.addView(statusView)

        // 짧은 한 줄 지표(토글 없음 — 토스 심플 디자인 유지): setup/전송/수신/RMS/소리크기/write/오류.
        debugView = TextView(activity).apply {
            textSize = 11f
            setTextColor(ui.sub)
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(8), 0, 0)
            setLineSpacing(ui.dp(2).toFloat(), 1f)
            alpha = 0.85f
        }
        content.addView(debugView)

        content.addView(ui.hint("통역 중에는 '피크라' 호출어 듣기가 잠시 멈춰요. 피클 통화·전화와는 동시에 쓸 수 없어요."))
        content.addView(ui.spacer(24))
        return ScrollView(activity).apply {
            setBackgroundColor(ui.bg)
            isFillViewport = true
            addView(content)
        }
    }

    /** 카드 안 한 줄: 제목(왼쪽) + 지금 고른 언어(오른쪽, 파란 글씨) + 화살표. */
    private fun languageRow(title: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(4), ui.dp(16), ui.dp(4), ui.dp(16))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(TextView(activity).apply {
            text = title
            textSize = 17f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ui.textColor)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val value = TextView(activity).apply {
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ui.primary)
            setPadding(ui.dp(12), 0, ui.dp(4), 0)
        }
        row.addView(value)
        row.addView(TextView(activity).apply {
            text = "›"
            textSize = 20f
            setTextColor(ui.sub)
        })
        return row to value
    }

    private fun pickSource() {
        if (PikraInterpreter.running) {
            activity.toast("통역을 멈추고 바꿔 주세요")
            return
        }
        val labels = ArrayList<String>()
        val codes = ArrayList<String>()
        labels.add("자동 감지")
        codes.add(PikraInterpreter.SOURCE_AUTO)
        for (l in PikraInterpreter.languages) {
            labels.add(l.label)
            codes.add(l.code)
        }
        val cur = codes.indexOf(PikraState.getInterpSourceCode(activity)).coerceAtLeast(0)
        AlertDialog.Builder(activity)
            .setTitle("듣는 언어")
            .setSingleChoiceItems(labels.toTypedArray(), cur) { dialog, which ->
                PikraState.setInterpSourceCode(activity, codes[which])
                dialog.dismiss()
                refresh()
            }
            .show()
    }

    private fun pickTarget() {
        if (PikraInterpreter.running) {
            activity.toast("통역을 멈추고 바꿔 주세요")
            return
        }
        val labels = PikraInterpreter.languages.map { it.label }.toTypedArray()
        val cur = PikraInterpreter.languages
            .indexOfFirst { it.code == PikraState.getInterpTargetCode(activity) }
            .coerceAtLeast(0)
        AlertDialog.Builder(activity)
            .setTitle("번역할 언어")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                PikraState.setInterpTargetCode(activity, PikraInterpreter.languages[which].code)
                dialog.dismiss()
                refresh()
            }
            .show()
    }

    private fun onToggle() {
        if (PikraInterpreter.running) {
            PikraInterpreter.stop(activity)
            refresh()
            return
        }
        if (!PikraPerms.hasMic(activity)) {
            activity.requestMicPermission()
            return
        }
        if (!PikraState.hasGeminiApiKey(activity)) {
            activity.toast("설정에서 Gemini API 키를 먼저 넣어 주세요")
            return
        }
        if (PikraState.isPendingActive()) {
            activity.toast("통화 중에는 통역을 쓸 수 없어요")
            return
        }
        if (!PikraInterpreter.start(activity)) {
            activity.toast(PikraInterpreter.lastError.ifBlank { "통역을 시작하지 못했어요" })
        }
        refresh()
    }

    override fun refresh() {
        if (!::statusView.isInitialized) return
        val running = PikraInterpreter.running
        sourceValue.text = PikraInterpreter.sourceLabel(activity)
        targetValue.text = PikraInterpreter.targetLabel(activity)
        toggleButton.text = if (running) "통역 중지" else "통역 시작"
        toggleButton.background = ui.rounded(if (running) ui.warn else ui.primary, 14f)
        statusView.text = if (running) {
            // 미디어 볼륨이 3 이하(또는 음소거)면 소리가 작다고 착각하지 않게 힌트를 덧붙인다.
            PikraInterpreter.statusText + PikraInterpreter.mediaVolumeHint(activity)
        } else {
            PikraInterpreter.lastError.takeIf { it.isNotBlank() } ?: "꺼짐"
        }
        statusView.setTextColor(if (running) ui.ok else ui.sub)
        debugView.text = PikraInterpreter.oneLineDiag()
    }
}
