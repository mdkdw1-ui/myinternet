package com.myinternet.share

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 화면 구성 도구. (v1.23)
 *
 * 기존 화면은 `setBackgroundColor()` 로 칠한 각진 사각형 버튼과 카드가 세로로 쌓여 있어,
 * 연결 상태·프로필·속도가 어디를 봐야 하는지 한눈에 들어오지 않았다.
 * 여기서는 둥근 모서리·그림자·일정한 여백/글자 크기를 한 곳에서 만들어
 * 화면 전체의 시각적 계층을 맞춘다. (외부 라이브러리 없이 GradientDrawable 만 사용)
 */
object UiKit {
    // 팔레트
    const val BG = 0xFFEEF1F6.toInt()
    const val SURFACE = 0xFFFFFFFF.toInt()
    const val SURFACE_SOFT = 0xFFF4F7FA.toInt()
    const val INK = 0xFF16202C.toInt()
    const val INK_DIM = 0xFF5B6875.toInt()
    const val INK_FAINT = 0xFF8A97A4.toInt()
    const val ACCENT = 0xFF0E6E73.toInt()
    const val ACCENT_DARK = 0xFF0B4F5C.toInt()
    const val NAVY = 0xFF12304F.toInt()
    const val OK = 0xFF1B7F5A.toInt()
    const val WARN = 0xFFB26A00.toInt()
    const val FAIL = 0xFFC62828.toInt()
    const val IDLE = 0xFF5B6875.toInt()

    val HERO_COLORS = intArrayOf(0xFF12304F.toInt(), 0xFF0E6E73.toInt())

    fun dp(ctx: Context, value: Float): Int = (value * ctx.resources.displayMetrics.density).toInt()

    fun rounded(ctx: Context, radiusDp: Float, fill: Int, strokeDp: Float = 0f, strokeColor: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0f) setStroke(dp(ctx, strokeDp), strokeColor)
        }
    }

    fun gradient(ctx: Context, colors: IntArray, radiusDp: Float): GradientDrawable {
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
        }
    }

    /** 흰 카드(둥근 모서리 + 옅은 그림자). */
    fun card(ctx: Context, radiusDp: Float = 18f, fill: Int = SURFACE): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(rounded(ctx, radiusDp, fill))
            elevation = dp(ctx, 1.5f).toFloat()
            setPadding(dp(ctx, 16f), dp(ctx, 16f), dp(ctx, 16f), dp(ctx, 16f))
        }
    }

    fun text(
        ctx: Context,
        value: String,
        sizeSp: Float,
        color: Int = INK,
        bold: Boolean = false,
        mono: Boolean = false
    ): TextView {
        return TextView(ctx).apply {
            text = value
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
            if (mono) typeface = Typeface.MONOSPACE
            includeFontPadding = false
            setLineSpacing(0f, 1.15f)
        }
    }

    fun sectionTitle(ctx: Context, value: String, topDp: Float = 22f): TextView {
        return text(ctx, value, 12f, INK_FAINT, bold = true).apply {
            letterSpacing = 0.08f
            setPadding(dp(ctx, 6f), dp(ctx, topDp), 0, dp(ctx, 8f))
        }
    }

    fun button(
        ctx: Context,
        label: String,
        bg: Int,
        fg: Int = Color.WHITE,
        sizeSp: Float = 14f,
        heightDp: Float = 50f,
        bold: Boolean = true
    ): Button {
        return Button(ctx).apply {
            text = label
            textSize = sizeSp
            isAllCaps = false
            setTextColor(fg)
            if (bold) setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
            setBackground(rounded(ctx, 14f, bg))
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(ctx, 8f), 0, dp(ctx, 8f), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(ctx, heightDp)
            )
        }
    }

    /** 다시 칠하기(상태에 따라 색이 바뀌는 버튼). setBackgroundColor 로는 둥근 모서리가 사라진다. */
    fun paint(view: View, color: Int, radiusDp: Float = 14f) {
        view.background = rounded(view.context, radiusDp, color)
    }

    fun chip(ctx: Context, label: String, fg: Int, bg: Int): TextView {
        return text(ctx, label, 11f, fg, bold = true).apply {
            setBackground(rounded(ctx, 999f, bg))
            setPadding(dp(ctx, 10f), dp(ctx, 5f), dp(ctx, 10f), dp(ctx, 5f))
            gravity = Gravity.CENTER
        }
    }

    fun divider(ctx: Context, topDp: Float = 10f, bottomDp: Float = 10f): View {
        return View(ctx).apply {
            setBackgroundColor(0xFFE3E8EF.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(ctx, 1f)
            ).apply {
                topMargin = dp(ctx, topDp)
                bottomMargin = dp(ctx, bottomDp)
            }
        }
    }

    /** 카드 안의 작은 항목: 위 = 값(크게), 아래 = 이름(작게). */
    fun metricColumn(ctx: Context, label: String, valueColor: Int = Color.WHITE): Pair<LinearLayout, TextView> {
        val value = text(ctx, "—", 19f, valueColor, bold = true, mono = false)
        val name = text(ctx, label, 10f, 0xB3FFFFFF.toInt())
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(value)
            addView(name, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 3f) })
        }
        return column to value
    }
}
