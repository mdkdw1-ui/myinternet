package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.26 IP 대역(/16) 다양성 선별 테스트. */
class VpnGateSelectorDiversityTest {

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

    private fun server(ip: String, score: Long, speedBps: Long = 1_000_000L): VpnGateServer =
        VpnGateServer(
            hostName = "h-$ip", ip = ip, score = score, pingMs = 20, speedBps = speedBps,
            countryLong = "Japan", countryShort = "JP", sessions = 1, uptimeSec = 3600,
            operator = "", message = "", configBase64 = "",
            ovpn = OvpnConfigParser.parse(ovpn(ip))
        )

    @Test
    fun prefix16ExtractsFirstTwoOctetsAndFallsBackForNonIpv4() {
        assertEquals("219.100", VpnGateSelector.prefix16("219.100.37.55"))
        assertEquals("219.100", VpnGateSelector.prefix16(" 219.100.99.1 "))
        assertEquals("10.0", VpnGateSelector.prefix16("10.0.0.1"))
        assertEquals("different.example", VpnGateSelector.prefix16("Different.Example"))
    }

    @Test
    fun selectTopSpreadsDistinctPrefix16BeforeRepeatingSameBlock() {
        // 219.100.37.* (츠쿠바대 공용 대역) 20개가 점수 최상위, 다른 /16 대역 5개가 그 아래.
        val servers = ArrayList<VpnGateServer>()
        for (i in 1..20) servers += server("219.100.37.$i", score = 10_000_000L - i)
        servers += server("130.158.75.10", score = 500_000L)
        servers += server("131.158.76.10", score = 400_000L)
        servers += server("203.0.113.5", score = 300_000L)
        servers += server("198.51.100.7", score = 200_000L)
        servers += server("192.0.2.9", score = 100_000L)

        val top = VpnGateSelector.selectTop(servers, 50)
        assertEquals(25, top.size)

        // 1라운드: 서로 다른 /16 6개가 먼저 와야 한다 (가장 높은 219.100.37.1 포함).
        val firstRound = top.take(6)
        assertEquals(6, firstRound.map { VpnGateSelector.prefix16(it.ip) }.distinct().size)
        assertEquals("219.100.37.1", top[0].ip)

        // 다른 5개 대역은 모두 219.100.37.* 의 두 번째 서버보다 앞에 온다.
        for (i in 1..5) assertTrue(top[i].ip.startsWith("219.100.37.").not())

        // 2라운드: 219.100.37.* 의 두 번째 서버가 7번째에 오고,
        // 그 뒤에야 같은 대역의 3번째(219.100.37.3)가 온다.
        assertEquals("219.100.37.2", top[6].ip)
        assertEquals("219.100.37.3", top[7].ip)
        // 219.100.37.* 는 앞 6자리에서 1개만 차지한다.
        assertEquals(1, top.take(6).count { it.ip.startsWith("219.100.37.") })

        // 두 대역에 모두 여러 대가 있으면 1라운드 → 2라운드로 번갈아 나온다.
        val a = (1..5).map { "10.1.$it.1" }
        val b = (1..3).map { "10.2.$it.1" }
        val mixed = VpnGateSelector.diversifyByPrefix16(a + b) { VpnGateSelector.prefix16(it) }
        assertEquals(listOf("10.1.1.1", "10.2.1.1", "10.1.2.1", "10.2.2.1"), mixed.take(4))
    }

    @Test
    fun selectTopStillReturnsLimitAndNeverPlacesThreeOfSamePrefixBeforeOthers() {
        val servers = ArrayList<VpnGateServer>()
        // 한 /16 대역에 40개, 다른 /16 에 10개 (모두 점수로는 앞 대역이 높음).
        for (i in 1..40) servers += server("219.100.37.$i", score = 9_000_000L - i)
        for (i in 1..10) servers += server("1.2.$i.1", score = 1000L - i)

        val top = VpnGateSelector.selectTop(servers, 50)
        assertEquals(50, top.size)
        assertEquals(40 + 10, top.size)

        // 다른 대역 10개의 첫 라운드(1.2.*)가 나오기 전에 219.100.37.* 가 3번째로 나오면 안 된다.
        val idxFirstOther = top.indexOfFirst { it.ip.startsWith("1.2.") }
        val tsukubaBeforeOther = top.take(idxFirstOther).count { it.ip.startsWith("219.100.37.") }
        assertTrue("다른 대역이 나오기 전 같은 /16 이 2개를 넘었다", tsukubaBeforeOther <= 2)

        // 50개 안에 다른 대역의 첫 라운드(10개)는 모두 포함돼야 한다.
        assertEquals(10, top.count { it.ip.startsWith("1.2.") })
    }

    @Test
    fun diversifyByPrefix16LimitsAndOrderIsStableWhenSinglePrefix() {
        val items = (1..5).map { "10.0.0.$it" }
        val out = VpnGateSelector.diversifyByPrefix16(items) { VpnGateSelector.prefix16(it) }
        assertEquals(items, out) // 한 대역뿐이면 원래 순서 그대로

        val limited = VpnGateSelector.diversifyByPrefix16(items, limit = 3) { VpnGateSelector.prefix16(it) }
        assertEquals(listOf("10.0.0.1", "10.0.0.2", "10.0.0.3"), limited)

        assertEquals(emptyList<String>(), VpnGateSelector.diversifyByPrefix16(items, limit = 0) { it })
    }

    @Test
    fun rankUsableSpreadsPrefix16AcrossHandshakeVerifiedCandidates() {
        fun probe(ip: String, latency: Int): ServerProbe {
            val s = server(ip, score = 1_000_000L)
            return ServerProbe(s, reachable = true, handshakeOk = true, latencyMs = latency, proto = "tcp")
        }
        // 가장 빠른(점수 높은) 후보 8개가 모두 219.100.37.*, 그 뒤에 다른 대역 3개.
        val probes = ArrayList<ServerProbe>()
        for (i in 1..8) probes += probe("219.100.37.$i", latency = 10 + i)
        probes += probe("130.158.75.10", latency = 80)
        probes += probe("203.0.113.5", latency = 90)
        probes += probe("198.51.100.7", latency = 100)

        val ranked = OpenVpnProbe.rankUsable(probes)
        assertEquals(11, ranked.size)
        val top4 = ranked.take(4).map { VpnGateSelector.prefix16(it.server.ip) }
        assertEquals(4, top4.distinct().size)
        assertEquals("219.100", top4[0])
        // 앞 4개 안에 219.100.37.* 는 1개만
        assertEquals(1, ranked.take(4).count { it.server.ip.startsWith("219.100.37.") })
    }
}
