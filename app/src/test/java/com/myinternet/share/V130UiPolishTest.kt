package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.30 화면 고급화·기능 보강용 순수 로직 테스트.
 *  - 상태별 그라디언트/칩/본문 색 대비(WCAG)
 *  - 후보 목록 필터·개수·요약
 *  - 지연 연결 취소 토큰(RequestGate)
 *  - 히어로 "최근 성공/실패" 한 줄
 */
class V130UiPolishTest {

    private fun ovpn(ip: String, port: Int = 443, proto: String = "tcp"): String = """
        client
        dev tun
        proto $proto
        remote $ip $port
        <ca>
        -----BEGIN CERTIFICATE-----
        AAAA
        -----END CERTIFICATE-----
        </ca>
    """.trimIndent()

    private fun probe(
        ip: String,
        latencyMs: Int,
        speedMbps: Double = 100.0,
        handshakeOk: Boolean = true,
        countryShort: String = "US"
    ): ServerProbe {
        val cfg = OvpnConfigParser.parse(ovpn(ip))
        val server = VpnGateServer(
            hostName = "h-$ip", ip = ip, score = 100_000L, pingMs = 20,
            speedBps = (speedMbps * 1_000_000.0).toLong(),
            countryLong = "United States", countryShort = countryShort,
            sessions = 1, uptimeSec = 3600, operator = "", message = "",
            configBase64 = "", ovpn = cfg
        )
        return ServerProbe(server, reachable = true, handshakeOk = handshakeOk, latencyMs = latencyMs, proto = "tcp")
    }

    // ── 1. 색 대비(WCAG) ────────────────────────────────────────────────

    @Test
    fun heroGradientsKeepWhiteTextAboveAaContrast() {
        for (tone in HeroTone.values()) {
            val stops = UiTheme.heroGradient(tone)
            assertTrue("$tone 그라디언트는 2개 이상 정지점", stops.size >= 2)
            for (stop in stops) {
                val ratio = UiTheme.contrastRatio(UiTheme.ON_GRADIENT, stop)
                assertTrue("$tone 정지점 대비 ${"%.2f".format(ratio)} < 4.5", ratio >= 4.5)
                val dimRatio = UiTheme.contrastRatio(
                    UiTheme.compositeOver(UiTheme.ON_GRADIENT_FAINT, stop), stop
                )
                assertTrue("$tone 보조 글자 대비 ${"%.2f".format(dimRatio)} < 4.5", dimRatio >= 4.5)
                // 히어로 위 칩·버튼(검정 반투명) 위 흰 글씨도 대비를 지킨다.
                val chipBack = UiTheme.compositeOver(UiTheme.HERO_CHIP_BG, stop)
                val chipRatio = UiTheme.contrastRatio(UiTheme.ON_GRADIENT, chipBack)
                assertTrue("$tone 칩 대비 ${"%.2f".format(chipRatio)} < 4.5", chipRatio >= 4.5)
                val btnBack = UiTheme.compositeOver(UiTheme.HERO_BUTTON_BG, stop)
                val btnRatio = UiTheme.contrastRatio(UiTheme.ON_GRADIENT, btnBack)
                assertTrue("$tone 버튼 대비 ${"%.2f".format(btnRatio)} < 4.5", btnRatio >= 4.5)
            }
        }
    }

    @Test
    fun heroGradientIsDefensiveCopyPerTone() {
        val a = UiTheme.heroGradient(HeroTone.IDLE)
        a[0] = 0
        val b = UiTheme.heroGradient(HeroTone.IDLE)
        assertTrue(b[0] != 0)
        // 톤이 다르면 그라디언트도 달라야 상태 구분이 된다.
        val distinct = HeroTone.values().map { UiTheme.heroGradient(it).toList() }.distinct().size
        assertEquals(HeroTone.values().size, distinct)
    }

    @Test
    fun heroIndicatorDotsAreVisibleOnTheirGradients() {
        for (tone in HeroTone.values()) {
            for (stop in UiTheme.heroGradient(tone)) {
                val ratio = UiTheme.contrastRatio(UiTheme.dotColor(tone), stop)
                assertTrue("$tone 점 대비 ${"%.2f".format(ratio)} < 3.0", ratio >= 3.0)
            }
        }
        assertTrue(UiTheme.tonePulses(HeroTone.CONNECTING))
        assertFalse(UiTheme.tonePulses(HeroTone.CONNECTED))
        assertFalse(UiTheme.tonePulses(HeroTone.IDLE))
    }

    @Test
    fun bodyTextColorsMeetAaOnSurfaceAndBackground() {
        for (fg in listOf(UiTheme.INK, UiTheme.INK_DIM, UiTheme.INK_FAINT)) {
            for (bg in listOf(UiTheme.SURFACE, UiTheme.BG, UiTheme.SURFACE_SOFT)) {
                val ratio = UiTheme.contrastRatio(fg, bg)
                assertTrue("본문 대비 ${"%.2f".format(ratio)} < 4.5", ratio >= 4.5)
            }
        }
        for (fg in listOf(UiTheme.ACCENT, UiTheme.ACCENT_DARK, UiTheme.OK, UiTheme.WARN, UiTheme.FAIL, UiTheme.IDLE)) {
            val ratio = UiTheme.contrastRatio(fg, UiTheme.SURFACE)
            assertTrue("강조색 대비 ${"%.2f".format(ratio)} < 4.5", ratio >= 4.5)
        }
    }

    @Test
    fun chipsAndGradeBadgesMeetAaContrast() {
        for (grade in VpnSpeedGrade.values()) {
            val (bg, fg) = UiTheme.gradeColors(grade)
            assertTrue("$grade 배지 대비 < 4.5", UiTheme.contrastRatio(fg, bg) >= 4.5)
        }
        // 등급마다 색이 달라야 빠름/보통/느림이 한눈에 구분된다.
        val distinct = VpnSpeedGrade.values().map { UiTheme.gradeColors(it) }.distinct().size
        assertEquals(3, distinct)

        for (tone in HeroTone.values()) {
            val (bg, fg) = UiTheme.toneChipColors(tone)
            assertTrue("$tone 상태 칩 대비 < 4.5", UiTheme.contrastRatio(fg, bg) >= 4.5)
        }
    }

    // ── 2. 후보 목록 필터 ────────────────────────────────────────────────

    @Test
    fun candidateFilterKeepsSpeedOrderAndCountsGrades() {
        val fast = probe("1.1.1.1", latencyMs = 50, speedMbps = 30.0)
        val normal = probe("2.2.2.2", latencyMs = 150, speedMbps = 10.0)
        val slowLatency = probe("3.3.3.3", latencyMs = 350, speedMbps = 50.0)
        val slowSpeed = probe("4.4.4.4", latencyMs = 100, speedMbps = 4.0)
        val fastNoHandshake = probe("5.5.5.5", latencyMs = 60, speedMbps = 25.0, handshakeOk = false)
        val list = listOf(fast, normal, slowLatency, slowSpeed, fastNoHandshake)

        assertEquals(list, TempCandidateFilter.apply(list, TempGradeFilter.ALL))
        assertEquals(listOf(fast, fastNoHandshake), TempCandidateFilter.apply(list, TempGradeFilter.FAST))
        assertEquals(listOf(normal), TempCandidateFilter.apply(list, TempGradeFilter.NORMAL))
        assertEquals(listOf(slowLatency, slowSpeed), TempCandidateFilter.apply(list, TempGradeFilter.SLOW))
        assertEquals(listOf(fast, normal, slowLatency, slowSpeed), TempCandidateFilter.apply(list, TempGradeFilter.HANDSHAKE))

        val counts = TempCandidateFilter.counts(list)
        assertEquals(2, counts[VpnSpeedGrade.FAST])
        assertEquals(1, counts[VpnSpeedGrade.NORMAL])
        assertEquals(2, counts[VpnSpeedGrade.SLOW])
        assertEquals("빠름 2 · 보통 1 · 느림 2", TempCandidateFilter.summary(list))

        assertEquals(5, TempCandidateFilter.filterCount(list, TempGradeFilter.ALL))
        assertEquals(4, TempCandidateFilter.filterCount(list, TempGradeFilter.HANDSHAKE))
        assertEquals(2, TempCandidateFilter.filterCount(list, TempGradeFilter.FAST))
        assertEquals(0, TempCandidateFilter.filterCount(emptyList(), TempGradeFilter.FAST))
    }

    @Test
    fun candidateFilterOnEmptyListIsEmptyAndSummaryZeroes() {
        assertTrue(TempCandidateFilter.apply(emptyList(), TempGradeFilter.FAST).isEmpty())
        assertEquals("빠름 0 · 보통 0 · 느림 0", TempCandidateFilter.summary(emptyList()))
    }

    // ── 3. 지연 연결 취소 토큰 ──────────────────────────────────────────

    @Test
    fun requestGateInvalidatesStaleDelayedWork() {
        val gate = RequestGate()
        val first = gate.next()
        assertTrue(gate.isCurrent(first))

        // 새 요청이 들어오면 이전 토큰은 무효
        val second = gate.next()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))

        // [연결 끊기] 같은 취소 — 어떤 토큰도 유효하지 않다
        gate.cancel()
        assertFalse(gate.isCurrent(second))
        assertFalse(gate.isCurrent(first))
        assertEquals(0, gate.current())
        assertFalse(gate.isCurrent(0))

        // 이후 새 토큰은 다시 유효
        val third = gate.next()
        assertTrue(gate.isCurrent(third))
    }

    // ── 4. 최근 성공/실패 한 줄 ──────────────────────────────────────────

    @Test
    fun recentEventShowsSuccessForActiveConnection() {
        val temp = RecentEventLogic.compose(
            vpnError = "이전 실패", openVpnError = "", tempError = "",
            vpnConnected = false, tempConnected = true, wireGuardOn = false, serverOn = false, coreAlive = false
        )
        assertEquals(RecentKind.SUCCESS, temp.kind)
        assertTrue(temp.text.contains("임시 OpenVPN"))

        val vpn = RecentEventLogic.compose(
            vpnError = "", openVpnError = "", tempError = "옛 실패",
            vpnConnected = true, tempConnected = false, wireGuardOn = false, serverOn = false, coreAlive = true
        )
        assertEquals(RecentKind.SUCCESS, vpn.kind)
        assertTrue(vpn.text.contains("VPN"))

        val wg = RecentEventLogic.compose("", "", "", false, false, true, false, false)
        assertEquals(RecentKind.SUCCESS, wg.kind)
        assertTrue(wg.text.contains("WireGuard"))

        val srv = RecentEventLogic.compose("", "", "", false, false, false, true, false)
        assertEquals(RecentKind.SUCCESS, srv.kind)
        assertTrue(srv.text.contains("핫스팟 서버"))
    }

    @Test
    fun recentEventShowsFailureReasonWhenNothingConnected() {
        val vpnFail = RecentEventLogic.compose(
            vpnError = "VPN 인터페이스 생성 실패", openVpnError = "", tempError = "",
            vpnConnected = false, tempConnected = false, wireGuardOn = false, serverOn = false, coreAlive = false
        )
        assertEquals(RecentKind.FAILURE, vpnFail.kind)
        assertTrue(vpnFail.text.startsWith("최근 실패"))
        assertTrue(vpnFail.text.contains("VPN 인터페이스 생성 실패"))

        val ovpnFail = RecentEventLogic.compose("", "인증 실패", "", false, false, false, false, false)
        assertEquals(RecentKind.FAILURE, ovpnFail.kind)
        assertTrue(ovpnFail.text.contains("인증 실패"))

        val tempFail = RecentEventLogic.compose("", "", "열리는 서버를 찾지 못했습니다", false, false, false, false, false)
        assertEquals(RecentKind.FAILURE, tempFail.kind)
        assertTrue(tempFail.text.contains("열리는 서버"))

        // 너무 긴 이유는 80자로 줄인다.
        val long = RecentEventLogic.compose("x".repeat(200), "", "", false, false, false, false, false)
        assertTrue(long.text.length < 100)
    }

    @Test
    fun recentEventShowsPreparedOrNone() {
        val prepared = RecentEventLogic.compose("", "", "", false, false, false, false, coreAlive = true)
        assertEquals(RecentKind.SUCCESS, prepared.kind)
        assertTrue(prepared.text.contains("내장 우회"))

        val none = RecentEventLogic.compose("", "", "", false, false, false, false, coreAlive = false)
        assertEquals(RecentKind.NONE, none.kind)
        assertEquals("최근 이벤트 없음", none.text)
    }
}
