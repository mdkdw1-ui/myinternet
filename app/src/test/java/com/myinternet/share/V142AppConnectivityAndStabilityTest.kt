package com.myinternet.share

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * v1.42 단위 테스트: "일부 앱 인터넷 안 됨" + "가끔 연결 끊김" 점검·보강.
 *
 *  A. 원격 클라이언트 DNS 개선(DnsTcpFraming): AAAA(IPv6) 질의 감지·빈 응답, 큰 응답 TC 변환,
 *     응답 ID 교체, 캐시 키, answer TTL 파싱, 업스트림 DNS 서버 순서(백업 우선).
 *  B. DnsResponseCache: TTL 저장·만료·TTL 제한·최대 개수·비우기.
 *  C. ClientNetworkPolicy.shouldAllowBypass — 원격 클라이언트만 allowBypass.
 *  D. RecoveryBackoff — 연속 복구 실패 시 0→5→15→30→60초 백오프, 정상 확인 시 초기화.
 *  E. DisconnectLog — 끊김 원인 구분 문구.
 *  F. SplitTunnelText.bypassNotice — 핫스팟 클라이언트 모드 우회 경고(유심 없는 폰은 인터넷 불가).
 *  G. 소스 회귀 검사: Socks5Server(UDP 사망 감시·AAAA·TC·캐시) · BraveVPNService(TProxyIsRunning 감시·
 *     백오프·wake lock 재획득·Wi-Fi 변경에만 재빌드·onTaskRemoved·끊김 원인 로그) · SplitTunnelActivity · MainActivity.
 */
class V142AppConnectivityAndStabilityTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    private fun text(name: String): String = source(name)!!.readText()

    private fun codeLines(name: String): List<String> = text(name).lines().filterNot {
        val t = it.trimStart()
        t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }

    private fun buildGradle(): File? = listOf(
        File("build.gradle.kts"),
        File("app/build.gradle.kts")
    ).firstOrNull { it.isFile }

    // ── DNS 테스트 데이터 ───────────────────────────────────────────────

    private fun dnsQuery(name: String = "www.google.com", type: Int = 1, id: Int = 0x1234): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf((id ushr 8).toByte(), (id and 0xFF).toByte(), 0x01, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        for (label in name.split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
        out.write(byteArrayOf((type ushr 8).toByte(), (type and 0xFF).toByte(), 0x00, 0x01))
        return out.toByteArray()
    }

    private fun questionBytes(q: ByteArray): ByteArray = q.copyOfRange(12, q.size)

    /** answer RR: name pointer(0xC00C) → type, class IN, ttl, rdata. */
    private fun dnsResponse(
        answers: List<Triple<Int, Int, ByteArray>>,
        id: Int = 0x1234,
        question: ByteArray = dnsQuery("www.google.com", 1, id)
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val hdr = ByteArray(12)
        hdr[0] = (id ushr 8).toByte()
        hdr[1] = (id and 0xFF).toByte()
        hdr[2] = 0x81.toByte()
        hdr[3] = 0x80.toByte()
        hdr[4] = 0
        hdr[5] = 1
        hdr[6] = (answers.size ushr 8).toByte()
        hdr[7] = (answers.size and 0xFF).toByte()
        out.write(hdr)
        out.write(questionBytes(question))
        for ((type, ttl, rdata) in answers) {
            out.write(byteArrayOf(0xC0.toByte(), 0x0C))
            out.write(
                byteArrayOf(
                    (type ushr 8).toByte(), (type and 0xFF).toByte(),
                    0x00, 0x01,
                    ((ttl ushr 24) and 0xFF).toByte(), ((ttl ushr 16) and 0xFF).toByte(),
                    ((ttl ushr 8) and 0xFF).toByte(), (ttl and 0xFF).toByte(),
                    (rdata.size ushr 8).toByte(), (rdata.size and 0xFF).toByte()
                )
            )
            out.write(rdata)
        }
        return out.toByteArray()
    }

    // ── A. DnsTcpFraming: AAAA · TC · ID · 키 · TTL ─────────────────────────

    @Test
    fun aaaaQueryIsDetectedAndAQueryIsNot() {
        assertTrue(DnsTcpFraming.isAaaaQuery(dnsQuery(type = 28)))
        assertTrue(DnsTcpFraming.isAaaaQuery(dnsQuery(name = "ipv6.example.com", type = 28)))
        assertFalse(DnsTcpFraming.isAaaaQuery(dnsQuery(type = 1)))
        assertFalse(DnsTcpFraming.isAaaaQuery(dnsQuery(type = 65)))
        assertFalse(DnsTcpFraming.isAaaaQuery(ByteArray(0)))
        assertFalse(DnsTcpFraming.isAaaaQuery(byteArrayOf(0x12, 0x34, 1, 0)))
    }

    @Test
    fun questionEndOffsetFindsEndOfQuestionAndRejectsMalformed() {
        val q = dnsQuery("www.google.com", 1)
        assertEquals(q.size, DnsTcpFraming.questionEndOffset(q))
        assertEquals(12 + 5 + 4, DnsTcpFraming.questionEndOffset(dnsQuery("a.b", 1, 1)))
        // 잘린 질의
        assertEquals(-1, DnsTcpFraming.questionEndOffset(q.copyOf(15)))
        // 질문 이름에 압축 포인터(0xC0)는 오지 않는다
        val bad = q.copyOf()
        bad[12] = 0xC0.toByte()
        assertEquals(-1, DnsTcpFraming.questionEndOffset(bad))
    }

    @Test
    fun firstQuestionTypeReadsTypeOfFirstQuestion() {
        assertEquals(1, DnsTcpFraming.firstQuestionType(dnsQuery(type = 1)))
        assertEquals(28, DnsTcpFraming.firstQuestionType(dnsQuery(type = 28)))
        assertEquals(65, DnsTcpFraming.firstQuestionType(dnsQuery(type = 65)))
        assertEquals(-1, DnsTcpFraming.firstQuestionType(ByteArray(12)))
    }

    @Test
    fun emptyNoDataResponseEchoesQuestionAndHasNoAnswers() {
        val q = dnsQuery("ipv6.example.com", 28, 0xABCD)
        val r = DnsTcpFraming.emptyNoDataResponse(q)!!
        assertEquals(q.size, r.size)
        // ID 유지, QR=1, RD 유지, RA=1, RCODE=0
        assertEquals(0xAB, r[0].toInt() and 0xFF)
        assertEquals(0xCD, r[1].toInt() and 0xFF)
        assertEquals(0x81, r[2].toInt() and 0xFF)
        assertEquals(0x80, r[3].toInt() and 0xFF)
        assertEquals(1, DnsTcpFraming.questionCount(r))
        assertEquals(0, DnsTcpFraming.decodeLength(r[6].toInt(), r[7].toInt()))
        assertEquals(0, DnsTcpFraming.decodeLength(r[8].toInt(), r[9].toInt()))
        assertEquals(0, DnsTcpFraming.decodeLength(r[10].toInt(), r[11].toInt()))
        assertArrayEquals(questionBytes(q), r.copyOfRange(12, r.size))
        assertEquals(0, DnsTcpFraming.responseRcode(r))
    }

    @Test
    fun emptyNoDataResponseRejectsMalformedQuery() {
        assertNull(DnsTcpFraming.emptyNoDataResponse(ByteArray(4)))
        assertNull(DnsTcpFraming.emptyNoDataResponse(dnsQuery().copyOf(14)))
    }

    @Test
    fun truncatedResponseSetsTcBitAndDropsAnswerSections() {
        val resp = dnsResponse(
            listOf(
                Triple(1, 300, byteArrayOf(142.toByte(), 250.toByte(), 196.toByte(), 100)),
                Triple(1, 300, byteArrayOf(142.toByte(), 250.toByte(), 196.toByte(), 101))
            )
        )
        val tc = DnsTcpFraming.truncatedResponse(resp)!!
        assertTrue("TC 비트(0x02)가 서야 한다", (tc[2].toInt() and 0x02) != 0)
        assertEquals("답 수는 0", 0, DnsTcpFraming.decodeLength(tc[6].toInt(), tc[7].toInt()))
        assertEquals(0, DnsTcpFraming.decodeLength(tc[8].toInt(), tc[9].toInt()))
        assertEquals(0, DnsTcpFraming.decodeLength(tc[10].toInt(), tc[11].toInt()))
        assertEquals("헤더 + 질문만 남는다", 12 + questionBytes(dnsQuery()).size, tc.size)
        assertArrayEquals(questionBytes(dnsQuery()), tc.copyOfRange(12, tc.size))
        assertNull(DnsTcpFraming.truncatedResponse(ByteArray(2)))
    }

    @Test
    fun rewriteIdChangesOnlyIdBytes() {
        val resp = dnsResponse(listOf(Triple(1, 300, byteArrayOf(1, 2, 3, 4))), id = 0x1111)
        val q = dnsQuery(id = 0xBEEF)
        val out = DnsTcpFraming.rewriteId(resp, q)
        assertEquals(0xBE, out[0].toInt() and 0xFF)
        assertEquals(0xEF, out[1].toInt() and 0xFF)
        assertArrayEquals(resp.copyOfRange(2, resp.size), out.copyOfRange(2, out.size))
        assertEquals("원본은 그대로", 0x11, resp[0].toInt() and 0xFF)
    }

    @Test
    fun queryCacheKeyIgnoresIdAndDiffersByQuestion() {
        val a = DnsTcpFraming.queryCacheKey(dnsQuery("www.google.com", 1, 0x0001))!!
        val b = DnsTcpFraming.queryCacheKey(dnsQuery("www.google.com", 1, 0xFFFF))!!
        assertEquals("ID 만 다르면 같은 키", a, b)
        val c = DnsTcpFraming.queryCacheKey(dnsQuery("www.google.com", 28, 0x0001))!!
        assertFalse("타입이 다르면 다른 키", a == c)
        val d = DnsTcpFraming.queryCacheKey(dnsQuery("mail.google.com", 1, 0x0001))!!
        assertFalse("이름이 다르면 다른 키", a == d)
        assertNull("잘린 질의는 캐시하지 않는다", DnsTcpFraming.queryCacheKey(ByteArray(8)))
        // 질문이 2개인 질의는 캐시하지 않는다
        val twoQ = dnsQuery().copyOf()
        twoQ[5] = 2
        assertNull(DnsTcpFraming.queryCacheKey(twoQ))
    }

    @Test
    fun minTtlSecondsReturnsSmallestAnswerTtl() {
        val resp = dnsResponse(
            listOf(
                Triple(5, 300, byteArrayOf(0x01)), // CNAME (rdata 내용은 상관없음)
                Triple(1, 60, byteArrayOf(1, 2, 3, 4)),
                Triple(1, 120, byteArrayOf(5, 6, 7, 8))
            )
        )
        assertEquals(60, DnsTcpFraming.minTtlSeconds(resp))
    }

    @Test
    fun minTtlSecondsSkipsFullNameInAnswerAndReturnsNullWhenNoAnswer() {
        // answer 이름이 포인터가 아니라 전체 도메인 이름인 경우
        val q = dnsQuery("a.b.c", 1)
        val resp = ByteArrayOutputStream()
        resp.write(byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0))
        resp.write(questionBytes(q))
        resp.write(byteArrayOf(1, 1)) // "a"
        resp.write(byteArrayOf(1, 1)) // "b"
        resp.write(byteArrayOf(1, 1)) // "c"
        resp.write(0)
        resp.write(byteArrayOf(0, 1, 0, 1, 0, 0, 0, 0x1E, 0, 4, 1, 2, 3, 4))
        assertEquals(30, DnsTcpFraming.minTtlSeconds(resp.toByteArray()))

        val noAnswer = dnsResponse(emptyList())
        assertNull(DnsTcpFraming.minTtlSeconds(noAnswer))
        assertNull(DnsTcpFraming.minTtlSeconds(ByteArray(4)))
        // RDLENGTH 가 응답 크기를 넘는 깨진 응답
        val truncated = dnsResponse(listOf(Triple(1, 60, byteArrayOf(1, 2, 3, 4)))).copyOf(20)
        assertNull(DnsTcpFraming.minTtlSeconds(truncated))
    }

    @Test
    fun responseRcodeReadsLowFourBits() {
        assertEquals(0, DnsTcpFraming.responseRcode(dnsResponse(emptyList())))
        val nx = dnsResponse(emptyList())
        nx[3] = 0x83.toByte() // RCODE 3 = NXDOMAIN
        assertEquals(3, DnsTcpFraming.responseRcode(nx))
        assertEquals(-1, DnsTcpFraming.responseRcode(ByteArray(3)))
    }

    @Test
    fun orderedUpstreamServersReversesOnlyWhenBackupPreferred() {
        assertEquals(
            listOf("1.1.1.1" to 53, "8.8.8.8" to 53),
            DnsTcpFraming.orderedUpstreamServers(false)
        )
        assertEquals(
            listOf("8.8.8.8" to 53, "1.1.1.1" to 53),
            DnsTcpFraming.orderedUpstreamServers(true)
        )
        assertEquals(listOf("1.1.1.1" to 53, "8.8.8.8" to 53), DnsTcpFraming.UPSTREAM_DNS_SERVERS)
    }

    @Test
    fun maxUdpResponseFitsHevBufferAndTunnelMtu() {
        assertTrue(
            "hev UDP 수신 버퍼(1756B)와 터널 MTU(1420B) 안이어야 한다: ${DnsTcpFraming.MAX_UDP_RESPONSE_BYTES}",
            DnsTcpFraming.MAX_UDP_RESPONSE_BYTES in 1000..1400
        )
        assertTrue(DnsTcpFraming.DNS_CACHE_MIN_TTL_SECONDS in 1..30)
        assertTrue(DnsTcpFraming.DNS_CACHE_MAX_TTL_SECONDS in 30..300)
    }

    // ── B. DnsResponseCache ─────────────────────────────────────────────

    @Test
    fun cacheReturnsResponseUntilTtlExpires() {
        val cache = DnsResponseCache(maxEntries = 8, maxTtlSeconds = 60, minTtlSeconds = 5)
        val resp = dnsResponse(listOf(Triple(1, 60, byteArrayOf(1, 2, 3, 4))))
        val ttl = cache.put("k", resp, 60, 1_000L)
        assertEquals(60, ttl)
        assertArrayEquals(resp, cache.get("k", 2_000L))
        assertArrayEquals(resp, cache.get("k", 60_999L))
        assertNull("TTL 만료 뒤에는 null", cache.get("k", 61_000L))
        assertEquals(0, cache.size())
    }

    @Test
    fun cacheClampsTtlBetweenMinAndMax() {
        val cache = DnsResponseCache(maxEntries = 8, maxTtlSeconds = 60, minTtlSeconds = 5)
        val resp = dnsResponse(listOf(Triple(1, 1, byteArrayOf(1, 2, 3, 4))))
        assertEquals("너무 짧은 TTL 은 최소값으로", 5, cache.put("short", resp, 1, 0L))
        assertEquals("너무 긴 TTL 은 최대값으로", 60, cache.put("long", resp, 9999, 0L))
        assertNotNull(cache.get("short", 4_999L))
        assertNull(cache.get("short", 5_000L))
        assertNotNull(cache.get("long", 59_999L))
        assertNull(cache.get("long", 60_000L))
    }

    @Test
    fun cacheIgnoresZeroTtlAndTooShortResponse() {
        val cache = DnsResponseCache(maxEntries = 8, maxTtlSeconds = 60, minTtlSeconds = 5)
        assertEquals(0, cache.put("zero", dnsResponse(emptyList()), 0, 0L))
        assertEquals(0, cache.put("zero", dnsResponse(emptyList()), -5, 0L))
        assertEquals(0, cache.put("short", ByteArray(4), 60, 0L))
        assertEquals(0, cache.size())
    }

    @Test
    fun cacheEvictsLeastRecentlyUsedWhenFull() {
        val cache = DnsResponseCache(maxEntries = 2, maxTtlSeconds = 60, minTtlSeconds = 5)
        val resp = dnsResponse(listOf(Triple(1, 60, byteArrayOf(1, 2, 3, 4))))
        cache.put("a", resp, 60, 0L)
        cache.put("b", resp, 60, 0L)
        assertNotNull(cache.get("a", 1L)) // a 를 최근 사용으로 만든다
        cache.put("c", resp, 60, 2L)
        assertNull("가장 오래 안 쓴 b 가 밀려난다", cache.get("b", 3L))
        assertNotNull(cache.get("a", 3L))
        assertNotNull(cache.get("c", 3L))
        assertEquals(2, cache.size())
    }

    @Test
    fun cacheStoresCopyAndClearEmpties() {
        val cache = DnsResponseCache(maxEntries = 4, maxTtlSeconds = 60, minTtlSeconds = 5)
        val resp = dnsResponse(listOf(Triple(1, 60, byteArrayOf(1, 2, 3, 4))))
        cache.put("k", resp, 60, 0L)
        resp[0] = 0x7F // 원본을 바꿔도 캐시는 영향 없음
        assertEquals(0x12, cache.get("k", 1L)!![0].toInt() and 0xFF)
        cache.clear()
        assertNull(cache.get("k", 1L))
        assertEquals(0, cache.size())
    }

    // ── C. allowBypass 정책 ─────────────────────────────────────────────

    @Test
    fun allowBypassOnlyForRemoteClientModes() {
        assertTrue(ClientNetworkPolicy.shouldAllowBypass("udp"))
        assertTrue(ClientNetworkPolicy.shouldAllowBypass("tcp"))
        assertFalse("local(이 폰 보호 VPN)은 allowBypass 하지 않는다", ClientNetworkPolicy.shouldAllowBypass("local"))
        for (m in listOf(null, "", "UDP", "other")) {
            assertFalse("mode=$m", ClientNetworkPolicy.shouldAllowBypass(m))
        }
    }

    // ── D. RecoveryBackoff ──────────────────────────────────────────────

    @Test
    fun backoffStepsIncreaseThenCap() {
        val b = RecoveryBackoff()
        assertEquals(0L, b.nextDelayMs())
        assertEquals(5_000L, b.nextDelayMs())
        assertEquals(15_000L, b.nextDelayMs())
        assertEquals(30_000L, b.nextDelayMs())
        assertEquals(60_000L, b.nextDelayMs())
        assertEquals("상한 유지", 60_000L, b.nextDelayMs())
        assertEquals(5, b.attempts)
        assertEquals(listOf(0L, 5_000L, 15_000L, 30_000L, 60_000L), RecoveryBackoff.DEFAULT_STEPS_MS)
    }

    @Test
    fun backoffResetsWhenHealthyProbeSeen() {
        val b = RecoveryBackoff()
        assertEquals(0L, b.nextDelayMs())
        assertEquals(5_000L, b.nextDelayMs())
        assertEquals(15_000L, b.nextDelayMs())
        b.onHealthy()
        assertEquals("단일 정상 확인으로는 백오프를 유지", 3, b.attempts)
        b.onHealthy()
        assertEquals(0, b.attempts)
        assertEquals("연속 정상 확인 뒤 다시 처음부터", 0L, b.nextDelayMs())
    }

    @Test
    fun backoffResetClearsConsecutiveFailures() {
        val b = RecoveryBackoff()
        repeat(4) { b.nextDelayMs() }
        assertTrue(b.attempts > 0)
        b.reset()
        assertEquals(0, b.attempts)
        assertEquals(0L, b.nextDelayMs())
    }

    // ── E. DisconnectLog ────────────────────────────────────────────────

    @Test
    fun disconnectLogFormatsSearchableCause() {
        val line = DisconnectLog.cause(DisconnectLog.NETWORK_CHANGE, "Wi-Fi 변경")
        assertTrue(line.contains("끊김 원인[네트워크 변경]"))
        assertTrue(line.contains("Wi-Fi 변경"))
        for (c in listOf(
            DisconnectLog.UNDERLYING_LOST, DisconnectLog.TUNNEL_ENDED, DisconnectLog.TUNNEL_STALL,
            DisconnectLog.DNS_FAIL, DisconnectLog.SLEEP_FREEZE, DisconnectLog.HEALTH_PROBE,
            DisconnectLog.START_FAIL, DisconnectLog.REVOKED
        )) {
            assertTrue("원인 이름이 비어 있으면 안 된다", c.isNotBlank())
        }
        assertEquals(8, setOf(
            DisconnectLog.UNDERLYING_LOST, DisconnectLog.TUNNEL_ENDED, DisconnectLog.TUNNEL_STALL,
            DisconnectLog.DNS_FAIL, DisconnectLog.SLEEP_FREEZE, DisconnectLog.HEALTH_PROBE,
            DisconnectLog.START_FAIL, DisconnectLog.REVOKED
        ).size)
    }

    // ── F. 분할 터널링 안내 ─────────────────────────────────────────────

    @Test
    fun bypassNoticeWarnsThatRemoteClientBypassHasNoInternet() {
        val warn = SplitTunnelText.bypassNotice(isRemoteClient = true, enabled = true, only = false)
        assertTrue("핫스팟 클라이언트 모드 안내", warn.contains("핫스팟 클라이언트"))
        assertTrue("우회하면 인터넷이 안 된다는 경고", warn.contains("인터넷에 나가지 못합니다"))
        val off = SplitTunnelText.bypassNotice(isRemoteClient = true, enabled = false, only = false)
        assertTrue(off.contains("핫스팟 클라이언트"))
        assertTrue(off.contains("인터넷이 되지 않습니다"))
    }

    @Test
    fun bypassNoticeForLocalModeExplainsDirectBypass() {
        val on = SplitTunnelText.bypassNotice(isRemoteClient = false, enabled = true, only = false)
        assertTrue(on.contains("직통"))
        assertTrue(on.contains("VPN 을 거부하는 앱"))
        val only = SplitTunnelText.bypassNotice(isRemoteClient = false, enabled = true, only = true)
        assertTrue(only.contains("고른 앱만 VPN"))
        val off = SplitTunnelText.bypassNotice(isRemoteClient = false, enabled = false, only = false)
        assertTrue(off.contains("분할 터널링을 켜고"))
        assertTrue("앱을 고르면 자동으로 켜진다는 안내", off.contains("자동으로 켜집니다"))
    }

    // ── G. 소스 회귀 검사 ───────────────────────────────────────────────

    @Test
    fun relaySuppressesAaaaBeforeTcpDnsLookup() {
        val src = text("Socks5Server.kt")
        val lines = codeLines("Socks5Server.kt")
        assertTrue(lines.any { it.contains("DnsTcpFraming.isAaaaQuery(query)") })
        assertTrue(lines.any { it.contains("DnsTcpFraming.emptyNoDataResponse(query)") })
        assertTrue(lines.any { it.contains("DNS AAAA 빈 응답") })
        val guardIdx = lines.indexOfFirst { it.contains("if (dp == DnsTcpFraming.DNS_PORT && relayUpstreamHost != null)") }
        val aaaaIdx = lines.indexOfFirst { it.contains("if (DnsTcpFraming.isAaaaQuery(query))") }
        val poolIdx = lines.indices.firstOrNull { it > aaaaIdx && lines[it].contains("pool.execute {") } ?: -1
        assertTrue("AAAA 분기($aaaaIdx)가 DNS 분기($guardIdx) 뒤, TCP DNS 제출($poolIdx) 앞이어야 한다",
            guardIdx >= 0 && aaaaIdx > guardIdx && poolIdx > aaaaIdx)
        assertTrue(src.contains("IPv4 전용 터널"))
    }

    @Test
    fun relayTruncatesLargeDnsResponseAndCachesLookups() {
        val src = text("Socks5Server.kt")
        val lines = codeLines("Socks5Server.kt")
        assertTrue(lines.any { it.contains("private fun dnsLookupViaTcp(") })
        assertTrue(lines.any { it.contains("dnsLookupViaTcp(upHost, upPort, query)") })
        assertTrue(lines.any { it.contains("DnsTcpFraming.truncatedResponse(raw)") })
        assertTrue(lines.any { it.contains("DnsTcpFraming.MAX_UDP_RESPONSE_BYTES") })
        assertTrue(lines.any { it.contains("DnsTcpFraming.queryCacheKey(query)") })
        assertTrue(lines.any { it.contains("dnsResponseCache.get(key, now)") })
        assertTrue(lines.any { it.contains("dnsResponseCache.put(key, raw, ttl, now)") })
        assertTrue(lines.any { it.contains("DnsTcpFraming.rewriteId(cached, query)") })
        assertTrue(lines.any { it.contains("private val dnsResponseCache = DnsResponseCache()") })
        assertTrue("clearDnsCache 에서 캐시를 비운다", src.substring(src.indexOf("fun clearDnsCache()")).contains("dnsResponseCache.clear()"))
        assertTrue(src.contains("TC 응답(TCP 재질의 유도)"))
        assertTrue(src.contains("DNS-over-TCP 성공"))
        assertTrue(src.contains("DNS-over-TCP 실패"))
    }

    @Test
    fun relayWatchesUpstreamControlForDeadUdpAssociation() {
        val src = text("Socks5Server.kt")
        val lines = codeLines("Socks5Server.kt")
        assertTrue(lines.any { it.contains("name = \"socks-up-ctl\"") })
        assertTrue(lines.any { it.contains("val ctlIn = sock.getInputStream()") })
        assertTrue(lines.any { it.contains("ctlIn.read(b)") })
        assertTrue("제어 연결이 끊기면 UDP 연관 소켓을 닫는다", src.contains("업스트림 제어 연결 종료 → UDP 연관 정리"))
        val ctlIdx = lines.indexOfFirst { it.contains("name = \"socks-up-ctl\"") }
        val ctlCloseIdx = lines.indices.firstOrNull { it > ctlIdx && lines[it].contains("try { us.close() }") } ?: -1
        assertTrue("감시 스레드가 us.close() 로 연관을 정리해야 한다", ctlCloseIdx > ctlIdx)
    }

    @Test
    fun dnsQueryViaTcpPrefersBackupServerAfterFailure() {
        val src = text("Socks5Server.kt")
        val lines = codeLines("Socks5Server.kt")
        assertTrue(lines.any { it.contains("DnsTcpFraming.orderedUpstreamServers(preferBackup)") })
        assertTrue(lines.any { it.contains("System.currentTimeMillis() < dnsTcpPreferBackupUntil") })
        assertTrue(src.contains("DNS_TCP_BACKUP_PREFER_MS = 60_000L"))
        assertTrue(lines.any { it.contains("DnsTcpFraming.writeFramed(uo, query)") })
        assertTrue(lines.any { it.contains("DnsTcpFraming.readFramed(ui)") })
        assertTrue(lines.any { it.contains("connectViaUpstream(upHost, upPort, server, port)") })
    }

    @Test
    fun dnsOverTcpRelayPathPreservedInV142() {
        val src = text("Socks5Server.kt")
        assertTrue(src.contains("dp == DnsTcpFraming.DNS_PORT && relayUpstreamHost != null"))
        assertTrue(src.contains("DnsTcpFraming.buildUdpResponse(at, replyAddrCopy, dp, dnsResp)"))
        assertTrue(src.contains("us.send(replyPkt)"))
        assertTrue(src.contains("sock.soTimeout = DNS_TCP_TIMEOUT_MS"))
        assertTrue("UDP 443(QUIC)은 계속 릴레이한다 — 차단하지 않는다", !src.contains("dp == 443"))
    }

    @Test
    fun vpnServiceAllowBypassOnlyViaPolicy() {
        val src = text("BraveVPNService.kt")
        val lines = codeLines("BraveVPNService.kt")
        assertTrue(lines.any { it.contains("ClientNetworkPolicy.shouldAllowBypass(mode)") })
        assertTrue(lines.any { it.contains("builder.allowBypass()") })
        val policyIdx = lines.indexOfFirst { it.contains("ClientNetworkPolicy.shouldAllowBypass(mode)") }
        val callIdx = lines.indexOfFirst { it.contains("builder.allowBypass()") }
        val wifiIdx = lines.indexOfFirst { it.contains("builder.setUnderlyingNetworks(arrayOf(") }
        assertTrue("allowBypass 는 정책 확인 뒤, 기반 망 선언 전에 호출", policyIdx >= 0 && callIdx > policyIdx && wifiIdx > callIdx)
        assertTrue(src.contains("allowBypass 허용"))
    }

    @Test
    fun vpnServiceWatchesNativeHevThreadAndStatsFailure() {
        val src = text("BraveVPNService.kt")
        val lines = codeLines("BraveVPNService.kt")
        assertTrue(lines.any { it.contains("private fun isNativeHevRunning(): Boolean") })
        assertTrue(lines.any { it.contains("TProxyService.TProxyIsRunning()") })
        assertTrue(lines.any { it.contains("val nativeDead = started && !isNativeHevRunning()") })
        assertTrue(lines.any { it.contains("bridgeDead || socksDead || nativeDead") })
        assertTrue(lines.any { it.contains("statsNullCount++") })
        assertTrue(lines.any { it.contains("private fun scheduleTunnelRebuild(reason: String)") })
        assertTrue("백오프로 지연 예약", lines.any { it.contains("recoveryBackoff.nextDelayMs()") })
    }

    @Test
    fun vpnServiceUsesBackoffAndResetsOnHealthyProbe() {
        val src = text("BraveVPNService.kt")
        val lines = codeLines("BraveVPNService.kt")
        assertTrue(lines.any { it.contains("private val recoveryBackoff = RecoveryBackoff()") })
        assertTrue("헬스 프로브 성공 시 백오프 초기화", lines.any { it.contains("recoveryBackoff.onHealthy()") })
        assertTrue(lines.any { it.contains("recoveryBackoff.nextDelayMs()") })
        val stopIdx = src.indexOf("private fun stopTunnel()")
        val stopBlock = src.substring(stopIdx, stopIdx + 400)
        assertTrue("진짜 종료(stopTunnel)에서만 백오프 초기화", stopBlock.contains("recoveryBackoff.reset()"))
        val stopLockedIdx = src.indexOf("private fun stopTunnelLocked()")
        val stopLockedBlock = src.substring(stopLockedIdx, stopLockedIdx + 3000)
        assertFalse("startTunnelLocked 가 부르는 stopTunnelLocked 에서는 초기화하지 않는다",
            stopLockedBlock.contains("recoveryBackoff.reset()"))
    }

    @Test
    fun vpnServiceRenewsWakeLocksAndFallsBackWifiLockMode() {
        val src = text("BraveVPNService.kt")
        val lines = codeLines("BraveVPNService.kt")
        assertTrue(lines.any { it.contains("private fun ensureKeepAwake()") })
        assertTrue(lines.any { it.contains("try { ensureKeepAwake() }") })
        assertTrue(lines.any { it.contains("private fun createWifiLock(log: Boolean = true): WifiManager.WifiLock?") })
        assertTrue(lines.any { it.contains("WifiManager.WIFI_MODE_FULL_LOW_LATENCY") })
        assertTrue("LOW_LATENCY 실패 시 HIGH_PERF 폴백", lines.any { it.contains("WifiManager.WIFI_MODE_FULL_HIGH_PERF") })
        assertTrue(lines.any { it.contains("wakeLock?.acquire()") })
        assertTrue(lines.any { it.contains("wifiLock?.acquire()") })
        assertTrue(src.contains("절전 방지 잠금이 풀려 다시 잡습니다"))
    }

    @Test
    fun vpnServiceNetworkWatchRebuildsOnlyWhenServerWifiChanges() {
        val src = text("BraveVPNService.kt")
        val lines = codeLines("BraveVPNService.kt")
        val watchIdx = src.indexOf("private fun registerNetworkWatch()")
        val watchBlock = src.substring(watchIdx, src.indexOf("private fun describeNetwork("))
        assertTrue("원격 클라이언트는 원하는 핫스팟 Wi-Fi 를 다시 계산한다",
            watchBlock.contains("val desired = NetUtil.findWifiNetwork(this@BraveVPNService, activeHost)"))
        assertTrue(watchBlock.contains("desired != boundWifiNetwork -> true"))
        assertTrue(watchBlock.contains("기반 Wi-Fi 변경"))
        assertTrue("관계없는 Wi-Fi 가 끊기면 무시", watchBlock.contains("if (bound != null && bound != network) return"))
        assertTrue("기반 망 손실 원인 구분 로그", watchBlock.contains("DisconnectLog.UNDERLYING_LOST"))
        assertTrue(lines.any { it.contains("\"원격 클라이언트: Wi-Fi 등장(") })
    }

    @Test
    fun vpnServiceLogsDisconnectCausesAndSurvivesTaskRemoval() {
        val src = text("BraveVPNService.kt")
        val compact = src.replace(Regex("\\s+"), " ").replace("( ", "(")
        assertTrue(src.contains("override fun onTaskRemoved(rootIntent: Intent?)"))
        assertTrue(src.contains("onTaskRemoved — VPN 은 백그라운드에서 계속 유지합니다"))
        for (cause in listOf(
            "DisconnectLog.NETWORK_CHANGE", "DisconnectLog.UNDERLYING_LOST", "DisconnectLog.TUNNEL_ENDED",
            "DisconnectLog.TUNNEL_STALL", "DisconnectLog.SLEEP_FREEZE", "DisconnectLog.HEALTH_PROBE",
            "DisconnectLog.START_FAIL", "DisconnectLog.REVOKED"
        )) {
            assertTrue("끊김 원인으로 $cause 를 기록해야 한다", compact.contains("DisconnectLog.cause($cause"))
        }
        assertTrue(src.contains("private fun stopTunnel()"))
        assertTrue("서비스는 START_STICKY 유지", src.contains("return START_STICKY"))
    }

    @Test
    fun splitTunnelActivityAutoEnablesAndShowsModeNotice() {
        val src = text("SplitTunnelActivity.kt")
        val lines = codeLines("SplitTunnelActivity.kt")
        assertTrue(lines.any { it.contains("private lateinit var tvNotice: TextView") })
        assertTrue(lines.any { it.contains("SplitTunnelText.bypassNotice(") })
        assertTrue(lines.any { it.contains("private fun isRemoteClientMode(): Boolean") })
        val autoIdx = lines.indexOfFirst { it.contains("if (checked && !SplitTunnelManager.isEnabled(this@SplitTunnelActivity)) {") }
        assertTrue("앱을 고르면 분할 터널링을 자동으로 켠다", autoIdx >= 0)
        assertTrue(lines[autoIdx + 1].contains("SplitTunnelManager.setEnabled(this@SplitTunnelActivity, true)"))
        assertTrue(src.contains("핫스팟 클라이언트 모드에서는 우회된 금융 앱이 인터넷에 나가지 못합니다"))
    }

    @Test
    fun mainActivityShowsBypassWarningAndVpnLessProxyHint() {
        val main = text("MainActivity.kt")
        assertTrue(main.contains("핫스팟 클라이언트 모드 — 우회한 앱은 이 폰에 데이터가 없어 인터넷이 안 될 수 있습니다"))
        assertTrue(main.contains("VPN 을 거부하는 앱이 인터넷이 안 되면"))
        assertTrue(main.contains("127.0.0.1:10808"))
        assertTrue(main.contains("SOCKS5"))
        assertTrue(main.contains("ClientNetworkPolicy.isRemoteClientMode(BraveVPNService.currentActiveMode)"))
    }

    @Test
    fun versionIs142AndCode25() {
        val src = buildGradle()!!.readText()
        assertTrue(src.contains("versionCode = 27"))
        assertTrue(src.contains("versionName = \"1.44\""))
        val main = text("MainActivity.kt")
        assertFalse("옛 1.41 fallback 이 남아 있으면 안 된다", main.contains("?: \"1.41\""))
        assertTrue(main.contains("?: \"1.44\""))
        assertTrue(main.contains("\"1.44\""))
    }
}
