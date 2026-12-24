package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.40 단위 테스트: 클라 Play Store 업데이트 '대기 중...' 근본 수정 — 기반 망(underlying network) 선언.
 *
 * 확정 원인 (Android 13 AOSP 소스 확인):
 *  - v1.39 는 `builder.setMetered(false)` 만 추가했지만, Android 12~15 의
 *    `ConnectivityService.applyUnderlyingCapabilities` 는 선언된 기반 망이 비어 있으면
 *    (`setUnderlyingNetworks(emptyArray())` → hadUnderlyingNetworks=false)
 *    `metered = true` 로 덮어쓴다. VpnConfig.isMetered 기본값도 true 라 setMetered(false) 는
 *    "기반 망의 과금 여부를 상속하겠다" 는 뜻일 뿐이고, 상속할 기반 망이 없으면 항상 과금이다.
 *  - 그래서 VPN capabilities 에 NET_CAPABILITY_NOT_METERED 와 TRANSPORT_WIFI 가 없었고,
 *    Play Store·DownloadManager 의 'Wi-Fi(비과금)에서만 업데이트' 작업이 '대기 중...'으로 멈췄다.
 *  - 수정: 원격 클라이언트가 찾은 핫스팟 Wi-Fi 를 기반 망으로 선언(`setUnderlyingNetworks(arrayOf(wifiNet))`)
 *    + `setMetered(false)` → Android 가 Wi-Fi 의 NOT_METERED·TRANSPORT_WIFI 를 VPN 에 합쳐 준다.
 *    앱 VPN 은 requiresInternetValidation=false 라 VALIDATED/INTERNET 은 기반 망과 무관하게 부여된다.
 *  - 안전장치: 만약 VPN 이 INTERNET/VALIDATED 를 잃으면(연속 2회 관찰) 빈 배열로 자동 폴백해
 *    v1.37~v1.39 방식(터널 독립)으로 되돌려 크롬·일반 인터넷을 절대 깨뜨리지 않는다.
 */
class V140PlayStoreUnderlyingNetworkTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    private fun codeLines(name: String): List<String> =
        source(name)!!.readText().lines().filterNot { it.trimStart().startsWith("//") }

    // ── 1. 기반 망 선언 정책 ─────────────────────────────────────────────

    @Test
    fun remoteClientWithHotspotWifiDeclaresWifiUnderlying() {
        assertEquals(
            "udp 원격 클라이언트 + 핫스팟 Wi-Fi → Wi-Fi 기반 망 선언",
            ClientNetworkPolicy.UnderlyingNetworksMode.WIFI,
            ClientNetworkPolicy.underlyingNetworksMode("udp", true)
        )
        assertEquals(
            "tcp 원격 클라이언트 + 핫스팟 Wi-Fi → Wi-Fi 기반 망 선언",
            ClientNetworkPolicy.UnderlyingNetworksMode.WIFI,
            ClientNetworkPolicy.underlyingNetworksMode("tcp", true)
        )
    }

    @Test
    fun remoteClientWithoutWifiFallsBackToEmptyUnderlying() {
        assertEquals(
            ClientNetworkPolicy.UnderlyingNetworksMode.EMPTY,
            ClientNetworkPolicy.underlyingNetworksMode("udp", false)
        )
        assertEquals(
            ClientNetworkPolicy.UnderlyingNetworksMode.EMPTY,
            ClientNetworkPolicy.underlyingNetworksMode("tcp", false)
        )
    }

    @Test
    fun localModeNeverTouchesUnderlyingNetworks() {
        assertEquals(
            "local(이 폰 보호 VPN)은 기본값(null) 유지",
            ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT,
            ClientNetworkPolicy.underlyingNetworksMode("local", true)
        )
        assertEquals(
            ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT,
            ClientNetworkPolicy.underlyingNetworksMode("local", false)
        )
    }

    @Test
    fun unknownOrEmptyModesKeepDefault() {
        for (m in listOf(null, "", "UDP", "TCP", "Local", "wifi", "other")) {
            assertEquals(
                "mode=$m",
                ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT,
                ClientNetworkPolicy.underlyingNetworksMode(m, true)
            )
            assertEquals(
                "mode=$m",
                ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT,
                ClientNetworkPolicy.underlyingNetworksMode(m, false)
            )
        }
    }

    @Test
    fun wifiDecisionMatchesRemoteClientModeForEveryMode() {
        for (m in listOf("udp", "tcp", "local", "", null, "other")) {
            val remote = ClientNetworkPolicy.isRemoteClientMode(m)
            assertEquals("mode=$m", remote, ClientNetworkPolicy.underlyingNetworksMode(m, true) != ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT)
            assertEquals("mode=$m", remote, ClientNetworkPolicy.shouldSetUnmetered(m))
            assertEquals("mode=$m", remote, ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(m))
        }
    }

    // ── 2. capabilities 판정 / 폴백 안전장치 ────────────────────────────────

    private fun caps(
        hasVpn: Boolean = true,
        hasInternet: Boolean = true,
        validated: Boolean = true,
        notMetered: Boolean = true,
        wifiTransport: Boolean = true
    ) = ClientNetworkPolicy.VpnCapabilitySnapshot(hasVpn, hasInternet, validated, notMetered, wifiTransport)

    @Test
    fun healthyVpnInternetRequiresVpnInternetAndValidated() {
        assertTrue(ClientNetworkPolicy.isVpnInternetHealthy(caps()))
        assertFalse(ClientNetworkPolicy.isVpnInternetHealthy(caps(validated = false)))
        assertFalse(ClientNetworkPolicy.isVpnInternetHealthy(caps(hasInternet = false)))
        assertFalse(ClientNetworkPolicy.isVpnInternetHealthy(caps(hasVpn = false)))
        assertFalse(ClientNetworkPolicy.isVpnInternetHealthy(null))
    }

    @Test
    fun playStoreReadyRequiresUnmeteredAsWell() {
        assertTrue(ClientNetworkPolicy.isPlayStoreReady(caps(notMetered = true)))
        assertFalse("NOT_METERED 가 없으면 Play Store 는 Wi-Fi(비과금) 대기로 본다", ClientNetworkPolicy.isPlayStoreReady(caps(notMetered = false)))
        assertFalse(ClientNetworkPolicy.isPlayStoreReady(caps(validated = false)))
        assertFalse(ClientNetworkPolicy.isPlayStoreReady(null))
    }

    @Test
    fun guardWaitsGracePeriodAfterTunnelStart() {
        assertFalse(ClientNetworkPolicy.shouldEvaluateCapabilityGuard(1_000L, 0L))
        assertFalse(ClientNetworkPolicy.shouldEvaluateCapabilityGuard(4_999L, 1_000L))
        assertTrue(ClientNetworkPolicy.shouldEvaluateCapabilityGuard(6_000L, 1_000L))
        assertEquals(5_000L, ClientNetworkPolicy.CAPABILITY_GUARD_GRACE_MS)
    }

    @Test
    fun wifiUnderlyingNeverFallsBackWhileInternetIsHealthy() {
        assertEquals(
            ClientNetworkPolicy.CapabilityFallback.NONE,
            ClientNetworkPolicy.capabilityFallback(ClientNetworkPolicy.UnderlyingNetworksMode.WIFI, caps(), 0)
        )
        // NOT_METERED 가 없어도 인터넷이 멀쩡하면 폴백하지 않는다(과금은 Play Store 문제일 뿐 크롬 차단 아님).
        assertEquals(
            ClientNetworkPolicy.CapabilityFallback.NONE,
            ClientNetworkPolicy.capabilityFallback(
                ClientNetworkPolicy.UnderlyingNetworksMode.WIFI, caps(notMetered = false), 5
            )
        )
    }

    @Test
    fun wifiUnderlyingFallsBackOnlyAfterTwoConsecutiveBadChecks() {
        val bad = caps(validated = false)
        assertEquals(
            "1회 관찰만으로는 폴백하지 않는다(일시적 미보고 오탐 방지)",
            ClientNetworkPolicy.CapabilityFallback.NONE,
            ClientNetworkPolicy.capabilityFallback(ClientNetworkPolicy.UnderlyingNetworksMode.WIFI, bad, 1)
        )
        assertEquals(
            "연속 2회 인터넷 불가 → 빈 배열 폴백",
            ClientNetworkPolicy.CapabilityFallback.EMPTY_UNDERLYING,
            ClientNetworkPolicy.capabilityFallback(ClientNetworkPolicy.UnderlyingNetworksMode.WIFI, bad, 2)
        )
        assertEquals(
            ClientNetworkPolicy.CapabilityFallback.EMPTY_UNDERLYING,
            ClientNetworkPolicy.capabilityFallback(
                ClientNetworkPolicy.UnderlyingNetworksMode.WIFI, caps(hasInternet = false), 2
            )
        )
        assertEquals(2, ClientNetworkPolicy.CAPABILITY_GUARD_BAD_TICKS_TO_FALLBACK)
    }

    @Test
    fun fallbackDoesNothingWithoutVpnObservationOrForOtherModes() {
        assertEquals(
            "VPN 이 아직 안 보이면 판단하지 않는다",
            ClientNetworkPolicy.CapabilityFallback.NONE,
            ClientNetworkPolicy.capabilityFallback(ClientNetworkPolicy.UnderlyingNetworksMode.WIFI, null, 9)
        )
        assertEquals(
            ClientNetworkPolicy.CapabilityFallback.NONE,
            ClientNetworkPolicy.capabilityFallback(
                ClientNetworkPolicy.UnderlyingNetworksMode.WIFI, caps(hasVpn = false), 9
            )
        )
        // EMPTY/DEFAULT 는 이미 폴백 상태이거나 local 이므로 더 할 일이 없다.
        assertEquals(
            ClientNetworkPolicy.CapabilityFallback.NONE,
            ClientNetworkPolicy.capabilityFallback(
                ClientNetworkPolicy.UnderlyingNetworksMode.EMPTY, caps(validated = false), 9
            )
        )
        assertEquals(
            ClientNetworkPolicy.CapabilityFallback.NONE,
            ClientNetworkPolicy.capabilityFallback(
                ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT, caps(validated = false), 9
            )
        )
    }

    @Test
    fun capabilitySummaryIsReadable() {
        assertEquals("vpn=없음", ClientNetworkPolicy.capabilitySummary(null))
        val s = ClientNetworkPolicy.capabilitySummary(caps())
        assertTrue(s.contains("internet=true"))
        assertTrue(s.contains("validated=true"))
        assertTrue(s.contains("notMetered=true"))
        assertTrue(s.contains("wifi=true"))
    }

    // ── 3. BraveVPNService 적용 회귀 검사 ────────────────────────────────

    @Test
    fun vpnServiceDeclaresWifiUnderlyingByPolicy() {
        val lines = codeLines("BraveVPNService.kt")
        assertTrue(
            lines.any { it.contains("ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null)") }
        )
        val policyIdx = lines.indexOfFirst { it.contains("ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null)") }
        val wifiCallIdx = lines.indexOfFirst { it.contains("builder.setUnderlyingNetworks(arrayOf(") }
        val emptyCallIdx = lines.indexOfFirst { it.contains("builder.setUnderlyingNetworks(emptyArray())") }
        assertTrue("policyIdx=$policyIdx wifiCallIdx=$wifiCallIdx", policyIdx >= 0 && wifiCallIdx > policyIdx)
        assertTrue("policyIdx=$policyIdx emptyCallIdx=$emptyCallIdx", policyIdx >= 0 && emptyCallIdx > policyIdx)
        // setMetered(false) 도 함께(둘 다 있어야 NOT_METERED) — 기반 망 선언 뒤에 온다.
        val meteredIdx = lines.indexOfFirst { it.contains("builder.setMetered(false)") }
        assertTrue("meteredIdx=$meteredIdx", meteredIdx > wifiCallIdx && meteredIdx > emptyCallIdx)
    }

    @Test
    fun vpnServiceRunsCapabilityGuardFromStatsLoop() {
        val src = source("BraveVPNService.kt")!!.readText()
        val lines = codeLines("BraveVPNService.kt")
        assertTrue("stats 루프가 checkUnderlyingCapabilityGuard() 를 호출해야 한다", lines.any { it.contains("checkUnderlyingCapabilityGuard()") })
        assertTrue(src.contains("private fun checkUnderlyingCapabilityGuard()"))
        assertTrue(src.contains("private fun observeVpnCapabilities()"))
        assertTrue(lines.any { it.contains("NetworkCapabilities.TRANSPORT_VPN") })
        assertTrue(lines.any { it.contains("NetworkCapabilities.NET_CAPABILITY_VALIDATED") })
        assertTrue(lines.any { it.contains("NetworkCapabilities.NET_CAPABILITY_NOT_METERED") })
        assertTrue(
            "폴백은 VpnService.setUnderlyingNetworks(emptyArray()) 로 되돌린다",
            lines.any { it.contains("setUnderlyingNetworks(emptyArray())") && !it.contains("builder.") }
        )
        assertTrue(src.contains("ClientNetworkPolicy.capabilityFallback("))
    }

    @Test
    fun vpnServiceResetsGuardStateOnStop() {
        val src = source("BraveVPNService.kt")!!.readText()
        val stopBlock = src.substring(src.indexOf("private fun stopTunnelLocked()"))
        assertTrue(stopBlock.contains("underlyingMode = ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT"))
        assertTrue(stopBlock.contains("underlyingFallbackApplied = false"))
        assertTrue(stopBlock.contains("capabilityBadChecks = 0"))
    }

    @Test
    fun vpnServiceLogsPlayStoreDiagnostics() {
        val src = source("BraveVPNService.kt")!!.readText()
        assertTrue(src.contains("기반 망을 핫스팟 Wi-Fi 로 선언(arrayOf(wifiNet))"))
        assertTrue(src.contains("NOT_METERED"))
        assertTrue(src.contains("Play Store 업데이트 가능 상태"))
        assertTrue(src.contains("빈 배열로 폴백"))
    }

    // ── 4. 기존 경로 보존(회귀): DNS-over-TCP · UDP 릴레이 · 바인딩 ──────────

    @Test
    fun dnsOverTcpRelayPathPreserved() {
        val src = source("Socks5Server.kt")!!.readText()
        assertTrue(src.contains("dp == DnsTcpFraming.DNS_PORT && relayUpstreamHost != null"))
        assertTrue(src.contains("dnsQueryViaTcp("))
        assertTrue(DnsTcpFraming.UPSTREAM_DNS_SERVERS == listOf("1.1.1.1" to 53, "8.8.8.8" to 53))
    }

    @Test
    fun quicUdp443IsStillRelayedNotBlocked() {
        val src = source("Socks5Server.kt")!!.readText()
        // DNS(53)만 TCP DNS 로 포워딩하고, 나머지 UDP(예: QUIC UDP 443)는 업스트림 SOCKS5 UDP 릴레이로 그대로 보낸다.
        assertTrue(src.contains("if (dp == DnsTcpFraming.DNS_PORT && relayUpstreamHost != null)"))
        assertFalse("UDP 443 을 차단하면 안 된다(지원되는 망에서는 QUIC, 실패 시 TCP 폴백)", src.contains("dp == 443"))
        assertTrue(src.contains("upUs.send(sp)"))
    }

    @Test
    fun splitTunnelStillExcludesOnlyOwnAppByDefault() {
        val src = source("SplitTunnelPolicy.kt")!!.readText()
        assertTrue(src.contains("disallowed += own"))
        // vending/gms/downloads 를 무조건 제외하는 코드가 없어야 한다(Play Store 가 VPN 을 타야 함).
        assertFalse(src.contains("com.android.vending\""))
        assertFalse(src.contains("com.android.providers.downloads\""))
    }

    @Test
    fun localModeBuilderPathUnchanged() {
        val src = source("BraveVPNService.kt")!!.readText()
        assertTrue(src.contains("ClientNetworkPolicy.dnsServersForMode(mode)"))
        assertTrue(src.contains("ClientNetworkPolicy.useMapDns(mode)"))
        assertTrue(src.contains("ClientNetworkPolicy.hevUdpMode(mode)"))
    }

    // ── 5. 버전 단언 ─────────────────────────────────────────────────────

    @Test
    fun versionIs142AndCode25() {
        val g = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).firstOrNull { it.isFile }
        assertNotNull(g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 25"))
        assertTrue(src.contains("versionName = \"1.42\""))
        val main = source("MainActivity.kt")!!.readText()
        assertFalse("옛 1.39 fallback 이 남아 있으면 안 된다", main.contains("?: \"1.39\""))
        assertTrue(main.contains("?: \"1.42\""))
        assertTrue(main.contains("\"1.42\""))
    }
}
