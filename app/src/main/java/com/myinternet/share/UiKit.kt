package com.myinternet.share

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 화면 구성 도구. (v1.23 도입 → v1.30 고급화)
 *
 * 외부 라이브러리 없이 GradientDrawable / RippleDrawable 만으로
 * 둥근 카드·미세 보더·그림자·그라디언트·칩/배지를 일관되게 만든다.
 * 색 값은 [UiTheme] 한 곳에서 관리하고, 대비는 단위 테스트로 보장한다.
 */
object UiKit {
    // 팔레트(UiTheme 위임)
    val BG get() = UiTheme.BG
    val SURFACE get() = UiTheme.SURFACE
    val SURFACE_SOFT get() = UiTheme.SURFACE_SOFT
    val BORDER get() = UiTheme.BORDER
    val INK get() = UiTheme.INK
    val INK_DIM get() = UiTheme.INK_DIM
    val INK_FAINT get() = UiTheme.INK_FAINT
    val ACCENT get() = UiTheme.ACCENT
    val ACCENT_DARK get() = UiTheme.ACCENT_DARK
    val NAVY get() = UiTheme.NAVY
    val OK get() = UiTheme.OK
    val WARN get() = UiTheme.WARN
    val FAIL get() = UiTheme.FAIL
    val IDLE get() = UiTheme.IDLE

    val HERO_COLORS get() = UiTheme.heroGradient(HeroTone.IDLE)

    fun dp(ctx: Context, value: Float): Int = (value * ctx.resources.displayMetrics.density).toInt()

    fun rounded(
        ctx: Context,
        radiusDp: Float,
        fill: Int,
        strokeDp: Float = 0f,
        strokeColor: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0f) setStroke(dp(ctx, strokeDp), strokeColor)
        }
    }

    fun gradient(
        ctx: Context,
        colors: IntArray,
        radiusDp: Float,
        strokeDp: Float = 0f,
        strokeColor: Int = 0
    ): GradientDrawable {
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeDp > 0f) setStroke(dp(ctx, strokeDp), strokeColor)
        }
    }

    /** 상태 점 같은 원형 배경. */
    fun oval(ctx: Context, fill: Int, strokeDp: Float = 0f, strokeColor: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeDp > 0f) setStroke(dp(ctx, strokeDp), strokeColor)
        }
    }

    /** 누를 때 물결(ripple) 피드백을 입힌다. 배경이 밝으면 검정 계열, 어두우면 흰색 계열. */
    fun withRipple(ctx: Context, content: Drawable, onLight: Boolean = false): Drawable {
        val color = if (onLight) 0x1F000000 else 0x33FFFFFF
        return try {
            RippleDrawable(ColorStateList.valueOf(color), content, null)
        } catch (_: Throwable) {
            content
        }
    }

    /** 흰 카드(둥근 모서리 + 미세 보더 + 옅은 그림자). */
    fun card(ctx: Context, radiusDp: Float = 20f, fill: Int = SURFACE): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(rounded(ctx, radiusDp, fill, 1f, BORDER))
            elevation = dp(ctx, 2.5f).toFloat()
            setPadding(dp(ctx, 16f), dp(ctx, 15f), dp(ctx, 16f), dp(ctx, 15f))
        }
    }

    /** 카드 안쪽의 옅은 패널(테두리만 있는 면). */
    fun softPanel(
        ctx: Context,
        radiusDp: Float = 14f,
        fill: Int = SURFACE_SOFT,
        strokeColor: Int = BORDER
    ): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(rounded(ctx, radiusDp, fill, 1f, strokeColor))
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
            setLineSpacing(0f, 1.18f)
        }
    }

    fun sectionTitle(ctx: Context, value: String, topDp: Float = 22f): TextView {
        return text(ctx, value, 12f, INK_FAINT, bold = true).apply {
            letterSpacing = 0.08f
            setPadding(dp(ctx, 6f), dp(ctx, topDp), 0, dp(ctx, 8f))
        }
    }

    /** 섹션 제목: 왼쪽 포인트 바로 시각적 위계를 준다. */
    fun sectionHeader(ctx: Context, value: String, topDp: Float = 18f): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 4f), dp(ctx, topDp), 0, dp(ctx, 8f))
            addView(View(ctx).apply {
                setBackground(rounded(ctx, 2f, ACCENT))
            }, LinearLayout.LayoutParams(dp(ctx, 4f), dp(ctx, 14f)).apply {
                rightMargin = dp(ctx, 8f)
            })
            addView(text(ctx, value, 12f, INK_FAINT, bold = true).apply {
                letterSpacing = 0.08f
            })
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
            val fill = rounded(ctx, 16f, bg)
            setBackground(withRipple(ctx, fill, onLight = isLightColor(bg)))
            stateListAnimator = null
            elevation = dp(ctx, 1.5f).toFloat()
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(ctx, 8f), 0, dp(ctx, 8f), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(ctx, heightDp)
            )
        }
    }

    /** 그라디언트 버튼(주요 동작용 · 그림자 포함). */
    fun gradientButton(
        ctx: Context,
        label: String,
        colors: IntArray,
        fg: Int = Color.WHITE,
        sizeSp: Float = 14f,
        heightDp: Float = 52f,
        bold: Boolean = true,
        radiusDp: Float = 16f,
        elevationDp: Float = 3f
    ): Button {
        return Button(ctx).apply {
            text = label
            textSize = sizeSp
            isAllCaps = false
            setTextColor(fg)
            if (bold) setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
            val fill = gradient(ctx, colors, radiusDp, 1f, 0x22FFFFFF)
            setBackground(withRipple(ctx, fill))
            stateListAnimator = null
            elevation = dp(ctx, elevationDp).toFloat()
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(ctx, 8f), 0, dp(ctx, 8f), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(ctx, heightDp)
            )
        }
    }

    private fun isLightColor(color: Int): Boolean {
        return UiTheme.relativeLuminance(color) > 0.55
    }

    /** 다시 칠하기(상태에 따라 색이 바뀌는 버튼). setBackgroundColor 로는 둥근 모서리가 사라진다. */
    fun paint(view: View, color: Int, radiusDp: Float = 14f) {
        val ctx = view.context
        view.background = withRipple(ctx, rounded(ctx, radiusDp, color), onLight = isLightColor(color))
    }

    /** 상태에 따라 그라디언트로 다시 칠하기(히어로 카드·주요 버튼). */
    fun paintGradient(
        view: View,
        colors: IntArray,
        radiusDp: Float = 16f,
        strokeDp: Float = 0f,
        strokeColor: Int = 0,
        elevated: Boolean = false
    ) {
        val ctx = view.context
        val d = gradient(ctx, colors, radiusDp, strokeDp, strokeColor)
        view.background = if (elevated) d else withRipple(ctx, d)
    }

    fun chip(ctx: Context, label: String, fg: Int, bg: Int, borderColor: Int = 0): TextView {
        return text(ctx, label, 11f, fg, bold = true).apply {
            if (borderColor != 0) {
                setBackground(rounded(ctx, 999f, bg, 1f, borderColor))
            } else {
                setBackground(rounded(ctx, 999f, bg))
            }
            setPadding(dp(ctx, 10f), dp(ctx, 5f), dp(ctx, 10f), dp(ctx, 5f))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    /** 이미 만든 칩의 글자·색을 상태에 맞춰 바꾼다. */
    fun repaintChip(chip: TextView, label: String, bg: Int, fg: Int, borderColor: Int = 0) {
        val ctx = chip.context
        chip.text = label
        chip.setTextColor(fg)
        chip.setBackground(if (borderColor != 0) rounded(ctx, 999f, bg, 1f, borderColor) else rounded(ctx, 999f, bg))
    }

    /** 속도 등급 배지(빠름/보통/느림) — 색은 UiTheme.gradeColors. */
    fun gradeChip(ctx: Context, grade: VpnSpeedGrade): TextView {
        val (bg, fg) = UiTheme.gradeColors(grade)
        return chip(ctx, grade.label, fg, bg)
    }

    /** 상태 인디케이터 점. */
    fun dot(ctx: Context, sizeDp: Float, color: Int): View {
        return View(ctx).apply {
            setBackground(oval(ctx, color))
        }.also {
            it.layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
        }
    }

    fun divider(ctx: Context, topDp: Float = 10f, bottomDp: Float = 10f): View {
        return View(ctx).apply {
            setBackgroundColor(UiTheme.BORDER)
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
        val value = text(ctx, "—", 19f, valueColor, bold = true, mono = false).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val name = text(ctx, label, 10f, UiTheme.ON_GRADIENT_FAINT)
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

    /**
     * v1.31: 입체 다크 글래스 패널 — 어두운 청록 그라디언트 + 유리 테두리 + 깊은 그림자.
     * HUD·서버 대시보드·하단 탭바처럼 “고급” 느낌이 필요한 곳에 쓴다.
     */
    fun glassCard(
        ctx: Context,
        radiusDp: Float = 22f,
        soft: Boolean = false,
        paddingDp: Float = 16f,
        elevationDp: Float = 7f
    ): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = glassDrawable(ctx, radiusDp, soft)
            elevation = dp(ctx, elevationDp).toFloat()
            clipToOutline = false
            setPadding(dp(ctx, paddingDp), dp(ctx, paddingDp - 1f), dp(ctx, paddingDp), dp(ctx, paddingDp))
        }
    }

    /** 입체 다크 글래스 배경 그라디언트(위쪽 하이라이트 보더 포함). */
    fun glassDrawable(ctx: Context, radiusDp: Float = 22f, soft: Boolean = false): GradientDrawable {
        val colors = UiTheme.glassGradient(soft)
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setStroke(dp(ctx, 1f), UiTheme.GLASS_STROKE)
        }
    }

    /** v1.31: 금유리 위 보조 패널(이미 glassCard 안에 놓는 반투명 박스). */
    fun glassInner(ctx: Context, radiusDp: Float = 14f): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, radiusDp, 0x33000000, 1f, 0x26FFFFFF)
        }
    }
}
