package com.myinternet.share

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.23 SOCKS5 바이트 조립·해석 검증(지연 측정·자가 진단이 함께 쓰는 규칙). */
class Socks5ProtocolTest {

    @Test
    fun greetingAsksForNoAuth() {
        assertArrayEquals(byteArrayOf(5, 1, 0), Socks5Protocol.greeting())
    }

    @Test
    fun connectRequestForIpv4() {
        val req = Socks5Protocol.connectRequest("1.2.3.4", 443)
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 1, 1, 2, 3, 4, 0x01, 0xBB.toByte()),
            req
        )
    }

    @Test
    fun connectRequestForDomain() {
        val req = Socks5Protocol.connectRequest("www.gstatic.com", 80)
        assertEquals(5, req[0].toInt())
        assertEquals(1, req[1].toInt())
        assertEquals(0, req[2].toInt())
        assertEquals(3, req[3].toInt())
        assertEquals(15, req[4].toInt())            // "www.gstatic.com" 길이
        assertEquals('w'.code.toByte(), req[5])
        assertEquals(80, ((req[req.size - 2].toInt() and 0xFF) shl 8) or (req[req.size - 1].toInt() and 0xFF))
    }

    @Test
    fun connectRequestForIpv6() {
        val req = Socks5Protocol.connectRequest("2001:db8::1", 8080)
        assertEquals(4, req[3].toInt())
        assertEquals(22, req.size)
        assertEquals(0x20, req[4].toInt())
        assertEquals(0x01, req[5].toInt())
    }

    @Test
    fun replySizeDependsOnAddressType() {
        assertEquals(10, Socks5Protocol.replySize(byteArrayOf(5, 0, 0, 1), 4))
        assertEquals(22, Socks5Protocol.replySize(byteArrayOf(5, 0, 0, 4), 4))
        assertEquals(7 + 15, Socks5Protocol.replySize(byteArrayOf(5, 0, 0, 3, 15), 5))
        assertEquals(-1, Socks5Protocol.replySize(byteArrayOf(4, 0, 0, 1), 4))
        assertEquals(-1, Socks5Protocol.replySize(byteArrayOf(5, 0, 0, 3), 4))
    }

    @Test
    fun parsesBoundIpv4Address() {
        val reply = byteArrayOf(5, 0, 0, 1, 8, 8, 8, 8, 0x00, 0x35)
        assertEquals("8.8.8.8:53", Socks5Protocol.parseBoundAddress(reply))
    }

    @Test
    fun parsesBoundDomainAddress() {
        val reply = byteArrayOf(5, 0, 0, 3, 3) + "abc".toByteArray() + byteArrayOf(0x1F, 0x90.toByte())
        assertEquals("abc:8080", Socks5Protocol.parseBoundAddress(reply))
    }

    @Test
    fun describesReplyCodes() {
        assertEquals("성공", Socks5Protocol.describeReply(0))
        assertEquals("연결 거부됨", Socks5Protocol.describeReply(5))
        assertTrue(Socks5Protocol.describeReply(99).contains("99"))
    }

    @Test
    fun ipv4ParsingValidates() {
        assertNotNull(Socks5Protocol.parseIpv4("192.168.0.1"))
        assertNull(Socks5Protocol.parseIpv4("192.168.0"))
        assertNull(Socks5Protocol.parseIpv4("192.168.0.256"))
        assertNull(Socks5Protocol.parseIpv4("a.b.c.d"))
        assertNull(Socks5Protocol.parseIpv4("www.google.com"))
    }

    @Test
    fun ipv6ParsingHandlesCompression() {
        assertNotNull(Socks5Protocol.parseIpv6("2001:db8::1"))
        assertNotNull(Socks5Protocol.parseIpv6("::1"))
        assertNotNull(Socks5Protocol.parseIpv6("fe80:0:0:0:0:0:0:1"))
        assertNull(Socks5Protocol.parseIpv6("2001:db8"))
        assertNull(Socks5Protocol.parseIpv6("zzzz::1"))
    }

    @Test
    fun udpAssociateUsesZeroAddress() {
        val req = Socks5Protocol.udpAssociateRequest()
        assertEquals(3, req[1].toInt())
        assertEquals(1, req[3].toInt())
        assertEquals(10, req.size)
    }
}
