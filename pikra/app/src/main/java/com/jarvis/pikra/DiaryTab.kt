package com.jarvis.pikra

import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 일기 탭 — 피클 그림일기(미니앱)로 가는 카드와 안내. */
class DiaryTab(private val activity: MainActivity) : PikraTab {

    private val ui = activity.ui

    override val view: View by lazy { build() }

    private fun build(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
            setPadding(ui.dp(20), ui.dp(28), ui.dp(20), ui.dp(28))
        }
        content.addView(ui.screenTitle("일기"))
        content.addView(ui.screenSubtitle("피클이 그려 주는 그림일기"))

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(22), ui.dp(20), ui.dp(20))
            background = ui.rounded(ui.primaryWeak, 22f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ui.dp(20) }
        }
        card.addView(TextView(activity).apply {
            text = "피클 그림일기"
            textSize = 22f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ui.textColor)
        })
        card.addView(ui.hint("오늘 있었던 일을 피클이 그림일기로 그려 줘요. 아래 버튼을 누르면 피클 앱의 그림일기 화면이 열려요."))
        card.addView(ui.spacer(14))
        card.addView(ui.primaryButton("그림일기 열기") { activity.openDiary() })
        content.addView(card)

        content.addView(ui.sectionLabel("안내"))
        val helpCard = ui.card()
        helpCard.addView(ui.body("피클 앱이 설치돼 있어야 열려요", 15f).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        helpCard.addView(ui.hint("피클 앱이 없으면 알림으로 알려 드려요. 버튼을 눌렀는데 아무 일도 없으면 피클 앱 설치 상태를 확인해 주세요."))
        helpCard.addView(ui.hint("통화 중에는 이 화면 대신 피클 앱의 그림일기를 바로 열어도 돼요."))
        content.addView(helpCard)

        content.addView(ui.spacer(24))
        return ScrollView(activity).apply {
            setBackgroundColor(ui.bg)
            isFillViewport = true
            addView(content)
        }
    }

    override fun refresh() {
        // 정적인 화면이라 주기 갱신 없음
    }
}
