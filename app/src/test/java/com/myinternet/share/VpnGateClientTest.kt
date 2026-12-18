package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** v1.25 VPNGate 443 DNS·IPv4·DoH 우회 경로 단위 테스트. */
class VpnGateClientTest {

    @Test
    fun parseDohIpv4ExtractsOnlyARecordsAndDeduplicates() {
        val json = """
            {
              "Status": 0, "TC": false, "RD": true, "RA": true,
              "Question": [{"name": "www.vpngate.net.", "type": 1}],
              "Answer": [
                {"name": "www.vpngate.net.", "type": 5, "TTL": 60, "data": "vpngate.net."},
                {"name": "www.vpngate.net.", "type": 1, "TTL": 60, "data": "130.158.75.35"},
                {"name": "www.vpngate.net.", "type": 1, "TTL": 60, "data": "130.158.75.36"},
                {"name": "www.vpngate.net.", "type": 1, "TTL": 60, "data": "130.158.75.35"}
              ]
            }
        """.trimIndent()
        assertEquals(listOf("130.158.75.35", "130.158.75.36"), VpnGateClient.parseDohIpv4(json))
    }

    @Test
    fun parseDohIpv4FiltersInvalidAddressesAndRejectsErrorStatus() {
        val json = """
            {"Status":0,"Answer":[
              {"type":1,"data":"0.0.0.0"},
              {"type":1,"data":"127.0.0.1"},
              {"type":1,"data":"::"},
              {"type":1,"data":"255.255.255.255"},
              {"type":1,"data":"not-an-ip"},
              {"type":1,"data":"130.158.75.42"}
            ]}
        """.trimIndent()
        assertEquals(listOf("130.158.75.42"), VpnGateClient.parseDohIpv4(json))
        assertEquals(emptyList<String>(), VpnGateClient.parseDohIpv4("""{"Status":3,"Answer":[]}"""))
        assertEquals(emptyList<String>(), VpnGateClient.parseDohIpv4("not json"))
        assertEquals(emptyList<String>(), VpnGateClient.parseDohIpv4("""{"Status":0}"""))
    }

    @Test
    fun parseDohIpv4AcceptsLowercaseAliDnsStyleFields() {
        val json = """{"status":0,"answers":[{"type":1,"data":"130.158.75.38"}]}"""
        assertEquals(listOf("130.158.75.38"), VpnGateClient.parseDohIpv4(json))
    }

    @Test
    fun filterValidAddressesDropsUnspecifiedAndLoopbackAndPutsIpv4First() {
        val any6 = InetAddress.getByName("::")
        val any4 = InetAddress.getByName("0.0.0.0")
        val loop4 = InetAddress.getByName("127.0.0.1")
        val loop6 = InetAddress.getByName("::1")
        val v6 = InetAddress.getByName("2001:4860:4860::8888")
        val v4b = InetAddress.getByName("130.158.75.36")
        val v4a = InetAddress.getByName("130.158.75.35")

        assertTrue(any6.isAnyLocalAddress)
        assertTrue(any4.isAnyLocalAddress)
        assertTrue(loop6.isLoopbackAddress)

        val result = VpnGateClient.filterValidAddresses(listOf(any6, v6, any4, loop4, loop6, v4b, v4a, v4b))
        assertEquals(3, result.size)
        assertEquals("130.158.75.36", result[0].hostAddress)
        assertEquals("130.158.75.35", result[1].hostAddress)
        assertTrue(result[0] is Inet4Address)
        assertTrue(result[1] is Inet4Address)
        assertTrue(result[2] is Inet6Address)
    }

    @Test
    fun isValidIpv4RejectsUnspecifiedLoopbackMulticastAndMalformed() {
        assertTrue(VpnGateClient.isValidIpv4("130.158.75.35"))
        assertFalse(VpnGateClient.isValidIpv4("0.0.0.0"))
        assertFalse(VpnGateClient.isValidIpv4("127.0.0.1"))
        assertFalse(VpnGateClient.isValidIpv4("169.254.1.1"))
        assertFalse(VpnGateClient.isValidIpv4("224.0.0.1"))
        assertFalse(VpnGateClient.isValidIpv4("255.255.255.255"))
        assertFalse(VpnGateClient.isValidIpv4("::"))
        assertFalse(VpnGateClient.isValidIpv4("1.2.3"))
    }

    @Test
    fun readChunkedBodyDecodesChunksAndTrailers() {
        val raw = "5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\nX-Trailer: 1\r\n\r\n"
        val body = VpnGateClient.readChunkedBody(ByteArrayInputStream(raw.toByteArray(Charsets.US_ASCII)))
        assertEquals("hello world", String(body, Charsets.UTF_8))
    }

    @Test
    fun readChunkedBodyHandlesMultipleChunksWithSizeCapErrors() {
        val raw = "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n"
        val body = VpnGateClient.readChunkedBody(ByteArrayInputStream(raw.toByteArray(Charsets.US_ASCII)))
        assertEquals("abcdef", String(body, Charsets.UTF_8))
        var threw = false
        try {
            VpnGateClient.readChunkedBody(ByteArrayInputStream("zz\r\nx\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII)))
        } catch (e: java.io.IOException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun candidateProbeAddressesPrefersServerIpv4AndDropsUnspecified() {
        val cfg = OvpnConfigParser.parse("client\ndev tun\nproto tcp\nremote :: 443\n<ca>AA</ca>")
        val s = VpnGateServer("h", "130.158.75.35", 1, 1, 1, "JP", "JP", 1, 1, "", "", "", cfg)
        val addrs = OpenVpnProbe.candidateAddresses(s, "::")
        assertEquals(listOf("130.158.75.35"), addrs.map { it.hostAddress })
    }

    @Test
    fun candidateProbeAddressesFallsBackToRemoteHostWhenServerIpUnusable() {
        val cfg = OvpnConfigParser.parse("client\ndev tun\nproto tcp\nremote 130.158.75.38 443\n<ca>AA</ca>")
        val s = VpnGateServer("h", "::", 1, 1, 1, "JP", "JP", 1, 1, "", "", "", cfg)
        val addrs = OpenVpnProbe.candidateAddresses(s, "130.158.75.38")
        assertEquals(listOf("130.158.75.38"), addrs.map { it.hostAddress })
    }
}
