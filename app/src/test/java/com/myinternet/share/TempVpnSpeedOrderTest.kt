package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.29 임시 OpenVPN: 속도 빠른 순 체크(rankUsable) · 빠름/보통/느림 등급 판정 · 후보 추출 속도 우선.
 */
class TempVpnSpeedOrderTest {

    private fun ovpn(ip: String, port: Int = 443, proto: String = "tcp"): String = """
        client
        dev tun
        proto $proto
        remote $ip $port
        cipher AES-128-CBC
        <auth-user-pass>
        vpn
        vpn
        </auth-user-pass>
        <ca>
        -----BEGIN CERTIFICATE-----
        AAAA
        -----END CERTIFICATE-----
        </ca>
    """.trimIndent()

    private fun server(
        ip: String,
        speedMbps: Double = 100.0,
        score: Long = 100_000L,
        pingMs: Int = 20,
        countryShort: String = "US",
        countryLong: String = "United States"
    ): VpnGateServer {
        val cfg = OvpnConfigParser.parse(ovpn(ip))
        return VpnGateServer(
            hostName = "h-$ip", ip = ip, score = score, pingMs = pingMs,
            speedBps = (speedMbps * 1_000_000.0).toLong(),
            countryLong = countryLong, countryShort = countryShort,
            sessions = 1, uptimeSec = 3600, operator = "", message = "",
            configBase64 = "", ovpn = cfg
        )
    }

    private fun probe(
        ip: String,
        latencyMs: Int,
        speedMbps: Double = 100.0,
        handshakeOk: Boolean = true,
        reachable: Boolean = true,
        score: Long = 100_000L,
        countryShort: String = "US",
        countryLong: String = "United States"
    ): ServerProbe = ServerProbe(
        server(ip, speedMbps = speedMbps, score = score, countryShort = countryShort, countryLong = countryLong),
        reachable = reachable, handshakeOk = handshakeOk, latencyMs = latencyMs, proto = "tcp"
    )

    // ── 빠름 / 보통 / 느림 등급 판정 ────────────────────────────────────────

    @Test
    fun gradeFastRequiresLowLatencyAndGoodSpeed() {
        assertEquals(VpnSpeedGrade.FAST, SpeedFormat.vpnSpeedGrade(45, 120.0))
        assertEquals(VpnSpeedGrade.FAST, SpeedFormat.vpnSpeedGrade(1, 20.0))
        assertEquals(VpnSpeedGrade.FAST, SpeedFormat.vpnSpeedGrade(120, 20.0))
        assertEquals("빠름", VpnSpeedGrade.FAST.label)

        // 둘 중 하나라도 빠름 기준에 못 미치면 보통
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(121, 20.0))
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(120, 19.9))
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(300, 100.0))
    }

    @Test
    fun gradeSlowWhenLatencyOver300OrSpeedUnder5() {
        assertEquals(VpnSpeedGrade.SLOW, SpeedFormat.vpnSpeedGrade(301, 500.0))
        assertEquals(VpnSpeedGrade.SLOW, SpeedFormat.vpnSpeedGrade(400, 100.0))
        assertEquals(VpnSpeedGrade.SLOW, SpeedFormat.vpnSpeedGrade(40, 4.9))
        assertEquals("느림", VpnSpeedGrade.SLOW.label)

        // 경계값은 느림이 아니다
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(300, 100.0))
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(50, 5.0))
        assertEquals("보통", VpnSpeedGrade.NORMAL.label)
    }

    @Test
    fun gradeHandlesUnknownLatencyOrSpeedSafely() {
        // 측정 전 지연(<=0)은 빠름이 될 수 없다
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(0, 100.0))
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(-1, 100.0))
        // 속도 값이 없으면(0) 속도 조건은 적용하지 않는다
        assertEquals(VpnSpeedGrade.NORMAL, SpeedFormat.vpnSpeedGrade(50, 0.0))
        // 지연이 느림 기준을 넘으면 속도 측정값이 없어도 느림
        assertEquals(VpnSpeedGrade.SLOW, SpeedFormat.vpnSpeedGrade(400, 0.0))
    }

    // ── rankUsable 속도 빠른 순 정렬 ─────────────────────────────────────────

    @Test
    fun rankUsableNeverPutsSlow400msServerBeforeFast40msServer() {
        val slow = probe("45.1.1.1", latencyMs = 400, speedMbps = 100.0, score = 9_000_000L)
        val fast = probe("45.2.2.2", latencyMs = 40, speedMbps = 20.0, score = 1_000L)
        val ranked = OpenVpnProbe.rankUsable(listOf(slow, fast))
        assertEquals(listOf("45.2.2.2", "45.1.1.1"), ranked.map { it.server.ip })
        assertEquals(VpnSpeedGrade.FAST, OpenVpnProbe.speedGradeOf(ranked[0]))
        assertEquals(VpnSpeedGrade.SLOW, OpenVpnProbe.speedGradeOf(ranked[1]))
    }

    @Test
    fun rankUsableOrdersFastThenNormalThenSlowRegardlessOfCountry() {
        val slow = probe("45.3.0.1", latencyMs = 500, speedMbps = 200.0, countryShort = "US", countryLong = "United States")
        val normal = probe("133.1.0.1", latencyMs = 180, speedMbps = 100.0, countryShort = "JP", countryLong = "Japan")
        val fast = probe("198.1.0.1", latencyMs = 45, speedMbps = 50.0, countryShort = "DE", countryLong = "Germany")
        val ranked = OpenVpnProbe.rankUsable(listOf(slow, normal, fast))
        assertEquals(listOf("198.1.0.1", "133.1.0.1", "45.3.0.1"), ranked.map { it.server.ip })
        assertEquals(
            listOf(VpnSpeedGrade.FAST, VpnSpeedGrade.NORMAL, VpnSpeedGrade.SLOW),
            ranked.map { OpenVpnProbe.speedGradeOf(it) }
        )
    }

    @Test
    fun rankUsableWithinSameGradePrefersHigherSpeedScore() {
        // 같은 빠름 등급(지연 <=120, 속도 >=20) 안에서는 지연/속도 종합 점수가 높은 쪽이 먼저
        val a = probe("45.1.0.1", latencyMs = 40, speedMbps = 100.0) // 2500 + 1000 = 3500
        val b = probe("45.2.0.1", latencyMs = 45, speedMbps = 20.0)  // 2222 + 200 = 2422
        assertEquals(3500.0, OpenVpnProbe.speedScoreOf(a), 0.001)
        assertEquals(2422.22, OpenVpnProbe.speedScoreOf(b), 0.01)
        val ranked = OpenVpnProbe.rankUsable(listOf(b, a))
        assertEquals(listOf("45.1.0.1", "45.2.0.1"), ranked.map { it.server.ip })

        // 등급이 다르면 점수가 더 높아 보여도 느림 등급이 앞으로 오지 않는다
        val fastLowSpeed = probe("45.3.0.1", latencyMs = 60, speedMbps = 21.0) // 빠름
        val slowHighSpeed = probe("45.4.0.1", latencyMs = 310, speedMbps = 900.0) // 느림
        val ranked2 = OpenVpnProbe.rankUsable(listOf(slowHighSpeed, fastLowSpeed))
        assertEquals("45.3.0.1", ranked2.first().server.ip)
    }

    @Test
    fun rankUsableStillPrefersHandshakeVerifiedOverReachableOnly() {
        val reachableOnly = probe("45.1.0.1", latencyMs = 10, speedMbps = 200.0, handshakeOk = false)
        val handshake = probe("45.2.0.1", latencyMs = 300, speedMbps = 100.0, handshakeOk = true)
        val ranked = OpenVpnProbe.rankUsable(listOf(reachableOnly, handshake))
        assertEquals(listOf("45.2.0.1"), ranked.map { it.server.ip })
    }

    @Test
    fun rankUsableDiversifiesPrefixesOnlyWithinSameGrade() {
        // 빠름 등급 219.100.* 2개 + 느림 등급 다른 대역 1개 → 대역 다양성이 느림을 앞으로 끌어오지 않는다
        val f1 = probe("219.100.37.1", latencyMs = 20, speedMbps = 100.0)
        val f2 = probe("219.100.37.2", latencyMs = 25, speedMbps = 100.0)
        val s1 = probe("10.9.0.1", latencyMs = 500, speedMbps = 100.0)
        val ranked = OpenVpnProbe.rankUsable(listOf(f1, f2, s1))
        assertEquals("10.9.0.1", ranked.last().server.ip)
        assertTrue(ranked.take(2).all { it.server.ip.startsWith("219.100.37.") })
    }

    // ── selectTop: 후보 150개 추출도 측정 속도 우선 ──────────────────────────

    @Test
    fun selectTopPrefersHigherMeasuredSpeedOverHigherScore() {
        val highScoreSlow = server("45.1.0.1", speedMbps = 5.0, score = 9_000_000L)
        val lowScoreFast = server("45.2.0.1", speedMbps = 300.0, score = 1_000L)
        val top = VpnGateSelector.selectTop(listOf(highScoreSlow, lowScoreFast))
        assertEquals(listOf("45.2.0.1", "45.1.0.1"), top.map { it.ip })
    }

    @Test
    fun selectTopWithPreferUsStillOrdersUsBySpeed() {
        val usSlow = server("45.1.0.1", speedMbps = 10.0, score = 9_000_000L)
        val usFast = server("45.2.0.1", speedMbps = 200.0, score = 1_000L)
        val jp = server("133.1.0.1", speedMbps = 500.0, score = 1_000L, countryShort = "JP", countryLong = "Japan")
        val top = VpnGateSelector.selectTop(listOf(usSlow, usFast, jp), 150, excludeKr = true, preferUs = true)
        assertEquals(listOf("45.2.0.1", "45.1.0.1", "133.1.0.1"), top.map { it.ip })
    }
}
