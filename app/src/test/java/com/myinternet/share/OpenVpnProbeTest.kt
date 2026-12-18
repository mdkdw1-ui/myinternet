package com.myinternet.share

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** v1.24 임시 OpenVPN: 하드리셋 패킷·TCP 프레이밍·후보 선별 점수 테스트. */
class OpenVpnProbeTest {

    private fun server(ip: String, speed: Long = 100_000_000, score: Long = 100_000, uptime: Long = 86400): VpnGateServer {
        val cfg = OvpnConfigParser.parse(
            """
            client
            dev tun
            proto tcp
            remote $ip 443
            <ca>
            AAAA
            </ca>
            """.trimIndent()
        )
        return VpnGateServer(
            hostName = "h", ip = ip, score = score, pingMs = 10, speedBps = speed,
            countryLong = "Japan", countryShort = "JP", sessions = 10, uptimeSec = uptime,
            operator = "", message = "", configBase64 = "", ovpn = cfg
        )
    }

    @Test
    fun hardResetClientPacketMatchesOpenVpnLayout() {
        val sid = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val p = OpenVpnProbe.buildHardResetPacket(sid)
        assertEquals(14, p.size)
        assertEquals(0x38.toByte(), p[0])
        assertArrayEquals(sid, p.copyOfRange(1, 9))
        for (i in 9 until 14) assertEquals(0.toByte(), p[i])
    }

    @Test
    fun hardResetPacketRejectsWrongSessionLength() {
        var threw = false
        try {
            OpenVpnProbe.buildHardResetPacket(ByteArray(4))
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun serverReplyValidationChecksOpcodeAndLength() {
        val good = ByteArray(14).also { it[0] = 0x40 } // opcode 8 << 3
        assertTrue(OpenVpnProbe.isHardResetServerReply(good))
        assertEquals(8, OpenVpnProbe.opcodeOf(good))

        val client = ByteArray(14).also { it[0] = 0x38 }
        assertFalse(OpenVpnProbe.isHardResetServerReply(client))

        assertFalse(OpenVpnProbe.isHardResetServerReply(ByteArray(5).also { it[0] = 0x40 }))
        assertFalse(OpenVpnProbe.isHardResetServerReply(ByteArray(0)))
        assertEquals(-1, OpenVpnProbe.opcodeOf(ByteArray(0)))
    }

    @Test
    fun tcpFramingAddsBigEndianLengthAndRoundTrips() {
        val pkt = OpenVpnProbe.buildHardResetPacket(byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2))
        val framed = OpenVpnProbe.frameTcp(pkt)
        assertEquals(16, framed.size)
        assertEquals(0.toByte(), framed[0])
        assertEquals(14.toByte(), framed[1])
        val read = OpenVpnProbe.readTcpPacket(ByteArrayInputStream(framed))
        assertNotNull(read)
        assertArrayEquals(pkt, read)
        assertNull(OpenVpnProbe.readTcpPacket(ByteArrayInputStream(ByteArray(0))))
        assertNull(OpenVpnProbe.readTcpPacket(ByteArrayInputStream(byteArrayOf(0, 5, 1))))
    }

    @Test
    fun rankingPrefersHandshakeVerifiedThenScoreThenLatency() {
        val a = ServerProbe(server("1.1.1.1"), reachable = true, handshakeOk = false, latencyMs = 10, proto = "tcp")
        val b = ServerProbe(server("2.2.2.2"), reachable = true, handshakeOk = true, latencyMs = 120, proto = "tcp")
        val c = ServerProbe(server("3.3.3.3"), reachable = true, handshakeOk = true, latencyMs = 30, proto = "tcp")
        val dead = ServerProbe(server("4.4.4.4"), reachable = false, handshakeOk = false, latencyMs = 0, proto = "tcp", error = "timeout")

        val ranked = OpenVpnProbe.rankUsable(listOf(a, b, c, dead))
        assertEquals(2, ranked.size)
        assertTrue(ranked.all { it.handshakeOk })
        assertEquals("3.3.3.3", ranked[0].server.ip) // 같은 품질이면 지연이 낮은 쪽
        assertEquals("2.2.2.2", ranked[1].server.ip)
        assertFalse(ranked.any { it.server.ip == "4.4.4.4" })
    }

    @Test
    fun rankingFallsBackToReachableWhenNoHandshakeSucceeded() {
        val a = ServerProbe(server("1.1.1.1"), true, false, 50, "tcp")
        val b = ServerProbe(server("2.2.2.2"), true, false, 200, "tcp")
        val dead = ServerProbe(server("3.3.3.3"), false, false, 0, "tcp")
        val ranked = OpenVpnProbe.rankUsable(listOf(a, b, dead))
        assertEquals(2, ranked.size)
        assertEquals("1.1.1.1", ranked[0].server.ip)
        assertEquals("2.2.2.2", ranked[1].server.ip)
    }

    @Test
    fun scoreReflectsLatencySpeedUptimeAndHandshake() {
        val baseServer = server("1.1.1.1", speed = 100_000_000, score = 100_000, uptime = 86400)
        val fast = ServerProbe(baseServer, true, true, 20, "tcp")
        val slow = ServerProbe(baseServer, true, true, 400, "tcp")
        val noHs = ServerProbe(baseServer, true, false, 20, "tcp")
        val fasterLink = ServerProbe(server("2.2.2.2", speed = 500_000_000), true, true, 20, "tcp")
        val dead = ServerProbe(baseServer, false, false, 0, "tcp")

        assertTrue(OpenVpnProbe.scoreOf(fast) > OpenVpnProbe.scoreOf(slow))
        assertTrue(OpenVpnProbe.scoreOf(fast) > OpenVpnProbe.scoreOf(noHs))
        assertTrue(OpenVpnProbe.scoreOf(fasterLink) > OpenVpnProbe.scoreOf(fast))
        assertEquals(0.0, OpenVpnProbe.scoreOf(dead), 0.0001)
    }
}
