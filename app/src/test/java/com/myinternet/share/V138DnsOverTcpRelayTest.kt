package com.myinternet.share

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File

/**
 * v1.38 단위 테스트: 원격 클라이언트 DNS 를 TCP DNS-over-SOCKS5 로 확실히 뚫기.
 *
 *  1) ClientNetworkPolicy: 모드별 DNS 서버 목록 / mapdns 사용 여부 / hev socks5.udp 값
 *  2) DnsTcpFraming: RFC 1035 2바이트 big-endian 프레이밍 인코딩·디코딩, 스트림 읽기/쓰기
 *  3) SOCKS5 UDP 헤더 파싱·응답 패킷 조립(원래 질의 목적지 IP/포트를 출발지로)
 *  4) BraveVPNService·Socks5Server 소스 회귀 검사
 */
class V138DnsOverTcpRelayTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    private fun dnsQuery(): ByteArray {
        // 최소 DNS 질의: 12바이트 헤더 + "www.google.com" A IN 질문
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        for (label in listOf("www", "google", "com")) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        return out.toByteArray()
    }

    private fun dnsResponse(): ByteArray {
        // 최소 DNS 응답(google.com A 142.250.196.100)을 흉내 낸 본문
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0x00, 0x01, 0x00, 0x01, 0, 0, 0, 0))
        out.write(byteArrayOf(0x03) + "www".toByteArray() + byteArrayOf(0x06) + "google".toByteArray() + byteArrayOf(0x03) + "com".toByteArray() + byteArrayOf(0))
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        out.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x04))
        out.write(byteArrayOf(142.toByte(), 250.toByte(), 196.toByte(), 100))
        return out.toByteArray()
    }

    // ── 1. ClientNetworkPolicy 모드별 DNS 정책 ─────────────────────────────

    @Test
    fun remoteModesUsePublicDnsServers() {
        for (mode in listOf("udp", "tcp")) {
            val servers = ClientNetworkPolicy.dnsServersForMode(mode)
            assertEquals("mode=$mode", listOf("1.1.1.1", "8.8.8.8"), servers)
        }
    }

    @Test
    fun localModeKeepsMapDnsAddress() {
        assertEquals(listOf("198.18.0.2"), ClientNetworkPolicy.dnsServersForMode("local"))
        // 알 수 없는/빈 모드는 기존처럼 로컬 기본값 유지
        assertEquals(listOf("198.18.0.2"), ClientNetworkPolicy.dnsServersForMode(null))
        assertEquals(listOf("198.18.0.2"), ClientNetworkPolicy.dnsServersForMode(""))
        assertEquals(listOf("198.18.0.2"), ClientNetworkPolicy.dnsServersForMode("UDP"))
        assertEquals(listOf("198.18.0.2"), ClientNetworkPolicy.dnsServersForMode("wifi"))
    }

    @Test
    fun useMapDnsIsFalseOnlyForRemoteClientModes() {
        assertFalse(ClientNetworkPolicy.useMapDns("udp"))
        assertFalse(ClientNetworkPolicy.useMapDns("tcp"))
        assertTrue(ClientNetworkPolicy.useMapDns("local"))
        assertTrue(ClientNetworkPolicy.useMapDns(null))
        assertTrue(ClientNetworkPolicy.useMapDns(""))
        assertTrue(ClientNetworkPolicy.useMapDns("other"))
    }

    @Test
    fun remoteTcpModeStillUsesUdpAssociateToLocalRelay() {
        // 원격 클라이언트(tcp 포함)는 hev -> 127.0.0.1 로컬 릴레이 구간이므로 항상 'udp'
        assertEquals("udp", ClientNetworkPolicy.hevUdpMode("udp"))
        assertEquals("udp", ClientNetworkPolicy.hevUdpMode("tcp"))
        assertEquals("udp", ClientNetworkPolicy.hevUdpMode("local"))
        assertEquals("udp", ClientNetworkPolicy.hevUdpMode(null))
    }

    @Test
    fun dnsServersAndMapDnsHelpersAgreeForAllModes() {
        for (mode in listOf("udp", "tcp", "local", "", null, "other")) {
            val useMapDns = ClientNetworkPolicy.useMapDns(mode)
            val servers = ClientNetworkPolicy.dnsServersForMode(mode)
            assertEquals("mode=$mode", !ClientNetworkPolicy.isRemoteClientMode(mode), useMapDns)
            if (useMapDns) {
                assertEquals("mode=$mode", listOf("198.18.0.2"), servers)
            } else {
                assertEquals("mode=$mode", listOf("1.1.1.1", "8.8.8.8"), servers)
            }
        }
    }

    // ── 2. RFC 1035 DNS-over-TCP 프레이밍 ─────────────────────────────────

    @Test
    fun encodeLengthIsTwoByteBigEndian() {
        assertArrayEquals(byteArrayOf(0x00, 0x00), DnsTcpFraming.encodeLength(0))
        assertArrayEquals(byteArrayOf(0x00, 0x01), DnsTcpFraming.encodeLength(1))
        assertArrayEquals(byteArrayOf(0x00, 0x35), DnsTcpFraming.encodeLength(53))
        assertArrayEquals(byteArrayOf(0x02, 0x00), DnsTcpFraming.encodeLength(512))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte()), DnsTcpFraming.encodeLength(65535))
    }

    @Test
    fun encodeLengthRejectsOutOfRange() {
        assertThrows(IllegalArgumentException::class.java) { DnsTcpFraming.encodeLength(-1) }
        assertThrows(IllegalArgumentException::class.java) { DnsTcpFraming.encodeLength(65536) }
    }

    @Test
    fun decodeLengthReadsBigEndian() {
        assertEquals(0x1234, DnsTcpFraming.decodeLength(0x12, 0x34))
        assertEquals(0x00FF, DnsTcpFraming.decodeLength(0x00, 0xFF))
        assertEquals(0xFFFF, DnsTcpFraming.decodeLength(0xFF, 0xFF))
        assertEquals(512, DnsTcpFraming.decodeLength(byteArrayOf(0x00, 0x02, 0x00), 1))
        assertThrows(IllegalArgumentException::class.java) {
            DnsTcpFraming.decodeLength(byteArrayOf(0x01), 0)
        }
    }

    @Test
    fun framePrependsTwoByteLength() {
        val query = dnsQuery()
        val framed = DnsTcpFraming.frame(query)
        assertEquals(query.size + 2, framed.size)
        assertEquals(0, framed[0].toInt())
        assertEquals(query.size, framed[1].toInt() and 0xFF)
        assertArrayEquals(query, framed.copyOfRange(2, framed.size))
        assertEquals(query.size, DnsTcpFraming.decodeLength(framed, 0))
    }

    @Test
    fun frameRejectsEmptyAndOversizedPayload() {
        assertThrows(IllegalArgumentException::class.java) { DnsTcpFraming.frame(ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { DnsTcpFraming.frame(ByteArray(65536)) }
    }

    @Test
    fun writeAndReadFramedRoundTrip() {
        val query = dnsQuery()
        val out = ByteArrayOutputStream()
        DnsTcpFraming.writeFramed(out, query)
        val framed = out.toByteArray()
        assertArrayEquals(DnsTcpFraming.frame(query), framed)

        val input = DataInputStream(ByteArrayInputStream(framed))
        assertArrayEquals(query, DnsTcpFraming.readFramed(input))
        assertNull("프레임이 끝나면 null", DnsTcpFraming.readFramed(input))
    }

    @Test
    fun readFramedReadsConsecutiveFrames() {
        val first = dnsQuery()
        val second = dnsResponse()
        val stream = ByteArrayOutputStream()
        DnsTcpFraming.writeFramed(stream, first)
        DnsTcpFraming.writeFramed(stream, second)
        val input = DataInputStream(ByteArrayInputStream(stream.toByteArray()))
        assertArrayEquals(first, DnsTcpFraming.readFramed(input))
        assertArrayEquals(second, DnsTcpFraming.readFramed(input))
        assertNull(DnsTcpFraming.readFramed(input))
    }

    @Test
    fun readFramedThrowsOnTruncatedBody() {
        val truncated = byteArrayOf(0x00, 0x0C, 0x12, 0x34, 0x01) // 길이 12인데 3바이트뿐
        val input = DataInputStream(ByteArrayInputStream(truncated))
        assertThrows(EOFException::class.java) { DnsTcpFraming.readFramed(input) }
    }

    @Test
    fun extractFramePayloadValidatesLength() {
        val response = dnsResponse()
        val framed = DnsTcpFraming.frame(response)
        assertArrayEquals(response, DnsTcpFraming.extractFramePayload(framed))
        assertNull(DnsTcpFraming.extractFramePayload(byteArrayOf(0x00))) // 2바이트 미만
        assertNull(DnsTcpFraming.extractFramePayload(byteArrayOf(0x00, 0x00))) // 길이 0
        assertNull(DnsTcpFraming.extractFramePayload(byteArrayOf(0x00, 0x10, 0x01, 0x02))) // 선언 길이보다 짧음
    }

    @Test
    fun upstreamDnsServersAreCloudflareThenGoogleOnPort53() {
        assertEquals(
            listOf("1.1.1.1" to 53, "8.8.8.8" to 53),
            DnsTcpFraming.UPSTREAM_DNS_SERVERS
        )
    }

    // ── 3. SOCKS5 UDP 헤더 파싱 / 응답 패킷 조립 ───────────────────────────

    @Test
    fun buildUdpResponseIpv4MatchesSocks5UdpFormat() {
        val payload = dnsResponse()
        val dst = byteArrayOf(1, 1, 1, 1)
        val out = DnsTcpFraming.buildUdpResponse(
            Socks5Protocol.ATYP_IPV4, dst, 53, payload
        )
        val expectedHeader = byteArrayOf(
            0x00, 0x00, 0x00, // RSV(2) + FRAG(1)
            0x01,             // ATYP = IPv4
            1, 1, 1, 1,       // DST.ADDR = 1.1.1.1
            0x00, 0x35        // DST.PORT = 53
        )
        assertArrayEquals(expectedHeader, out.copyOfRange(0, 10))
        assertArrayEquals(payload, out.copyOfRange(10, out.size))
        assertEquals(10 + payload.size, out.size)
    }

    @Test
    fun buildUdpResponseIpv6CarriesSixteenByteAddress() {
        val addr = ByteArray(16) { (it + 1).toByte() }
        val payload = byteArrayOf(9, 8, 7)
        val out = DnsTcpFraming.buildUdpResponse(Socks5Protocol.ATYP_IPV6, addr, 53, payload)
        assertEquals(0, out[2].toInt())
        assertEquals(4, out[3].toInt())
        assertArrayEquals(addr, out.copyOfRange(4, 20))
        assertEquals(0, out[20].toInt())
        assertEquals(53, out[21].toInt())
        assertArrayEquals(payload, out.copyOfRange(22, out.size))
    }

    @Test
    fun buildUdpResponseDomainCarriesLengthPrefixedName() {
        val domain = "dns.google".toByteArray()
        val payload = byteArrayOf(1, 2, 3)
        val out = DnsTcpFraming.buildUdpResponse(Socks5Protocol.ATYP_DOMAIN, domain, 53, payload)
        assertEquals(3, out[3].toInt())
        assertEquals(domain.size, out[4].toInt())
        assertArrayEquals(domain, out.copyOfRange(5, 5 + domain.size))
        val portOff = 5 + domain.size
        assertEquals(0, out[portOff].toInt())
        assertEquals(53, out[portOff + 1].toInt())
        assertArrayEquals(payload, out.copyOfRange(portOff + 2, out.size))
    }

    @Test
    fun buildUdpResponseRejectsInvalidArguments() {
        assertThrows(IllegalArgumentException::class.java) {
            DnsTcpFraming.buildUdpResponse(Socks5Protocol.ATYP_IPV4, ByteArray(16), 53, byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DnsTcpFraming.buildUdpResponse(Socks5Protocol.ATYP_IPV6, ByteArray(4), 53, byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DnsTcpFraming.buildUdpResponse(0x02, ByteArray(4), 53, byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DnsTcpFraming.buildUdpResponse(Socks5Protocol.ATYP_IPV4, byteArrayOf(1, 1, 1, 1), 70000, byteArrayOf(1))
        }
    }

    @Test
    fun parseUdpHeaderReadsCloudflareDnsQueryFromHev() {
        val query = dnsQuery()
        val pkt = byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + query
        val h = DnsTcpFraming.parseUdpHeader(pkt)!!
        assertEquals(Socks5Protocol.ATYP_IPV4, h.atyp)
        assertEquals("1.1.1.1", h.dstHost)
        assertEquals(53, h.dstPort)
        assertEquals(10, h.payloadOffset)
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), h.dstAddr)
        assertArrayEquals(query, pkt.copyOfRange(h.payloadOffset, pkt.size))
    }

    @Test
    fun parseUdpHeaderReadsGoogleDnsQueryFromHev() {
        val query = dnsQuery()
        val pkt = byteArrayOf(0, 0, 0, 1, 8, 8, 8, 8, 0, 53) + query
        val h = DnsTcpFraming.parseUdpHeader(pkt)!!
        assertEquals("8.8.8.8", h.dstHost)
        assertEquals(53, h.dstPort)
        assertArrayEquals(query, pkt.copyOfRange(h.payloadOffset, pkt.size))
    }

    @Test
    fun parseUdpHeaderReadsIpv6Destination() {
        val addr = ByteArray(16) { (it + 0x10).toByte() }
        val pkt = byteArrayOf(0, 0, 0, 4) + addr + byteArrayOf(0, 53, 0xAA.toByte(), 0xBB.toByte())
        val h = DnsTcpFraming.parseUdpHeader(pkt)!!
        assertEquals(Socks5Protocol.ATYP_IPV6, h.atyp)
        assertArrayEquals(addr, h.dstAddr)
        assertEquals(53, h.dstPort)
        assertEquals(22, h.payloadOffset)
        assertEquals(2, pkt.size - h.payloadOffset)
    }

    @Test
    fun parseUdpHeaderReadsDomainDestination() {
        val domain = "dns.google".toByteArray()
        val pkt = byteArrayOf(0, 0, 0, 3, domain.size.toByte()) + domain + byteArrayOf(0, 53, 1, 2)
        val h = DnsTcpFraming.parseUdpHeader(pkt)!!
        assertEquals(Socks5Protocol.ATYP_DOMAIN, h.atyp)
        assertEquals("dns.google", h.dstHost)
        assertArrayEquals(domain, h.dstAddr)
        assertEquals(53, h.dstPort)
        assertEquals(4 + 1 + domain.size + 2, h.payloadOffset)
    }

    @Test
    fun parseUdpHeaderRejectsMalformedPackets() {
        val query = dnsQuery()
        val valid = byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + query
        assertNull("너무 짧음", DnsTcpFraming.parseUdpHeader(byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0)))
        assertNull("RSV 비0", DnsTcpFraming.parseUdpHeader(byteArrayOf(1, 0, 0, 1, 1, 1, 1, 1, 0, 53)))
        assertNull("FRAG 비0", DnsTcpFraming.parseUdpHeader(byteArrayOf(0, 0, 1, 1, 1, 1, 1, 1, 0, 53)))
        assertNull("잘못된 ATYP", DnsTcpFraming.parseUdpHeader(byteArrayOf(0, 0, 0, 2, 1, 1, 1, 1, 0, 53)))
        assertNull("IPv4 주소 잘림", DnsTcpFraming.parseUdpHeader(byteArrayOf(0, 0, 0, 1, 1, 1, 0, 53, 0)))
        assertNull("포트 잘림", DnsTcpFraming.parseUdpHeader(byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0)))
        assertNull("도메인 길이 0", DnsTcpFraming.parseUdpHeader(byteArrayOf(0, 0, 0, 3, 0, 0, 53, 0, 0, 0)))
        assertNull("도메인 잘림", DnsTcpFraming.parseUdpHeader(byteArrayOf(0, 0, 0, 3, 10, 1, 2, 0, 53, 0)))
        assertEquals("정상 패킷은 파싱", 53, DnsTcpFraming.parseUdpHeader(valid)!!.dstPort)
        // length 인자로 buf 앞부분만 보게 하면 뒤의 쓰레기 바이트를 무시한다
        val padded = valid + byteArrayOf(0x55, 0x66, 0x77)
        val h = DnsTcpFraming.parseUdpHeader(padded, valid.size)!!
        assertEquals(valid.size - 10, padded.size - h.payloadOffset - 3)
    }

    @Test
    fun responseRoundTripThroughSocks5UdpHeader() {
        val query = dnsQuery()
        val queryPkt = byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + query
        val header = DnsTcpFraming.parseUdpHeader(queryPkt)!!
        val response = dnsResponse()
        val outPkt = DnsTcpFraming.buildUdpResponseFor(header, response)

        val parsed = DnsTcpFraming.parseUdpHeader(outPkt)!!
        assertEquals(header.atyp, parsed.atyp)
        assertArrayEquals(header.dstAddr, parsed.dstAddr)
        assertEquals("1.1.1.1", parsed.dstHost)
        assertEquals(53, parsed.dstPort)
        assertEquals(10, parsed.payloadOffset)
        assertArrayEquals(response, outPkt.copyOfRange(parsed.payloadOffset, outPkt.size))
    }

    @Test
    fun dnsTcpFramingOverSocks5RelayEndToEndBytes() {
        // 클라이언트(hev) UDP 53 질의 → 릴레이가 프레이밍 → 업스트림 응답 프레임 → SOCKS5 UDP 응답
        val query = dnsQuery()
        val queryPkt = byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + query
        val header = DnsTcpFraming.parseUdpHeader(queryPkt)!!
        val udpPayload = queryPkt.copyOfRange(header.payloadOffset, queryPkt.size)
        assertArrayEquals(query, udpPayload)

        val framedQuery = DnsTcpFraming.frame(udpPayload)
        assertEquals(0, framedQuery[0].toInt())
        assertEquals(udpPayload.size, framedQuery[1].toInt() and 0xFF)
        assertArrayEquals(udpPayload, framedQuery.copyOfRange(2, framedQuery.size))

        val response = dnsResponse()
        val upstreamFrame = DnsTcpFraming.frame(response)
        val input = DataInputStream(ByteArrayInputStream(upstreamFrame))
        val readBack = DnsTcpFraming.readFramed(input)!!
        assertArrayEquals(response, readBack)

        val replyPkt = DnsTcpFraming.buildUdpResponseFor(header, readBack)
        assertEquals(0, replyPkt[0].toInt())
        assertEquals(0, replyPkt[1].toInt())
        assertEquals(0, replyPkt[2].toInt())
        assertEquals(1, replyPkt[3].toInt())
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), replyPkt.copyOfRange(4, 8))
        assertEquals(0, replyPkt[8].toInt())
        assertEquals(53, replyPkt[9].toInt())
        assertArrayEquals(response, replyPkt.copyOfRange(10, replyPkt.size))
    }

    // ── 4. 소스 회귀 검사 ─────────────────────────────────────────────────

    @Test
    fun vpnServiceUsesPolicyDnsServersAndMapDnsHelper() {
        val f = source("BraveVPNService.kt")
        assertNotNull(f)
        val src = f!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }

        assertTrue(
            "원격 클라이언트 DNS 서버는 ClientNetworkPolicy.dnsServersForMode(mode) 로 결정해야 한다",
            codeLines.any { it.contains("ClientNetworkPolicy.dnsServersForMode(mode)") }
        )
        assertTrue(
            "builder 에 정책이 준 DNS 서버를 추가해야 한다",
            codeLines.any { it.contains("builder.addDnsServer(dns)") }
        )
        assertFalse(
            "198.18.0.2 하드코딩 addDnsServer 가 남아 있으면 local/원격 구분이 깨진다",
            codeLines.any { it.contains("addDnsServer(\"198.18.0.2\")") }
        )
        assertTrue(
            "mapdns 사용 여부는 ClientNetworkPolicy.useMapDns(mode) 로 결정해야 한다",
            codeLines.any { it.contains("ClientNetworkPolicy.useMapDns(mode)") }
        )
        assertTrue(
            "hev socks5.udp 는 ClientNetworkPolicy.hevUdpMode(mode) 로 결정해야 한다",
            codeLines.any { it.contains("ClientNetworkPolicy.hevUdpMode(mode)") }
        )
        assertTrue(
            "mapdns 블록은 if (useMapDns) 안에서만 추가해야 한다",
            codeLines.any { it.contains("if (useMapDns)") }
        )
        val guardIdx = codeLines.indexOfFirst { it.contains("if (useMapDns)") }
        val mapDnsIdx = codeLines.indexOfFirst { it.contains("\"mapdns:\"") }
        assertTrue("guardIdx=$guardIdx mapDnsIdx=$mapDnsIdx", guardIdx >= 0 && mapDnsIdx > guardIdx)
        assertTrue(
            "DNS 설정 진단 로그가 있어야 한다",
            src.contains("DNS 설정(mode=\$mode): servers=") && src.contains("mapdns=\$useMapDns hev.udp=\$udpMode")
        )
    }

    @Test
    fun relayForwardsUdp53OverTcpDnsViaUpstreamConnect() {
        val f = source("Socks5Server.kt")
        assertNotNull(f)
        val src = f!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }

        assertTrue(
            "dp == 53 이고 relayUpstreamHost != null 일 때만 TCP DNS 로 포워딩해야 한다",
            codeLines.any { it.contains("dp == DnsTcpFraming.DNS_PORT && relayUpstreamHost != null") }
        )
        assertTrue("pool.execute 로 비동기 처리해야 한다", codeLines.any { it.contains("pool.execute") })
        assertTrue(
            "dnsQueryViaTcp 를 호출해야 한다",
            codeLines.any { it.contains("dnsQueryViaTcp(upHost, upPort, query)") }
        )
        assertTrue(
            "업스트림 TCP DNS 는 이미 동작하는 connectViaUpstream 을 써야 한다",
            codeLines.any { it.contains("connectViaUpstream(upHost, upPort, server, port)") }
        )
        assertTrue(
            "1.1.1.1 → 8.8.8.8 순서 목록은 DnsTcpFraming.UPSTREAM_DNS_SERVERS",
            codeLines.any { it.contains("DnsTcpFraming.UPSTREAM_DNS_SERVERS") }
        )
        assertTrue("writeFramed 로 질의를 보내야 한다", codeLines.any { it.contains("DnsTcpFraming.writeFramed(uo, query)") })
        assertTrue("readFramed 로 응답을 읽어야 한다", codeLines.any { it.contains("DnsTcpFraming.readFramed(ui)") })
        assertTrue(
            "원래 목적지 IP/포트를 출발지로 한 SOCKS5 UDP 응답을 조립해야 한다",
            codeLines.any { it.contains("DnsTcpFraming.buildUdpResponse(at, replyAddrCopy, dp, dnsResp)") }
        )
        assertTrue(
            "us.send 로 hev(clientAddr:clientPort)에게 돌려줘야 한다",
            codeLines.any { it.contains("us.send(replyPkt)") } &&
                codeLines.any { it.contains("DatagramPacket(out, out.size, clientAddr, replyPort)") }
        )
        assertTrue(
            "DNS-over-TCP 응답 대기 시간은 짧게(DNS_TCP_TIMEOUT_MS) 제한한다",
            codeLines.any { it.contains("sock.soTimeout = DNS_TCP_TIMEOUT_MS") } &&
                src.contains("DNS_TCP_TIMEOUT_MS = 5_000")
        )
        assertTrue(
            "성공/실패 진단은 DiagLogThrottle 로 남긴다",
            codeLines.any { it.contains("dnsTcpOkThrottle.shouldLog(") } &&
                codeLines.any { it.contains("dnsTcpFailThrottle.shouldLog(") } &&
                src.contains("DNS-over-TCP 성공") && src.contains("DNS-over-TCP 실패")
        )
        // DNS 53 분기가 업스트림 UDP 전송보다 먼저 와야 한다
        val dnsIdx = codeLines.indexOfFirst { it.contains("if (dp == DnsTcpFraming.DNS_PORT && relayUpstreamHost != null)") }
        val udpSendIdx = codeLines.indexOfFirst { it.contains("upUs.send(sp)") }
        assertTrue("DNS 분기($dnsIdx)가 업스트림 UDP 전송($udpSendIdx)보다 앞서야 한다", dnsIdx >= 0 && udpSendIdx > dnsIdx)
    }

    @Test
    fun versionIs139AndCode22() {
        val g = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .firstOrNull { it.isFile }
        assertNotNull(g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 23"))
        assertTrue(src.contains("versionName = \"1.40\""))
        val main = source("MainActivity.kt")!!.readText()
        assertTrue(main.contains("?: \"1.40\""))
        assertTrue(main.contains("\"1.40\""))
    }
}
