package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.27 한국 서버 제외(KR) 토글 · VpnGateSelector.excludeKr 단위 테스트. */
class VpnGateSelectorExcludeKrTest {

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
        speedBps: Long = 1_000_000L
    ): VpnGateServer =
        VpnGateServer(
            hostName = "h-$ip", ip = ip, score = score, pingMs = 20, speedBps = speedBps,
            countryLong = countryLong, countryShort = countryShort, sessions = 1, uptimeSec = 3600,
            operator = "", message = "", configBase64 = "",
            ovpn = OvpnConfigParser.parse(ovpn(ip))
        )

    private fun kr(ip: String, score: Long): VpnGateServer =
        server(ip, score, "Korea, Republic of", "KR")

    private fun jp(ip: String, score: Long): VpnGateServer =
        server(ip, score, "Japan", "JP")

    private fun us(ip: String, score: Long): VpnGateServer =
        server(ip, score, "United States", "US")

    @Test
    fun isKoreanMatchesCountryShortAndCountryLongCaseInsensitive() {
        assertTrue(VpnGateSelector.isKorean(kr("1.1.1.1", 1L)))
        assertTrue(VpnGateSelector.isKorean(server("1.1.1.2", 1L, "Korea, Republic of", "")))
        assertTrue(VpnGateSelector.isKorean(server("1.1.1.3", 1L, "South Korea", "")))
        assertTrue(VpnGateSelector.isKorean(server("1.1.1.4", 1L, "korea, republic of", "kr")))
        assertTrue(VpnGateSelector.isKorean(server("1.1.1.5", 1L, "", "kr")))

        assertFalse(VpnGateSelector.isKorean(jp("2.2.2.2", 1L)))
        assertFalse(VpnGateSelector.isKorean(us("3.3.3.3", 1L)))
        assertFalse(VpnGateSelector.isKorean(server("4.4.4.4", 1L, "Kazakhstan", "KZ")))
    }

    @Test
    fun filterOutKoreaRemovesKrServersAndKeepsOthersInOrder() {
        val a = jp("2.2.2.1", 300L)
        val b = kr("1.1.1.1", 500L)
        val c = us("3.3.3.1", 200L)
        val d = server("1.1.1.2", 400L, "Korea, Republic of", "KR")

        val filtered = VpnGateSelector.filterOutKorea(listOf(a, b, c, d))
        assertEquals(listOf(a, c), filtered)
    }

    @Test
    fun selectTopDefaultKeepsKoreanServers() {
        val servers = listOf(kr("1.1.1.1", 900L), jp("2.2.2.1", 800L), us("3.3.1.1", 700L))

        val top = VpnGateSelector.selectTop(servers, 50)
        assertEquals(3, top.size)
        assertTrue(top.any { it.countryShort == "KR" })
        // 기본값(excludeKr = false)과 명시적 false는 같다.
        assertEquals(top.map { it.ip }, VpnGateSelector.selectTop(servers, 50, excludeKr = false).map { it.ip })
    }

    @Test
    fun selectTopWithExcludeKrTrueRemovesAllKoreanServersAndRespectsLimit() {
        val servers = ArrayList<VpnGateServer>()
        // 한국 서버 30개가 점수 최상위, 비한국(일본/미국) 60개가 그 아래.
        for (i in 1..30) servers += kr("1.1.$i.1", 9_000_000L - i)
        for (i in 1..30) servers += jp("2.2.$i.1", 5_000_000L - i)
        for (i in 1..30) servers += us("3.3.$i.1", 4_000_000L - i)

        val top = VpnGateSelector.selectTop(servers, 50, excludeKr = true)
        assertEquals(50, top.size)
        assertFalse("excludeKr=true 인데 한국 서버가 남았다", top.any { VpnGateSelector.isKorean(it) })
        assertTrue(top.all { it.countryShort == "JP" || it.countryShort == "US" })

        // 같은 조건이라도 excludeKr=false면 점수 높은 한국 서버가 상위에 포함된다.
        val withKr = VpnGateSelector.selectTop(servers, 50, excludeKr = false)
        assertEquals(50, withKr.size)
        assertTrue(withKr.any { VpnGateSelector.isKorean(it) })
    }

    @Test
    fun selectTopWithExcludeKrTrueReturnsEmptyWhenOnlyKoreanServersExist() {
        val servers = listOf(kr("1.1.1.1", 900L), kr("1.1.1.2", 800L))

        assertEquals(emptyList<VpnGateServer>(), VpnGateSelector.selectTop(servers, 50, excludeKr = true))
        assertEquals(2, VpnGateSelector.selectTop(servers, 50, excludeKr = false).size)
    }

    @Test
    fun selectTopWithExcludeKrTrueStillDiversifiesPrefix16AmongRemaining() {
        val servers = ArrayList<VpnGateServer>()
        for (i in 1..15) servers += jp("219.100.37.$i", 9_000_000L - i) // 일본 츠쿠바대 공용 대역
        servers += kr("1.1.1.1", 9_500_000L) // 제외돼야 함
        servers += us("130.158.75.10", 500_000L)
        servers += server("203.0.113.5", 400_000L, "Germany", "DE")
        servers += server("198.51.100.7", 300_000L, "Netherlands", "NL")

        val top = VpnGateSelector.selectTop(servers, 50, excludeKr = true)
        assertEquals(18, top.size)
        assertFalse(top.any { VpnGateSelector.isKorean(it) })
        // 1라운드: 서로 다른 /16 대역 4개가 먼저 와야 한다 (219.100.37.* 1개 포함).
        val firstRound = top.take(4)
        assertEquals(4, firstRound.map { VpnGateSelector.prefix16(it.ip) }.distinct().size)
        assertEquals("219.100.37.1", top[0].ip)
        assertEquals(1, firstRound.count { it.ip.startsWith("219.100.37.") })
    }
}
