package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** v1.24 VPNGate CSV 파싱·최근 50개 추출 정렬 테스트. */
class VpnGateCsvParserTest {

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
        <cert>
        -----BEGIN CERTIFICATE-----
        BBBB
        -----END CERTIFICATE-----
        </cert>
        <key>
        -----BEGIN RSA PRIVATE KEY-----
        CCCC
        -----END RSA PRIVATE KEY-----
        </key>
    """.trimIndent()

    private fun b64(ip: String, port: Int = 443): String =
        Base64.getEncoder().encodeToString(ovpn(ip, port).toByteArray(Charsets.UTF_8))

    private val header15 =
        "#HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64"

    private fun row(
        host: String,
        ip: String,
        score: Long,
        ping: Int,
        speed: Long,
        country: String,
        cc: String,
        config: String,
        message: String = ""
    ): String {
        val msg = if (message.contains(',') || message.contains('"')) {
            "\"" + message.replace("\"", "\"\"") + "\""
        } else message
        return listOf(
            host, ip, score.toString(), ping.toString(), speed.toString(), country, cc,
            "10", "3600", "100", "1000", "2weeks", "op", msg, config
        ).joinToString(",")
    }

    @Test
    fun splitCsvHandlesQuotedCommasAndQuotes() {
        val f = VpnGateCsvParser.splitCsvLine("a,b,\"hello, world\",\"say \"\"hi\"\"\",z")
        assertEquals(listOf("a", "b", "hello, world", "say \"hi\"", "z"), f)
    }

    @Test
    fun parses15ColumnModernFormatWithQuotedMessage() {
        val csv = buildString {
            appendLine("*vpn_servers")
            appendLine(header15)
            appendLine(row("jp-1", "219.100.37.55", 2975276, 17, 385587011, "Japan", "JP", b64("219.100.37.55"), "hello, world"))
            appendLine("*")
        }
        val res = VpnGateCsvParser.parse(csv)
        assertEquals("", res.error)
        assertEquals(1, res.totalRows)
        assertEquals(0, res.skippedRows)
        val s = res.servers[0]
        assertEquals("219.100.37.55", s.ip)
        assertEquals("Japan", s.country)
        assertEquals("JP", s.countryShort)
        assertEquals(2975276L, s.score)
        assertEquals(17, s.pingMs)
        assertEquals(385587011L, s.speedBps)
        assertEquals("tcp", s.ovpn.proto)
        assertEquals(443, s.ovpn.primaryRemote?.port)
        assertEquals("hello, world", s.message)
    }

    @Test
    fun parsesClassic13ColumnFormatHeadered() {
        val header13 =
            "#HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,Logins,OpenVPN_ConfigData_Base64"
        val csv = buildString {
            appendLine("*vpn_servers")
            appendLine(header13)
            appendLine(
                listOf("kr-1", "1.2.3.4", "100", "12", "50000000", "Korea Republic of", "KR", "5", "100", "10", "10", "abc", b64("1.2.3.4"))
                    .joinToString(",")
            )
        }
        val res = VpnGateCsvParser.parse(csv)
        assertEquals(1, res.servers.size)
        assertEquals("Korea Republic of", res.servers[0].country)
        assertEquals("", res.servers[0].message)
    }

    @Test
    fun skipsBrokenBase64AndInvalidConfigs() {
        val csv = buildString {
            appendLine("*vpn_servers")
            appendLine(header15)
            appendLine(row("bad-b64", "1.1.1.1", 10, 5, 100, "X", "XX", "!!!not-base64!!!"))
            val invalidCfg = Base64.getEncoder().encodeToString("client\ndev tap\nremote 2.2.2.2 443\n".toByteArray())
            appendLine(row("bad-cfg", "2.2.2.2", 20, 5, 100, "Y", "YY", invalidCfg))
            appendLine(row("good", "3.3.3.3", 30, 5, 100, "Z", "ZZ", b64("3.3.3.3")))
            appendLine("*")
        }
        val res = VpnGateCsvParser.parse(csv)
        assertEquals(3, res.totalRows)
        assertEquals(2, res.skippedRows)
        assertEquals(1, res.servers.size)
        assertEquals("3.3.3.3", res.servers[0].ip)
    }

    @Test
    fun malformedOrEmptyCsvReportsError() {
        assertTrue(VpnGateCsvParser.parse("random text").error.isNotEmpty())
        val noData = VpnGateCsvParser.parse("*vpn_servers\n$header15\n*")
        assertTrue(noData.servers.isEmpty())
        assertTrue(noData.error.isNotEmpty())
    }

    @Test
    fun selectTopReturnsExactly50SortedByScore() {
        val csv = buildString {
            appendLine("*vpn_servers")
            appendLine(header15)
            for (i in 1..60) {
                val ip = "10.0.0.$i"
                appendLine(
                    row("h$i", ip, i.toLong() * 100, 100 - i, 1_000_000L * i, "C$i", "C$i", b64(ip, 1194 + i))
                )
            }
            appendLine("*")
        }
        val servers = VpnGateCsvParser.parse(csv).servers
        assertEquals(60, servers.size)
        val top = VpnGateSelector.selectTop(servers, 50)
        assertEquals(50, top.size)
        assertEquals(60L * 100, top.first().score)
        assertEquals(11L * 100, top.last().score)
        assertTrue(top.zipWithNext().all { it.first.score >= it.second.score })
    }

    @Test
    fun selectTopBreaksScoreTieBySpeedAndFiltersInvalid() {
        val good = arrayListOf(
            VpnGateServer("a", "1.1.1.1", 500, 20, 10_000_000, "A", "A", 1, 1, "", "", "", OvpnConfigParser.parse(ovpn("1.1.1.1"))),
            VpnGateServer("b", "2.2.2.2", 500, 20, 90_000_000, "B", "B", 1, 1, "", "", "", OvpnConfigParser.parse(ovpn("2.2.2.2"))),
            VpnGateServer("c", "3.3.3.3", 900, 20, 90_000_000, "C", "C", 1, 1, "", "", "", OvpnConfigParser.parse("dev tap\nremote 3.3.3.3 443"))
        )
        val top = VpnGateSelector.selectTop(good, 50)
        assertEquals(2, top.size)
        assertEquals("2.2.2.2", top[0].ip) // 같은 score 면 속도가 빠른 쪽이 위
        assertEquals("1.1.1.1", top[1].ip)
    }
}
