package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/**
 * v1.34 단위 테스트 (안드로이드 의존 없는 순수 로직).
 *  1) 서버 IP 후보 우선순위 [ServerHostPolicy] — dhcpServerAddress → 기본 게이트웨이 →
 *     비-기본 라우트 게이트웨이 → linkAddress .1 추측
 *  2) 핫스팟 서버 인터페이스 IP 정렬 [HotspotInterfacePolicy]
 *  3) TCP 프로브 [ServerHostPolicy.probeHosts]/[ServerHostPolicy.tcpProbe]
 *  4) 사설 IP 서브넷 불일치 교정 [ServerHostPolicy.correction]
 *  5) 소스 회귀 검사(버전·버튼·상태 문구·dhcpServerAddress 사용)
 */
class V134ServerIpAndAutoFindTest {

    private fun addr(ip: String, prefix: Int = 24) =
        WifiIpv4Address(ClientNetworkPolicy.parseIpv4(ip)!!, prefix)

    // ── 1. 서버 IP 후보 우선순위 ────────────────────────────────────────────

    @Test
    fun dhcpServerAddressBeatsGatewaysAndLinkGuess() {
        val facts = WifiLinkFacts(
            dhcpServer = "10.211.49.6",
            routes = listOf(RouteGateway("192.168.43.1", true), RouteGateway("10.211.49.220", false)),
            linkAddresses = listOf(addr("10.211.49.5"))
        )
        assertEquals("10.211.49.6", ServerHostPolicy.resolve(facts))
        assertEquals(
            listOf("10.211.49.6", "192.168.43.1", "10.211.49.220", "10.211.49.1"),
            ServerHostPolicy.candidates(facts)
        )
    }

    @Test
    fun nonDefaultGatewayIsUsedWhenLocalOnlyHotspotHasNoDefaultRoute() {
        // LocalOnlyHotspot: 인터넷이 없어 isDefaultRoute=false 뿐인 경우
        val facts = WifiLinkFacts(
            dhcpServer = null,
            routes = listOf(RouteGateway("10.226.165.220", false), RouteGateway(null, false)),
            linkAddresses = listOf(addr("10.226.165.5"))
        )
        assertEquals("10.226.165.220", ServerHostPolicy.resolve(facts))
        assertTrue(ServerHostPolicy.candidates(facts).indexOf("10.226.165.220") <
            ServerHostPolicy.candidates(facts).indexOf("10.226.165.1"))
    }

    @Test
    fun defaultRouteGatewayBeatsNonDefaultGateway() {
        val facts = WifiLinkFacts(
            routes = listOf(
                RouteGateway("10.0.0.9", false),
                RouteGateway("10.0.0.1", true)
            ),
            linkAddresses = listOf(addr("10.0.0.5"))
        )
        assertEquals("10.0.0.1", ServerHostPolicy.resolve(facts))
    }

    @Test
    fun loopbackOrAnyHintIsSkipped() {
        val facts = WifiLinkFacts(
            dhcpServer = "127.0.0.1",
            routes = listOf(RouteGateway("0.0.0.0", true), RouteGateway("192.168.1.220", false)),
            linkAddresses = emptyList()
        )
        assertEquals("192.168.1.220", ServerHostPolicy.resolve(facts))
        assertEquals("192.168.1.220", ServerHostPolicy.resolve(
            WifiLinkFacts(dhcpServer = "0.0.0.0", routes = emptyList(), linkAddresses = emptyList())
                .copy(routes = listOf(RouteGateway("192.168.1.220", false)))
        ))
    }

    @Test
    fun fallsBackToLinkAddressDotOneGuessAndDedupes() {
        val facts = WifiLinkFacts(
            routes = listOf(RouteGateway("10.211.49.1", false)),
            linkAddresses = listOf(addr("10.211.49.5"), addr("10.211.49.9"))
        )
        assertEquals("10.211.49.1", ServerHostPolicy.resolve(facts))
        assertEquals(listOf("10.211.49.1"), ServerHostPolicy.candidates(facts))

        val guessOnly = WifiLinkFacts(linkAddresses = listOf(addr("10.211.49.5", 24)))
        assertEquals("10.211.49.1", ServerHostPolicy.resolve(guessOnly))

        // 아무 힌트도 없으면 null → NetUtil 이 FALLBACK 을 쓴다
        assertNull(ServerHostPolicy.resolve(WifiLinkFacts()))
    }

    @Test
    fun privateIpv4Ranges() {
        assertTrue(ServerHostPolicy.isPrivateIpv4("10.211.49.6"))
        assertTrue(ServerHostPolicy.isPrivateIpv4("172.16.0.1"))
        assertTrue(ServerHostPolicy.isPrivateIpv4("172.31.255.1"))
        assertTrue(ServerHostPolicy.isPrivateIpv4("192.168.43.1"))
        assertFalse(ServerHostPolicy.isPrivateIpv4("172.15.0.1"))
        assertFalse(ServerHostPolicy.isPrivateIpv4("172.32.0.1"))
        assertFalse(ServerHostPolicy.isPrivateIpv4("8.8.8.8"))
        assertFalse(ServerHostPolicy.isPrivateIpv4("example.com"))
        assertFalse(ServerHostPolicy.isPrivateIpv4(null))
    }

    // ── 2. 핫스팟 인터페이스 IP 정렬 ────────────────────────────────────────

    @Test
    fun hotspotInterfacesComeFirstAndExcludedOnesAreDropped() {
        val ifaces = listOf(
            NetIfaceAddrs("rmnet_data0", true, false, listOf("10.10.10.10")),
            NetIfaceAddrs("tun0", true, false, listOf("198.18.0.1")),
            NetIfaceAddrs("ccmni0", true, false, listOf("10.20.20.20")),
            NetIfaceAddrs("lo", true, true, listOf("127.0.0.1")),
            NetIfaceAddrs("wlan0", true, false, listOf("192.168.0.15")),
            NetIfaceAddrs("swlan0", true, false, listOf("10.211.49.6")),
            NetIfaceAddrs("ap0", false, false, listOf("10.226.165.220")),
            NetIfaceAddrs("dummy0", true, false, listOf("10.30.30.30")),
            NetIfaceAddrs("softap1", true, false, listOf("10.211.49.6", "8.8.8.8", "fe80::1"))
        )
        val ips = HotspotInterfacePolicy.pickHotspotIps(ifaces)
        // ap0 은 down, rmnet/tun/ccmni/lo/dummy 제외, 공인·링크로컬 제외, 중복 제거
        assertEquals(listOf("10.211.49.6", "192.168.0.15"), ips)
        assertTrue(HotspotInterfacePolicy.isExcluded("rmnet_data0"))
        assertTrue(HotspotInterfacePolicy.isExcluded("tun0"))
        assertTrue(HotspotInterfacePolicy.isExcluded("ccmni0"))
        assertTrue(HotspotInterfacePolicy.isExcluded("lo"))
        assertFalse(HotspotInterfacePolicy.isExcluded("wlan0"))
        assertFalse(HotspotInterfacePolicy.isExcluded("swlan0"))
        assertEquals(0, HotspotInterfacePolicy.priority("ap0"))
        assertEquals(0, HotspotInterfacePolicy.priority("swlan0"))
        assertEquals(1, HotspotInterfacePolicy.priority("wlan0"))
    }

    // ── 3. TCP 프로브 ──────────────────────────────────────────────────────

    @Test
    fun probeHostsReturnsFirstReachableInOrder() {
        val calls = ArrayList<String>()
        val found = ServerHostPolicy.probeHosts(
            listOf("10.0.0.6", "10.0.0.1", "10.0.0.220"), 1080, 400
        ) { host, port, timeout ->
            calls.add("$host:$port:$timeout")
            host == "10.0.0.1" || host == "10.0.0.220"
        }
        assertEquals("10.0.0.1", found)
        assertEquals(listOf("10.0.0.6:1080:400", "10.0.0.1:1080:400"), calls)
        assertNull(ServerHostPolicy.probeHosts(listOf("10.0.0.6"), 1080, 400) { _, _, _ -> false })
        assertNull(ServerHostPolicy.probeHosts(emptyList(), 1080, 400) { _, _, _ -> true })
    }

    @Test
    fun tcpProbeDetectsOpenAndClosedPorts() {
        val ss = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val openPort = ss.localPort
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val closedPort = closed.localPort
        closed.close()
        try {
            assertTrue(ServerHostPolicy.tcpProbe(null, "127.0.0.1", openPort, 400))
            assertFalse(ServerHostPolicy.tcpProbe(null, "127.0.0.1", closedPort, 400))
        } finally {
            try { ss.close() } catch (_: Throwable) {}
        }
    }

    // ── 4. 사설 IP 서브넷 불일치 교정 ────────────────────────────────────────

    private val hotspotFacts = WifiLinkFacts(
        dhcpServer = "10.211.49.6",
        routes = listOf(RouteGateway("10.211.49.6", false)),
        linkAddresses = listOf(addr("10.211.49.5", 24))
    )

    @Test
    fun emptyOrFallbackIsFilledWithDetectedHost() {
        val empty = ServerHostPolicy.correction("", hotspotFacts, "10.211.49.6")
        assertTrue(empty.changed)
        assertEquals("10.211.49.6", empty.host)
        assertEquals("empty", empty.reason)

        val fb = ServerHostPolicy.correction("192.168.43.1", hotspotFacts, "10.211.49.6")
        assertTrue(fb.changed)
        assertEquals("10.211.49.6", fb.host)
        assertEquals("fallback", fb.reason)

        // 감지된 값이 없으면 FALLBACK 유지
        val noDetect = ServerHostPolicy.correction("192.168.43.1", null, "192.168.43.1")
        assertFalse(noDetect.changed)
        assertEquals("192.168.43.1", noDetect.host)
        assertEquals("192.168.43.1", ServerHostPolicy.correction("", null, null).host)
    }

    @Test
    fun privateIpFromOldHotspotSubnetIsCorrectedToCurrentWifiServer() {
        // 예전 핫스팟 192.168.43.1 이 아닌 다른 오래된 사설 대역이 남아 있는 경우
        val stale = ServerHostPolicy.correction("192.168.12.7", hotspotFacts, "10.211.49.6")
        assertTrue(stale.changed)
        assertEquals("10.211.49.6", stale.host)
        assertEquals("subnet-mismatch", stale.reason)

        val stale2 = ServerHostPolicy.correction("192.168.49.220", hotspotFacts, "10.211.49.6")
        assertTrue(stale2.changed)
        assertEquals("10.211.49.6", stale2.host)

        // 감지된 값이 FALLBACK 뿐이면 교정하지 않는다
        val noWifi = ServerHostPolicy.correction("192.168.12.7", hotspotFacts, "192.168.43.1")
        assertFalse(noWifi.changed)
        assertEquals("192.168.12.7", noWifi.host)
    }

    @Test
    fun sameSubnetGatewayOrPublicHostIsKept() {
        assertFalse(ServerHostPolicy.correction("10.211.49.6", hotspotFacts, "10.211.49.6").changed)
        assertFalse(ServerHostPolicy.correction("10.211.49.9", hotspotFacts, "10.211.49.6").changed)
        // 게이트웨이/서브넷 밖이라도 공인 IP·도메인은 사용자가 의도한 값으로 보고 유지
        assertFalse(ServerHostPolicy.correction("203.0.113.5", hotspotFacts, "10.211.49.6").changed)
        assertEquals("my.server.example", ServerHostPolicy.correction("my.server.example", hotspotFacts, "10.211.49.6").host)
        // Wi-Fi 정보가 없으면 판단하지 않는다
        val noFacts = ServerHostPolicy.correction("192.168.12.7", null, "10.211.49.6")
        assertFalse(noFacts.changed)
        assertEquals("192.168.12.7", noFacts.host)
    }

    // ── 5. 소스 회귀 검사 ──────────────────────────────────────────────────

    private fun source(rel: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$rel"),
        File("app/src/main/java/com/myinternet/share/$rel")
    ).firstOrNull { it.isFile }

    private fun buildGradle(): File? = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
        .firstOrNull { it.isFile }

    @Test
    fun versionIsBumpedTo137AndCode20() {
        val g = buildGradle()
        assertNotNull("build.gradle.kts 를 찾을 수 없습니다", g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 20"))
        assertTrue(src.contains("versionName = \"1.37\""))
        val main = source("MainActivity.kt")!!.readText()
        assertFalse(main.contains("?: \"1.33\""))
        assertFalse(main.contains("?: \"1.34\""))
        assertFalse(main.contains("?: \"1.36\""))
        assertTrue(main.contains("?: \"1.37\""))
        assertTrue(main.contains("\"1.37\""))
    }

    @Test
    fun mainActivityShowsServerIpAndHasAutoFindButton() {
        val main = source("MainActivity.kt")!!.readText()
        assertTrue("자동 찾기 버튼이 있어야 한다", main.contains("\"자동 찾기\""))
        assertTrue("서버 IP 표시 문구가 있어야 한다", main.contains("서버 IP: "))
        assertTrue("1080 포트 안내", main.contains("ServerService.PORT"))
        assertTrue("discoverServerHostDetailed 호출", main.contains("discoverServerHostDetailed("))
        assertTrue("교정 정책 호출", main.contains("ServerHostPolicy.correction("))
        assertTrue("localHotspotIps 호출", main.contains("localHotspotIps("))
    }

    @Test
    fun netUtilUsesDhcpServerAddressAndProbesCandidates() {
        val net = source("NetUtil.kt")!!.readText()
        assertTrue(net.contains("lp.dhcpServerAddress"))
        assertTrue(net.contains("Build.VERSION.SDK_INT >= 30"))
        assertTrue(net.contains("discoverServerHostDetailed("))
        assertTrue(net.contains("probeHosts("))
        assertTrue(net.contains("localHotspotIps("))
    }
}
