package com.myinternet.share

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * v1.30: 화면 고급화 테마 — 팔레트·상태별 그라디언트·대비 계산.
 *
 * 안드로이드 API 에 기대지 않는 순수 Kotlin 이라 JVM 단위 테스트로 검증한다.
 * (흰 글씨가 올라가는 모든 그라디언트 정지점은 흰색 대비 4.5:1 이상,
 *  본문 글자색은 표면(SURFACE)·배경(BG) 모두에서 4.5:1 이상이 되도록 고른 값이다.)
 */
enum class HeroTone {
    IDLE,        // 꺼짐 / 대기
    CONNECTING,  // 연결 중 (주황 계열, 점멸 인디케이터)
    CONNECTED,   // 이 폰 보호 VPN · 핫스팟 클라이언트 연결됨 (초록)
    TEMP_VPN,    // 차단 우회용 임시 OpenVPN 연결됨 (보라)
    ERROR,       // 실패 · 오류 (붉은색)
    WIREGUARD,   // WireGuard 연결됨 (자주)
    SERVER       // 핫스팟 서버 실행 중 (파랑)
}

object UiTheme {
    // ── 라이트 클린 표면 팔레트 ──────────────────────────────────────────
    const val BG = 0xFFEEF1F6.toInt()
    const val SURFACE = 0xFFFFFFFF.toInt()
    const val SURFACE_SOFT = 0xFFF5F8FB.toInt()
    const val BORDER = 0xFFE1E7EF.toInt()
    const val INK = 0xFF16202C.toInt()
    const val INK_DIM = 0xFF4F5D6B.toInt()
    const val INK_FAINT = 0xFF5F6B78.toInt()
    const val ACCENT = 0xFF0E6E73.toInt()
    const val ACCENT_DARK = 0xFF0B4F5C.toInt()
    const val NAVY = 0xFF12304F.toInt()
    const val NAVY_DEEP = 0xFF0B2239.toInt()
    const val OK = 0xFF15704E.toInt()
    const val WARN = 0xFF8F5200.toInt()
    const val FAIL = 0xFFC62828.toInt()
    const val IDLE = 0xFF5B6875.toInt()

    // ── 어두운 그라디언트 위 글자(흰색 계열) ─────────────────────────────
    // 0.9 알파까지 올려야 그라디언트의 가장 밝은 끝(청록·파랑) 위에서도 흰 글씨 대비 4.5:1 을 넘는다.
    const val ON_GRADIENT = 0xFFFFFFFF.toInt()
    const val ON_GRADIENT_DIM = 0xF0FFFFFF.toInt()
    const val ON_GRADIENT_FAINT = 0xE6FFFFFF.toInt()
    // 히어로 위 칩·버튼은 흰색 반투명 대신 검정 반투명을 써서 흰 글씨 대비를 오히려 높인다.
    const val HERO_CHIP_BG = 0x33000000
    const val HERO_BUTTON_BG = 0x26000000

    // ── v1.31: 다크 글래스 HUD · 하단 탭바 팔레트 ───────────────────────
    const val GLASS_TOP = 0xFF0C1A2B.toInt()
    const val GLASS_BOTTOM = 0xFF16324A.toInt()
    const val GLASS_SOFT_TOP = 0xFF12283E.toInt()
    const val GLASS_SOFT_BOTTOM = 0xFF1B3B58.toInt()
    const val GLASS_STROKE = 0x40FFFFFF
    const val GLASS_TEXT = 0xFFFFFFFF.toInt()
    const val GLASS_TEXT_DIM = 0xE6FFFFFF.toInt()
    const val GLASS_ACCENT = 0xFF6BF0E0.toInt()
    const val NAV_TOP = 0xFF0A1624.toInt()
    const val NAV_BOTTOM = 0xFF10283C.toInt()
    const val NAV_TEXT = 0xFFD7E3EE.toInt()
    const val NAV_ACTIVE_TOP = 0xFF0E6E73.toInt()
    const val NAV_ACTIVE_BOTTOM = 0xFF0B4F5C.toInt()

    // ── 칩 / 배지 토큰 ──────────────────────────────────────────────────
    const val CHIP_BG = 0xFFE7EDF4.toInt()
    const val CHIP_FG = 0xFF0B4F5C.toInt()
    const val VIOLET_BG = 0xFFEDE7F6.toInt()
    const val VIOLET_FG = 0xFF4A148C.toInt()
    const val OK_BG = 0xFFE2F4EB.toInt()
    const val OK_FG = 0xFF0E5A3E.toInt()
    const val WARN_BG = 0xFFFFF3E0.toInt()
    const val WARN_FG = 0xFF7A4300.toInt()
    const val FAIL_BG = 0xFFFBE9E9.toInt()
    const val FAIL_FG = 0xFF9B1C1C.toInt()

    private val HERO_STOPS: Map<HeroTone, IntArray> = mapOf(
        HeroTone.IDLE to intArrayOf(0xFF12304F.toInt(), 0xFF0E6E73.toInt()),
        HeroTone.CONNECTING to intArrayOf(0xFF6B3A00.toInt(), 0xFF9A5200.toInt()),
        HeroTone.CONNECTED to intArrayOf(0xFF0A3B2D.toInt(), 0xFF127A57.toInt()),
        HeroTone.TEMP_VPN to intArrayOf(0xFF2E1466.toInt(), 0xFF5B32C2.toInt()),
        HeroTone.ERROR to intArrayOf(0xFF4A0F16.toInt(), 0xFF8E1B25.toInt()),
        HeroTone.WIREGUARD to intArrayOf(0xFF2C1A54.toInt(), 0xFF5B3F91.toInt()),
        HeroTone.SERVER to intArrayOf(0xFF0C2A56.toInt(), 0xFF1565C0.toInt())
    )

    /** 상태별 히어로 그라디언트(왼쪽 위 → 오른쪽 아래). 호출한 쪽이 수정해도 원본은 유지. */
    fun heroGradient(tone: HeroTone): IntArray = HERO_STOPS.getValue(tone).copyOf()

    /** 히어로 위 칩·버튼 배경이 그라디언트와 합성된 실제 색. */
    fun heroChipBackdrop(stop: Int): Int = compositeOver(HERO_CHIP_BG, stop)

    /** 상태 인디케이터 점 색 — 어두운 그라디언트 위에서도 잘 보이도록 밝은 계열. */
    fun dotColor(tone: HeroTone): Int = when (tone) {
        HeroTone.IDLE -> 0xFFB6C6D6.toInt()
        HeroTone.CONNECTING -> 0xFFFFD27A.toInt()
        HeroTone.CONNECTED -> 0xFF8BF0B8.toInt()
        HeroTone.TEMP_VPN -> 0xFFD9C2FF.toInt()
        HeroTone.ERROR -> 0xFFFFB4B4.toInt()
        HeroTone.WIREGUARD -> 0xFFD1BFFF.toInt()
        HeroTone.SERVER -> 0xFFB3D4FF.toInt()
    }

    /** 연결 중일 때만 점을 깜빡여 진행 중임을 보여준다. */
    fun tonePulses(tone: HeroTone): Boolean = tone == HeroTone.CONNECTING

    /** v1.31: 연결된 상태에서 천천히 숨쉬는 펄스(글로우)를 줄 톤. */
    fun toneBreathes(tone: HeroTone): Boolean = when (tone) {
        HeroTone.CONNECTED, HeroTone.TEMP_VPN, HeroTone.WIREGUARD, HeroTone.SERVER -> true
        else -> false
    }

    /** v1.31: 다크 글래스 패널 그라디언트(위 → 아래). */
    fun glassGradient(soft: Boolean = false): IntArray =
        if (soft) intArrayOf(GLASS_SOFT_TOP, GLASS_SOFT_BOTTOM)
        else intArrayOf(GLASS_TOP, GLASS_BOTTOM)

    /** v1.31: 하단 탭바 금유리 그라디언트. */
    fun navGradient(): IntArray = intArrayOf(NAV_TOP, NAV_BOTTOM)

    /** v1.31: 선택된 탭 알약 그라디언트. */
    fun navActiveGradient(): IntArray = intArrayOf(NAV_ACTIVE_TOP, NAV_ACTIVE_BOTTOM)

    /** 속도 등급 배지 색: (배경, 글자). */
    fun gradeColors(grade: VpnSpeedGrade): Pair<Int, Int> = when (grade) {
        VpnSpeedGrade.FAST -> 0xFFDDF5E7.toInt() to 0xFF0B5A33.toInt()
        VpnSpeedGrade.NORMAL -> 0xFFFFF1DC.toInt() to 0xFF8A4B00.toInt()
        VpnSpeedGrade.SLOW -> 0xFFFDE3E3.toInt() to 0xFF9B1C1C.toInt()
    }

    /** 연결 상태 칩 색: (배경, 글자). tone 에 맞춘 부드러운 배지. */
    fun toneChipColors(tone: HeroTone): Pair<Int, Int> = when (tone) {
        HeroTone.IDLE -> 0xFFE9EEF4.toInt() to INK_DIM
        HeroTone.CONNECTING -> WARN_BG to WARN_FG
        HeroTone.CONNECTED -> OK_BG to OK_FG
        HeroTone.TEMP_VPN -> VIOLET_BG to VIOLET_FG
        HeroTone.ERROR -> FAIL_BG to FAIL_FG
        HeroTone.WIREGUARD -> 0xFFEFE8FA.toInt() to 0xFF4A2C86.toInt()
        HeroTone.SERVER -> 0xFFE3EDFB.toInt() to 0xFF134A8E.toInt()
    }

    /** WCAG 2.1 상대 휘도(0=검정, 1=흰색). */
    fun relativeLuminance(argb: Int): Double {
        val r = ((argb shr 16) and 0xFF) / 255.0
        val g = ((argb shr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        fun lin(c: Double): Double =
            if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
    }

    /** 반투명 글자색(fg)을 배경(bg) 위에 합성한 실제 색(알파=255). */
    fun compositeOver(fg: Int, bg: Int): Int {
        val a = ((fg ushr 24) and 0xFF) / 255.0
        if (a >= 1.0) return fg
        fun ch(shift: Int): Int {
            val f = (fg shr shift) and 0xFF
            val b = (bg shr shift) and 0xFF
            return (f * a + b * (1.0 - a)).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** WCAG 대비율(1.0 ~ 21.0). */
    fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val hi = max(la, lb)
        val lo = min(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }
}
