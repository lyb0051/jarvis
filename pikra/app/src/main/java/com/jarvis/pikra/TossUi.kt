package com.jarvis.pikra

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 토스 앱 느낌의 화면 조각을 만드는 도구.
 * 바탕 흰색/어두운 색, 구역 회색 배경, 큼직한 모서리(카드 20dp·버튼 14dp), 넉넉한 여백, 최소 그림자.
 * 색은 res/values/colors.xml 과 res/values-night/colors.xml 에서 온다(다크 모드 같은 비율).
 */
class TossUi(private val ctx: Context) {

    val density: Float = ctx.resources.displayMetrics.density

    fun dp(value: Int): Int = (value * density).toInt()

    fun color(id: Int): Int = ContextCompat.getColor(ctx, id)

    val bg: Int get() = color(R.color.toss_bg)
    val surface: Int get() = color(R.color.toss_surface)
    val cardColor: Int get() = color(R.color.toss_card)
    val textColor: Int get() = color(R.color.toss_text)
    val sub: Int get() = color(R.color.toss_text_sub)
    val primary: Int get() = color(R.color.toss_primary)
    val primaryWeak: Int get() = color(R.color.toss_primary_weak)
    val line: Int get() = color(R.color.toss_line)
    val ok: Int get() = color(R.color.toss_ok)
    val warn: Int get() = color(R.color.toss_warn)
    val secondary: Int get() = color(R.color.toss_secondary)

    fun rounded(fill: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fill)
            if (strokeColor != null) setStroke((strokeDp * density).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun withRipple(v: View, rippleColor: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val content = v.background
            if (content != null) {
                v.background = RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)
            }
        }
    }

    fun screenTitle(value: String): TextView = TextView(ctx).apply {
        text = value
        textSize = 26f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(textColor)
        letterSpacing = -0.02f
        setPadding(0, 0, 0, 0)
    }

    fun screenSubtitle(value: String): TextView = TextView(ctx).apply {
        text = value
        textSize = 15f
        setTextColor(sub)
        setPadding(0, dp(6), 0, 0)
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    fun sectionLabel(value: String): TextView = TextView(ctx).apply {
        text = value
        textSize = 13f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(sub)
        setPadding(dp(4), dp(24), 0, dp(8))
    }

    fun body(value: String, size: Float = 15f): TextView = TextView(ctx).apply {
        text = value
        textSize = size
        setTextColor(textColor)
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    fun hint(value: String): TextView = TextView(ctx).apply {
        text = value
        textSize = 13f
        setTextColor(sub)
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(dp(4), dp(8), dp(4), 0)
    }

    fun card(padH: Int = 20, padV: Int = 18, radiusDp: Float = 20f): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
        background = rounded(cardColor, radiusDp)
    }

    fun cardWithMargin(top: Int): LinearLayout = card().apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top) }
    }

    fun primaryButton(label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 17f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = rounded(primary, 14f)
        isClickable = true
        isFocusable = true
        withRipple(this, 0x33FFFFFF)
        minHeight = dp(54)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        setOnClickListener { onClick() }
    }

    fun secondaryButton(label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 16f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(textColor)
        gravity = Gravity.CENTER
        background = rounded(secondary, 14f)
        isClickable = true
        isFocusable = true
        withRipple(this, 0x223182F6)
        minHeight = dp(52)
        setPadding(dp(16), dp(15), dp(16), dp(15))
        setOnClickListener { onClick() }
    }

    fun dangerButton(label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 15f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(warn)
        gravity = Gravity.CENTER
        background = rounded(surface, 14f, warn, 1f)
        isClickable = true
        isFocusable = true
        withRipple(this, 0x22F04452)
        minHeight = dp(50)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        setOnClickListener { onClick() }
    }

    fun smallButton(label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 14f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(primary)
        gravity = Gravity.CENTER
        background = rounded(primaryWeak, 12f)
        isClickable = true
        withRipple(this, 0x223182F6)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    fun badge(label: String, on: Boolean): TextView = TextView(ctx).apply {
        text = label
        textSize = 12f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(if (on) ok else sub)
        background = rounded(if (on) blend(ok, 0.12f) else surface, 10f)
        setPadding(dp(9), dp(4), dp(9), dp(4))
    }

    /** 카드 안의 한 줄(제목·설명·오른쪽 상태/버튼). */
    fun listRow(
        title: String,
        value: String,
        valueOk: Boolean = false,
        actionLabel: String? = null,
        onClick: (() -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(ctx).apply {
            text = title
            textSize = 16f
            setTextColor(textColor)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        if (value.isNotBlank()) {
            col.addView(TextView(ctx).apply {
                text = value
                textSize = 13f
                setTextColor(if (valueOk) ok else sub)
                setPadding(0, dp(3), 0, 0)
            })
        }
        row.addView(col)
        if (actionLabel != null) {
            row.addView(TextView(ctx).apply {
                text = actionLabel
                textSize = 14f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(primary)
                setPadding(dp(12), dp(6), dp(0), dp(6))
            })
        }
        if (onClick != null) {
            row.isClickable = true
            row.setOnClickListener { onClick() }
            withRipple(row, 0x143182F6)
        }
        return row
    }

    fun divider(): View = View(ctx).apply {
        setBackgroundColor(line)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            topMargin = dp(2)
            bottomMargin = dp(2)
        }
    }

    fun spacer(heightDp: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    fun dot(okState: Boolean, sizeDp: Int = 10): View = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (okState) ok else sub)
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
            rightMargin = dp(8)
        }
    }

    fun horizontal(vararg children: View): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for (c in children) addView(c)
    }

    /** 색을 흰색/검정 쪽으로 섞어 옅은 배경을 만든다. */
    fun blend(base: Int, ratio: Float): Int {
        val dark = isDark()
        val target = if (dark) Color.BLACK else Color.WHITE
        val r = (Color.red(base) * ratio + Color.red(target) * (1 - ratio)).toInt()
        val g = (Color.green(base) * ratio + Color.green(target) * (1 - ratio)).toInt()
        val b = (Color.blue(base) * ratio + Color.blue(target) * (1 - ratio)).toInt()
        return Color.rgb(r, g, b)
    }

    fun isDark(): Boolean {
        val mode = ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
}
