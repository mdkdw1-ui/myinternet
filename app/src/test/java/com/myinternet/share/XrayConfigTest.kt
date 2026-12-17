package com.myinternet.share

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23 핵심 설정 생성 검증 — "내장 Xray 우회가 망가지지 않았는지"를 빠르게 확인하는 회귀 테스트.
 *
 * 2026-12-16 에 실제로 고장을 냈던 세 가지(설정 실패 지점)를 고정한다:
 *  1) DNS 198.18.0.2:53 질의가 프록시로 새어 무응답 → dns-out 라우팅 규칙이 반드시 있어야 한다.
 *  2) QUIC(UDP 443) 차단 → Vision/Hysteria2 에서 영상이 멈추던 문제.
 *  3) Hysteria2 auth 는 settings 가 아니라 streamSettings.hysteriaSettings 에 들어가야 한다.
 */
class XrayConfigTest {

    private val realityVless =
        "vless://11111111-2222-3333-4444-555555555555@193.123.167.118:9443" +
            "?encryption=none&security=reality&sni=www.microsoft.com&fp=chrome&pbk=PUBKEY123" +
            "&sid=abcd&spx=%2F&type=tcp&flow=xtls-rprx-vision#Yantai-VLESS"

    private val pin = "bf5eb824" + "0".repeat(56)

    private val hysteria2 =
        "hysteria2://password123@193.123.167.118:8443?sni=bing.com&pinSHA256=$pin#Yantai-HY2"

    private fun vlessConfig(): JSONObject = JSONObject(
        EmbeddedXrayManager.buildXrayConfigJson(realityVless, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, null)
    )

    private fun hysteriaConfig(): JSONObject = JSONObject(
        EmbeddedXrayManager.buildXrayConfigJson(hysteria2, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, null)
    )

    private fun routingRules(root: JSONObject) =
        root.getJSONObject("routing").getJSONArray("rules")

    private fun findRule(root: JSONObject, outboundTag: String, port: Int, network: String): JSONObject? {
        val rules = routingRules(root)
        for (i in 0 until rules.length()) {
            val r = rules.getJSONObject(i)
            if (r.optString("outboundTag") != outboundTag) continue
            if (r.optString("network") != network) continue
            val p = r.opt("port")
            if (p != null && p.toString() == port.toString()) return r
        }
        return null
    }

    @Test
    fun socksInboundListensLocally() {
        val inbound = vlessConfig().getJSONArray("inbounds").getJSONObject(0)
        assertEquals("socks", inbound.getString("protocol"))
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(EmbeddedXrayManager.DEFAULT_SOCKS_PORT, inbound.getInt("port"))
        assertTrue(inbound.getJSONObject("settings").getBoolean("udp"))
    }

    @Test
    fun fakeDnsQueriesGoToDnsOutbound() {
        val config = vlessConfig()
        val dnsOut = findRule(config, "dns-out", 53, "udp")
        assertNotNull("dns-out 규칙이 없으면 198.18.0.2:53 질의가 서버로 새어 멈춘다", dnsOut)
        assertEquals("198.18.0.2", dnsOut!!.getJSONArray("ip").getString(0))
        // dns 아웃바운드도 함께 있어야 한다
        val outbounds = config.getJSONArray("outbounds")
        var hasDnsOut = false
        for (i in 0 until outbounds.length()) {
            val o = outbounds.getJSONObject(i)
            if (o.optString("tag") == "dns-out" && o.optString("protocol") == "dns") hasDnsOut = true
        }
        assertTrue("dns 아웃바운드가 없으면 규칙이 non existing outTag 로 무시된다", hasDnsOut)
    }

    @Test
    fun quicUdp443IsBlocked() {
        val block = findRule(vlessConfig(), "block", 443, "udp")
        assertNotNull("UDP 443 차단 규칙이 없으면 유튜브·브라우저가 멈출 수 있다", block)
        assertNotNull(findRule(hysteriaConfig(), "block", 443, "udp"))
    }

    @Test
    fun vlessRealityKeepsVisionFlowAndKeys() {
        val out = vlessConfig().getJSONArray("outbounds").getJSONObject(0)
        assertEquals("vless", out.getString("protocol"))
        val user = out.getJSONObject("settings").getJSONArray("vnext")
            .getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals("11111111-2222-3333-4444-555555555555", user.getString("id"))
        assertEquals("xtls-rprx-vision", user.getString("flow"))
        val stream = out.getJSONObject("streamSettings")
        assertEquals("reality", stream.getString("security"))
        val reality = stream.getJSONObject("realitySettings")
        assertEquals("PUBKEY123", reality.getString("publicKey"))
        assertEquals("www.microsoft.com", reality.getString("serverName"))
        assertEquals("abcd", reality.getString("shortId"))
    }

    @Test
    fun vlessKeepsTcpKeepAliveForHotelWifi() {
        val sockopt = vlessConfig().getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("sockopt")
        assertEquals(30, sockopt.getInt("tcpKeepAliveIdle"))
        assertEquals(15, sockopt.getInt("tcpKeepAliveInterval"))
        assertEquals(120000, sockopt.getInt("tcpUserTimeout"))
    }

    @Test
    fun hysteriaAuthGoesToStreamSettings() {
        val out = hysteriaConfig().getJSONArray("outbounds").getJSONObject(0)
        assertEquals("hysteria", out.getString("protocol"))

        val settings = out.getJSONObject("settings")
        assertEquals("193.123.167.118", settings.getString("address"))
        assertEquals(8443, settings.getInt("port"))
        assertFalse("settings 에 auth 를 넣으면 조용히 무시된다", settings.has("auth"))

        val hy = out.getJSONObject("streamSettings").getJSONObject("hysteriaSettings")
        assertEquals("password123", hy.getString("auth"))
        assertEquals(2, hy.getInt("version"))
        assertEquals(60, hy.getInt("udpIdleTimeout"))
    }

    @Test
    fun hysteriaKeepsQuicTuning() {
        val quic = hysteriaConfig().getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask").getJSONObject("quicParams")
        assertEquals(10, quic.getInt("keepAlivePeriod"))
        assertEquals(60, quic.getInt("maxIdleTimeout"))
    }

    @Test
    fun hysteriaUsesPinnedCertificateNotInsecure() {
        val tls = hysteriaConfig().getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals("bing.com", tls.getString("serverName"))
        assertTrue(tls.getString("pinnedPeerCertSha256").startsWith("bf5eb824"))
        assertFalse("v26.11.9 는 allowInsecure 를 거부한다", tls.has("allowInsecure"))
    }

    @Test
    fun invalidRealityLinkFailsFast() {
        val broken = "vless://uuid@1.2.3.4:443?security=reality&type=tcp"
        var threw = false
        try {
            EmbeddedXrayManager.buildXrayConfigJson(broken, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, null)
        } catch (t: Throwable) {
            threw = true
            assertTrue(t.message!!.contains("pbk"))
        }
        assertTrue("pbk 없는 Reality 링크는 저장 단계에서 걸러져야 한다", threw)
    }

    @Test
    fun additionalJsonProfileGetsDnsAndQuicFixes() {
        val json = "{\"outbounds\":[{\"tag\":\"proxy\",\"protocol\":\"vless\"}]}"
        val config = JSONObject(EmbeddedXrayManager.buildXrayConfigJson(json, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, null))
        assertNotNull(findRule(config, "dns-out", 53, "udp"))
        assertNotNull("dns 설정이 추가되어야 한다", config.optJSONObject("dns"))
    }
}
