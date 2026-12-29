package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * v1.43 단위 테스트: 원격 클라이언트 DNS-over-TCP 응답 실패 처리.
 *
 *  A. DnsTcpFraming.servfailResponse — 질문만 남기고 QR=1·RA=1·RCODE=2(SERVFAIL) 응답을 만든다.
 *  B. DnsTcpFraming.shouldFailoverRcode — SERVFAIL(2)·REFUSED(5) 이면 다음 DNS 서버로 넘어간다.
 *  C. 소스 회귀 검사: Socks5Server 가 전체 실패 시 SERVFAIL 로 답하고, SERVFAIL/REFUSED 응답이면
 *     다른 업스트림 서버(8.8.8.8 ↔ 1.1.1.1)로 넘어가며, 모두 실패하면 마지막 응답을 돌려준다.
 *  D. 버전 1.43 / versionCode 26.
 */
class V143DnsServfailFailoverTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    private fun text(name: String): String = source(name)!!.readText()

    private fun buildGradle(): File? = listOf(
        File("build.gradle.kts"),
        File("app/build.gradle.kts")
    ).firstOrNull { it.isFile }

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

    @Test
    fun servfailResponseKeepsQuestionAndSetsRcode2() {
        val q = dnsQuery(name = "app.example.com", id = 0xBEEF)
        val r = DnsTcpFraming.servfailResponse(q)
        assertNotNull(r)
        r!!
        assertEquals(q.size, r.size)
        assertEquals(0xBEEF, DnsTcpFraming.decodeLength(r[0].toInt(), r[1].toInt()))
        // QR=1, RD 유지
        assertEquals(0x80 or 0x01, r[2].toInt() and 0xFF)
        // RA=1, RCODE=SERVFAIL(2)
        assertEquals(0x80 or 2, r[3].toInt() and 0xFF)
        assertEquals(DnsTcpFraming.DNS_RCODE_SERVFAIL, DnsTcpFraming.responseRcode(r))
        assertEquals(1, DnsTcpFraming.questionCount(r))
        assertEquals(0, DnsTcpFraming.decodeLength(r[6].toInt(), r[7].toInt()))
        assertEquals(0, DnsTcpFraming.decodeLength(r[8].toInt(), r[9].toInt()))
        assertEquals(0, DnsTcpFraming.decodeLength(r[10].toInt(), r[11].toInt()))
        // 질문 영역은 그대로
        assertTrue(r.copyOfRange(12, r.size).contentEquals(q.copyOfRange(12, q.size)))
        // NOERROR 빈 응답과 다르다
        val empty = DnsTcpFraming.emptyNoDataResponse(q)!!
        assertEquals(0, DnsTcpFraming.responseRcode(empty))
        assertFalse(r.contentEquals(empty))
    }

    @Test
    fun servfailResponseReturnsNullForMalformedQuery() {
        assertNull(DnsTcpFraming.servfailResponse(ByteArray(0)))
        assertNull(DnsTcpFraming.servfailResponse(ByteArray(11)))
        assertNull(DnsTcpFraming.servfailResponse(ByteArray(12)))
        val truncated = dnsQuery("abcdef.example.com").copyOf(18)
        assertNull(DnsTcpFraming.servfailResponse(truncated))
    }

    @Test
    fun shouldFailoverOnServfailOrRefusedOnly() {
        assertTrue(DnsTcpFraming.shouldFailoverRcode(2))
        assertTrue(DnsTcpFraming.shouldFailoverRcode(5))
        assertFalse(DnsTcpFraming.shouldFailoverRcode(0))
        assertFalse(DnsTcpFraming.shouldFailoverRcode(3)) // NXDOMAIN 은 정상 답
        assertFalse(DnsTcpFraming.shouldFailoverRcode(-1))
        assertEquals(DnsTcpFraming.DNS_RCODE_REFUSED, 5)
    }

    @Test
    fun socks5ServerSendsServfailWhenAllUpstreamsFail() {
        val src = text("Socks5Server.kt")
        assertTrue("전체 실패 시 SERVFAIL 응답을 보내야 한다", src.contains("val sf = DnsTcpFraming.servfailResponse(query)"))
        assertTrue(src.contains("DnsTcpFraming.buildUdpResponse(at, replyAddrCopy, dp, sf)"))
        assertTrue(src.contains("if (sf != null && running)"))
        assertTrue("SERVFAIL 로그 문구", src.contains("SERVFAIL"))
    }

    @Test
    fun socks5ServerFailsOverToBackupDnsOnServfail() {
        val src = text("Socks5Server.kt")
        assertTrue(src.contains("val rcode = DnsTcpFraming.responseRcode(resp)"))
        assertTrue(src.contains("if (DnsTcpFraming.shouldFailoverRcode(rcode) && idx < servers.size - 1)"))
        assertTrue(src.contains("failoverResp = resp to \"\$server:\$port\""))
        assertTrue(src.contains("failoverResp?.let { return it }"))
        assertTrue(src.contains("for ((idx, serverPort) in servers.withIndex())"))
    }

    @Test
    fun versionIs143AndCode26() {
        val src = buildGradle()!!.readText()
        assertTrue(src.contains("versionCode = 26"))
        assertTrue(src.contains("versionName = \"1.43\""))
        val main = text("MainActivity.kt")
        assertTrue(main.contains("?: \"1.43\""))
        assertTrue(main.contains("\"1.43\""))
    }
}
