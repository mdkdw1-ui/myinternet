package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.28 미국(US) 우선 · 비주류 국가 라운드로빈 · JP 후순위(prefer_us) 단위 테스트. */
class VpnGateSelectorUsPriorityTest {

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
        score: Long,
        countryLong: String,
        countryShort: String,
        speedBps: Long = 1_000_000L,
        pingMs: Int = 20
    ): VpnGateServer =
        VpnGateServer(
            hostName = "h-$ip", ip = ip, score = score, pingMs = pingMs, speedBps = speedBps,
            countryLong = countryLong, countryShort = countryShort, sessions = 1, uptimeSec = 3600,
            operator = "", message = "", configBase64 = "",
            ovpn = OvpnConfigParser.parse(ovpn(ip))
        )

    private fun us(ip: String, score: Long): VpnGateServer = server(ip, score, "United States", "US")
    private fun jp(ip: String, score: Long): VpnGateServer = server(ip, score, "Japan", "JP")
    private fun kr(ip: String, score: Long): VpnGateServer = server(ip, score, "Korea, Republic of", "KR")
    private fun other(ip: String, score: Long, short: String, long: String): VpnGateServer =
        server(ip, score, long, short)

    @Test
    fun isUsAndIsJapaneseMatchCodeAndCountryName() {
        assertTrue(VpnGateSelector.isUs(us("45.1.1.1", 1L)))
        assertTrue(VpnGateSelector.isUs(server("45.1.1.2", 1L, "United States", "")))
        assertTrue(VpnGateSelector.isUs(server("45.1.1.3", 1L, "united states of america", "us")))
        assertFalse(VpnGateSelector.isUs(jp("133.1.1.1", 1L)))
        assertFalse(VpnGateSelector.isUs(other("5.1.1.1", 1L, "DE", "Germany")))

        assertTrue(VpnGateSelector.isJapanese(jp("133.1.1.1", 1L)))
        assertTrue(VpnGateSelector.isJapanese(server("133.1.1.2", 1L, "Japan", "")))
        assertTrue(VpnGateSelector.isJapanese(server("133.1.1.3", 1L, "japan", "jp")))
        assertFalse(VpnGateSelector.isJapanese(us("45.1.1.1", 1L)))
        assertFalse(VpnGateSelector.isJapanese(other("5.1.1.1", 1L, "DE", "Germany")))
    }

    @Test
    fun wellKnownSharedJpPrefixDetects219100And130158Only() {
        assertTrue(VpnGateSelector.isWellKnownSharedJpPrefix("219.100.37.5"))
        assertTrue(VpnGateSelector.isWellKnownSharedJpPrefix("130.158.75.35"))
        assertFalse(VpnGateSelector.isWellKnownSharedJpPrefix("133.1.1.1"))
        assertFalse(VpnGateSelector.isWellKnownSharedJpPrefix("45.1.1.1"))
    }

    @Test
    fun preferUsOrdersUsFirstThenOtherCountriesRoundRobinThenJapanLast() {
        // 일부러 JP(츠쿠바대 공용)와 KR 점수를 가장 높게 두어, 예전 점수순이면 JP가 앞을 차지하는 상황.
        val servers = ArrayList<VpnGateServer>()
        for (i in 1..3) servers += jp("219.100.37.$i", 9_000_000L - i)
        servers += jp("133.1.1.1", 8_000_000L)
        servers += jp("133.2.1.1", 7_900_000L)
        servers += kr("1.1.1.1", 9_500_000L) // excludeKr=true 로 제외돼야 함
        servers += kr("1.1.1.2", 9_400_000L)
        // 그 외 나라(점수가 제각각): DE 3개, NL 2개, RO 1개
        servers += other("5.1.1.1", 600_000L, "DE", "Germany")
        servers += other("5.1.1.2", 590_000L, "DE", "Germany")
        servers += other("5.2.1.1", 580_000L, "DE", "Germany")
        servers += other("6.1.1.1", 500_000L, "NL", "Netherlands")
        servers += other("6.2.1.1", 490_000L, "NL", "Netherlands")
        servers += other("7.1.1.1", 400_000L, "RO", "Romania")
        // 미국 3개 (다른 나라보다 점수는 낮지만 preferUs=true 면 최우선)
        servers += us("45.1.1.1", 100_000L)
        servers += us("45.2.1.1", 90_000L)
        servers += us("45.1.2.1", 80_000L)

        val top = VpnGateSelector.selectTop(servers, 150, excludeKr = true, preferUs = true)
        assertEquals(14, top.size)
        assertFalse("excludeKr=true 인데 KR 서버가 남았다", top.any { VpnGateSelector.isKorean(it) })

        // 1순위: 미국(US) — 품질 순 + /16 대역 다양성 (45.1 → 45.2 → 45.1 두 번째)
        assertEquals(listOf("45.1.1.1", "45.2.1.1", "45.1.2.1"), top.take(3).map { it.ip })

        // 2순위: 그 외 나라 — 국가별 라운드로빈 (DE → NL → RO → DE → NL → DE)
        assertEquals(
            listOf("5.1.1.1", "6.1.1.1", "7.1.1.1", "5.2.1.1", "6.2.1.1", "5.1.1.2"),
            top.subList(3, 9).map { it.ip }
        )

        // 3순위: JP — 일반 대역 먼저, 유명 공용 대역(219.100.*)은 맨 뒤
        assertEquals(
            listOf("133.1.1.1", "133.2.1.1", "219.100.37.1", "219.100.37.2", "219.100.37.3"),
            top.subList(9, 14).map { it.ip }
        )
        // 모든 US 가 첫 번째 비US 후보보다 앞에 있고, 모든 JP 가 마지막 US·비주류 국가보다 뒤에 있다.
        val firstNonUs = top.indexOfFirst { !VpnGateSelector.isUs(it) }
        assertTrue(top.take(firstNonUs).all { VpnGateSelector.isUs(it) })
        val firstJp = top.indexOfFirst { VpnGateSelector.isJapanese(it) }
        assertTrue(top.drop(firstJp).all { VpnGateSelector.isJapanese(it) })
    }

    @Test
    fun preferUsFalseKeepsLegacyScoreDiversityOrder() {
        val servers = ArrayList<VpnGateServer>()
        for (i in 1..5) servers += jp("219.100.37.$i", 9_000_000L - i)
        servers += us("45.1.1.1", 100_000L)
        servers += other("5.1.1.1", 50_000L, "DE", "Germany")

        val legacy = VpnGateSelector.selectTop(servers, 150, excludeKr = true)
        val explicitOff = VpnGateSelector.selectTop(servers, 150, excludeKr = true, preferUs = false)
        assertEquals(legacy.map { it.ip }, explicitOff.map { it.ip })
        // 예전(v1.27)처럼 점수 높은 219.100.37.* 가 1위다.
        assertEquals("219.100.37.1", legacy.first().ip)

        // 같은 목록이라도 preferUs=true 면 미국이 1순위로 올라온다.
        val preferred = VpnGateSelector.selectTop(servers, 150, excludeKr = true, preferUs = true)
        assertEquals("45.1.1.1", preferred.first().ip)
        assertTrue(preferred.drop(1).all { !VpnGateSelector.isUs(it) })
    }

    @Test
    fun selectTopWithPreferUsKeepsSharedJpBandBehindRegularJapanEvenWhenOnlyJapanRemains() {
        val servers = listOf(
            jp("219.100.37.1", 9_000_000L),
            jp("219.100.37.2", 8_900_000L),
            jp("133.1.1.1", 100L),
            jp("133.2.1.1", 90L)
        )
        val top = VpnGateSelector.selectTop(servers, 150, excludeKr = true, preferUs = true)
        assertEquals(listOf("133.1.1.1", "133.2.1.1", "219.100.37.1", "219.100.37.2"), top.map { it.ip })
    }

    @Test
    fun roundRobinByCountryInterleavesCountriesAndRespectsLimit() {
        val ranked = listOf(
            "5.1.0.1" to "DE", "5.1.0.2" to "DE", "5.1.0.3" to "DE", "5.1.0.4" to "DE", "5.1.0.5" to "DE",
            "6.1.0.1" to "NL", "6.1.0.2" to "NL", "6.1.0.3" to "NL",
            "7.1.0.1" to "RO", "7.1.0.2" to "RO"
        ).map { (ip, code) -> server(ip, 1L, code, code) }

        val ordered = VpnGateSelector.roundRobinByCountry(ranked) { it }
        assertEquals(
            listOf(
                "5.1.0.1", "6.1.0.1", "7.1.0.1",
                "5.1.0.2", "6.1.0.2", "7.1.0.2",
                "5.1.0.3", "6.1.0.3",
                "5.1.0.4", "5.1.0.5"
            ),
            ordered.map { it.ip }
        )

        val limited = VpnGateSelector.roundRobinByCountry(ranked, limit = 4) { it }
        assertEquals(listOf("5.1.0.1", "6.1.0.1", "7.1.0.1", "5.1.0.2"), limited.map { it.ip })
        assertEquals(emptyList<VpnGateServer>(), VpnGateSelector.roundRobinByCountry(ranked, limit = 0) { it })
    }

    @Test
    fun prioritizeUsFirstWorksOnProbeListAndRespectsLimit() {
        // 품질순으로 이미 정렬된 프로브 목록을 가정 (JP가 위, US가 아래).
        fun probe(s: VpnGateServer): ServerProbe =
            ServerProbe(s, reachable = true, handshakeOk = true, latencyMs = 30, proto = "tcp")

        val probes = listOf(
            probe(jp("219.100.37.1", 9_000_000L)),
            probe(jp("133.1.1.1", 8_000_000L)),
            probe(other("5.1.1.1", 600_000L, "DE", "Germany")),
            probe(other("6.1.1.1", 500_000L, "NL", "Netherlands")),
            probe(us("45.1.1.1", 100_000L)),
            probe(us("45.2.1.1", 90_000L))
        )

        val ordered = VpnGateSelector.prioritizeUsFirst(probes) { it.server }
        assertEquals(
            listOf("45.1.1.1", "45.2.1.1", "5.1.1.1", "6.1.1.1", "133.1.1.1", "219.100.37.1"),
            ordered.map { it.server.ip }
        )

        val limited = VpnGateSelector.prioritizeUsFirst(probes, limit = 3) { it.server }
        assertEquals(listOf("45.1.1.1", "45.2.1.1", "5.1.1.1"), limited.map { it.server.ip })
    }

    @Test
    fun defaultProbeLimitCoversUpTo150Servers() {
        assertEquals(150, VpnGateSelector.DEFAULT_LIMIT)
        val servers = ArrayList<VpnGateServer>()
        for (i in 1..200) {
            val second = (i / 250) + 20
            val third = (i % 250) + 1
            servers += jp("10.$second.$third.1", 1_000L + (200 - i))
        }
        val top = VpnGateSelector.selectTop(servers)
        assertEquals(150, top.size)
    }
}
