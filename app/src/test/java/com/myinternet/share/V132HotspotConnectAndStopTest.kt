package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.SocketFactory
import kotlin.concurrent.thread

/**
 * v1.32 단위 테스트 (안드로이드 의존 없는 순수 로직).
 *  1) 핫스팟 클라이언트가 서버(10.x/192.168.x)로 가는 Wi-Fi 를 고르는 정책 [ClientNetworkPolicy]
 *  2) 상단 [연결 끊기] → 앱 완전 종료 정책 [ConnectionStopPolicy]/[AppExitPolicy]
 *  3) LatencyProbe.viaSocks 의 Network.socketFactory 주입 경로
 */
class V132HotspotConnectAndStopTest {

    // ── 1. Wi-Fi 네트워크 선택 정책 ────────────────────────────────────────

    @Test
    fun parseIpv4AcceptsOnlyValidDottedQuad() {
        assertEquals(0x0AD33106, ClientNetworkPolicy.parseIpv4("10.211.49.6")!!)
        assertEquals(0x7F000001, ClientNetworkPolicy.parseIpv4(" 127.0.0.1 ")!!)
        assertEquals(0, ClientNetworkPolicy.parseIpv4("0.0.0.0")!!)
        assertEquals(-1, ClientNetworkPolicy.parseIpv4("255.255.255.255")!!)
        assertNull(ClientNetworkPolicy.parseIpv4("256.1.1.1"))
        assertNull(ClientNetworkPolicy.parseIpv4("1.2.3"))
        assertNull(ClientNetworkPolicy.parseIpv4("1.2.3.4.5"))
        assertNull(ClientNetworkPolicy.parseIpv4("a.b.c.d"))
        assertNull(ClientNetworkPolicy.parseIpv4(""))
        assertNull(ClientNetworkPolicy.parseIpv4(null))
    }

    @Test
    fun inSubnetMatchesPrefixBoundaries() {
        val target = ClientNetworkPolicy.parseIpv4("10.211.49.6")!!
        assertTrue(ClientNetworkPolicy.inSubnet(target, ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24))
        assertFalse(ClientNetworkPolicy.inSubnet(target, ClientNetworkPolicy.parseIpv4("10.211.50.5")!!, 24))
        assertTrue(ClientNetworkPolicy.inSubnet(target, ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 16))
        assertTrue(ClientNetworkPolicy.inSubnet(target, ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 0))
        assertTrue(ClientNetworkPolicy.inSubnet(target, target, 32))
        assertFalse(ClientNetworkPolicy.inSubnet(target, ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 32))
        // /25: 10.211.49.0~127 vs 10.211.49.128~255
        assertTrue(ClientNetworkPolicy.inSubnet(target, ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 25))
        assertFalse(ClientNetworkPolicy.inSubnet(target, ClientNetworkPolicy.parseIpv4("10.211.49.130")!!, 25))
    }

    @Test
    fun hotspotWifiWithoutInternetIsChosenOverCellularAndOtherWifi() {
        // 셀룰러(기본 망) + 인터넷 있는 다른 Wi-Fi + 핫스팟 Wi-Fi(인터넷 capability 없음)
        val candidates = listOf(
            // [0] VPN 자신(부적격)
            WifiNetCandidate(
                wifi = true, vpn = true, hasInternet = true, hasDefaultRoute = true,
                addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24)),
                gateways = listOf(ClientNetworkPolicy.parseIpv4("10.211.49.6")!!)
            ),
            // [1] 일반 인터넷 Wi-Fi (다른 서브넷)
            WifiNetCandidate(
                wifi = true, vpn = false, hasInternet = true, hasDefaultRoute = true,
                addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("192.168.0.10")!!, 24)),
                gateways = listOf(ClientNetworkPolicy.parseIpv4("192.168.0.1")!!)
            ),
            // [2] 핫스팟 Wi-Fi — INTERNET capability 없음, 서버(10.211.49.6)와 같은 /24
            WifiNetCandidate(
                wifi = true, vpn = false, hasInternet = false, hasDefaultRoute = true,
                addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24)),
                gateways = listOf(ClientNetworkPolicy.parseIpv4("10.211.49.6")!!)
            ),
            // [3] 이더넷 등 Wi-Fi 아님(부적격)
            WifiNetCandidate(
                wifi = false, vpn = false, hasInternet = true, hasDefaultRoute = true,
                addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24))
            )
        )
        assertEquals(2, ClientNetworkPolicy.pickWifiIndex("10.211.49.6", candidates))
        // 같은 서브넷이면 게이트웨이 목록이 비어도 서브넷 매칭으로 뽑힌다
        val subnetOnly = listOf(
            WifiNetCandidate(wifi = true, hasInternet = true, hasDefaultRoute = true, addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24))),
            WifiNetCandidate(wifi = true, hasInternet = false, hasDefaultRoute = true, addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24)))
        )
        // 점수가 같으면 첫 후보
        assertEquals(0, ClientNetworkPolicy.pickWifiIndex("10.211.49.6", subnetOnly))
    }

    @Test
    fun gatewayMatchWorksEvenWithoutLinkAddresses() {
        val hotspot = WifiNetCandidate(
            wifi = true, vpn = false, hasInternet = false, hasDefaultRoute = true,
            addresses = emptyList(),
            gateways = listOf(ClientNetworkPolicy.parseIpv4("192.168.43.1")!!)
        )
        val other = WifiNetCandidate(
            wifi = true, vpn = false, hasInternet = true, hasDefaultRoute = true,
            addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("192.168.0.10")!!, 24)),
            gateways = listOf(ClientNetworkPolicy.parseIpv4("192.168.0.1")!!)
        )
        assertEquals(1, ClientNetworkPolicy.pickWifiIndex("192.168.43.1", listOf(other, hotspot)))
    }

    @Test
    fun domainOrUnknownTargetFallsBackToInternetOrActiveWifi() {
        val hotspotOnly = WifiNetCandidate(
            wifi = true, hasInternet = false, hasDefaultRoute = true,
            addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24))
        )
        val normal = WifiNetCandidate(
            wifi = true, hasInternet = true, hasDefaultRoute = true,
            addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("192.168.0.10")!!, 24))
        )
        // 도메인/빈 값은 서브넷 매칭이 없으므로 인터넷+기본라우트 Wi-Fi 우선
        assertEquals(1, ClientNetworkPolicy.pickWifiIndex("www.gstatic.com", listOf(hotspotOnly, normal)))
        assertEquals(1, ClientNetworkPolicy.pickWifiIndex(null, listOf(hotspotOnly, normal)))
        assertEquals(1, ClientNetworkPolicy.pickWifiIndex("", listOf(hotspotOnly, normal)))
        // 인터넷 없는 핫스팟 Wi-Fi 라도 활성 Wi-Fi 뿐이면 그걸 고른다
        assertEquals(0, ClientNetworkPolicy.pickWifiIndex("www.gstatic.com", listOf(hotspotOnly)))
    }

    @Test
    fun vpnAndNonWifiCandidatesAreNeverSelected() {
        val vpn = WifiNetCandidate(
            wifi = true, vpn = true, hasInternet = true, hasDefaultRoute = true,
            addresses = listOf(WifiIpv4Address(ClientNetworkPolicy.parseIpv4("10.211.49.5")!!, 24))
        )
        assertNull(ClientNetworkPolicy.score(vpn, "10.211.49.6"))
        assertNull(ClientNetworkPolicy.score(WifiNetCandidate(wifi = false, hasInternet = true), "10.211.49.6"))
        assertEquals(-1, ClientNetworkPolicy.pickWifiIndex("10.211.49.6", listOf(vpn)))
        assertEquals(-1, ClientNetworkPolicy.pickWifiIndex("10.211.49.6", emptyList()))
    }

    @Test
    fun shouldBindWifiOnlyForRemoteClientModeAndNonLoopbackHost() {
        assertTrue(ClientNetworkPolicy.shouldBindWifi("udp", "10.211.49.6"))
        assertTrue(ClientNetworkPolicy.shouldBindWifi("tcp", "192.168.43.1"))
        assertFalse(ClientNetworkPolicy.shouldBindWifi("local", "127.0.0.1"))
        assertFalse(ClientNetworkPolicy.shouldBindWifi("local", "10.211.49.6"))
        assertFalse(ClientNetworkPolicy.shouldBindWifi("udp", "127.0.0.1"))
        assertFalse(ClientNetworkPolicy.shouldBindWifi("udp", "localhost"))
        assertFalse(ClientNetworkPolicy.shouldBindWifi("tcp", "[::1]"))
        assertFalse(ClientNetworkPolicy.shouldBindWifi("udp", ""))
        assertFalse(ClientNetworkPolicy.shouldBindWifi("", "10.211.49.6"))
        assertFalse(ClientNetworkPolicy.shouldBindWifi(null, "10.211.49.6"))
        assertTrue(ClientNetworkPolicy.isLoopbackHost("127.0.0.1"))
        assertTrue(ClientNetworkPolicy.isLoopbackHost("127.8.9.1"))
        assertFalse(ClientNetworkPolicy.isLoopbackHost("10.211.49.6"))
        assertFalse(ClientNetworkPolicy.isLoopbackHost(null))
    }

    // ── 2. 상단 [연결 끊기] → 앱 완전 종료 정책 ─────────────────────────────

    @Test
    fun headerStopPlanExitsAppWheneverThereIsAnythingToStop() {
        val empty = ConnectionStopPolicy.plan(ConnectionFlags())
        assertFalse(empty.needed)
        assertFalse(empty.exitApp)
        assertTrue(empty.targets.isEmpty())

        val vpn = ConnectionStopPolicy.plan(ConnectionFlags(braveVpn = true))
        assertTrue(vpn.needed)
        assertTrue(vpn.exitApp)
        assertEquals(listOf(StopTarget.BRAVE_VPN), vpn.targets)

        // 시작 대기 중(connecting)만 있어도 취소 후 앱을 종료한다
        val pending = ConnectionStopPolicy.plan(ConnectionFlags(connecting = true))
        assertTrue(pending.needed)
        assertTrue(pending.exitApp)
        assertTrue(pending.cancelPendingConnect)
        assertTrue(pending.targets.isEmpty())
    }

    @Test
    fun localHotspotAloneIsStoppedAsHotspotServerTarget() {
        val flags = ConnectionFlags(localHotspot = true)
        assertTrue(flags.anyActive)
        val plan = ConnectionStopPolicy.plan(flags)
        assertEquals(listOf(StopTarget.HOTSPOT_SERVER), plan.targets)
        assertTrue(plan.exitApp)
        val header = ConnectionStopPolicy.headerState(flags)
        assertTrue(header.enabled)
        assertTrue(header.highlighted)

        // ServerService 와 LocalHotspot 이 둘 다 켜져 있어도 대상은 하나
        val both = ConnectionStopPolicy.plan(ConnectionFlags(hotspotServer = true, localHotspot = true))
        assertEquals(listOf(StopTarget.HOTSPOT_SERVER), both.targets)
    }

    @Test
    fun allConnectionsStillStopInSafeOrderAndExitApp() {
        val flags = ConnectionFlags(
            braveVpn = true, wireGuard = true, hotspotServer = true,
            localHotspot = true, embeddedXray = true, tempOpenVpn = true, connecting = true
        )
        val plan = ConnectionStopPolicy.plan(flags)
        assertTrue(plan.exitApp)
        assertTrue(plan.cancelPendingConnect)
        assertEquals(
            listOf(
                StopTarget.TEMP_OPENVPN,
                StopTarget.BRAVE_VPN,
                StopTarget.WIREGUARD,
                StopTarget.EMBEDDED_XRAY,
                StopTarget.HOTSPOT_SERVER
            ),
            plan.targets
        )
    }

    @Test
    fun appExitPolicyFollowsCheckAndKillTiming() {
        assertEquals(300L, AppExitPolicy.FIRST_CHECK_DELAY_MS)
        assertEquals(250L, AppExitPolicy.POLL_INTERVAL_MS)
        assertEquals(6, AppExitPolicy.MAX_POLL_TRIES)
        // 아무 것도 안 바쁘면 즉시 EXIT
        assertEquals(ExitAction.EXIT, AppExitPolicy.nextAction(busy = false, tries = 0))
        // 바쁘고 재시도 횟수가 남았으면 WAIT
        assertEquals(ExitAction.WAIT, AppExitPolicy.nextAction(busy = true, tries = 0))
        assertEquals(ExitAction.WAIT, AppExitPolicy.nextAction(busy = true, tries = 5))
        // 6회 확인까지 바쁘면 그대로 EXIT
        assertEquals(ExitAction.EXIT, AppExitPolicy.nextAction(busy = true, tries = 6))
        assertEquals(ExitAction.EXIT, AppExitPolicy.nextAction(busy = true, tries = 3, maxTries = 3))
        assertEquals(ExitAction.WAIT, AppExitPolicy.nextAction(busy = true, tries = 2, maxTries = 3))
    }

    @Test
    fun appExitBusyReflectsAnyLiveService() {
        assertFalse(AppExitPolicy.isBusy(false, false, false, false, false))
        assertTrue(AppExitPolicy.isBusy(true, false, false, false, false))
        assertTrue(AppExitPolicy.isBusy(false, true, false, false, false))
        assertTrue(AppExitPolicy.isBusy(false, false, true, false, false))
        assertTrue(AppExitPolicy.isBusy(false, false, false, true, false))
        assertTrue(AppExitPolicy.isBusy(false, false, false, false, true))
    }

    // ── 3. LatencyProbe.viaSocks socketFactory 주입 ────────────────────────

    private fun startFakeSocks5(): ServerSocket {
        val ss = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            try {
                ss.accept().use { s ->
                    s.soTimeout = 3000
                    val i = DataInputStream(s.getInputStream())
                    val o = s.getOutputStream()
                    // 인사말: VER, NMETHODS, METHODS
                    i.readUnsignedByte()
                    val n = i.readUnsignedByte()
                    i.readFully(ByteArray(n))
                    o.write(byteArrayOf(5, 0))
                    o.flush()
                    // CONNECT 요청: VER CMD RSV ATYP ADDR PORT
                    i.readUnsignedByte(); i.readUnsignedByte(); i.readUnsignedByte()
                    when (i.readUnsignedByte()) {
                        1 -> i.readFully(ByteArray(4))
                        4 -> i.readFully(ByteArray(16))
                        3 -> i.readFully(ByteArray(i.readUnsignedByte()))
                    }
                    i.readUnsignedShort()
                    o.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                    o.flush()
                    try { Thread.sleep(150) } catch (_: InterruptedException) {}
                }
            } catch (_: Throwable) {}
        }
        return ss
    }

    private class CountingSocketFactory(private val fail: Boolean = false) : SocketFactory() {
        @Volatile var created = 0
        override fun createSocket(): Socket {
            created++
            if (fail) throw IOException("no route to host")
            return Socket()
        }
        override fun createSocket(host: String?, port: Int): Socket = Socket(host, port)
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            Socket(host, port, localHost, localPort)
        override fun createSocket(host: InetAddress?, port: Int): Socket = Socket(host, port)
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            Socket(address, port, localAddress, localPort)
    }

    @Test
    fun viaSocksUsesInjectedSocketFactoryForProxyConnection() {
        val ss = startFakeSocks5()
        try {
            val factory = CountingSocketFactory()
            val sample = LatencyProbe.viaSocks(
                proxyHost = "127.0.0.1",
                proxyPort = ss.localPort,
                targetHost = "www.gstatic.com",
                targetPort = 80,
                timeoutMs = 2000,
                socketFactory = factory
            )
            assertTrue("factory 가 쓰여야 한다", factory.created >= 1)
            assertTrue("측정 성공이어야 한다: ${sample.detail}", sample.ok)
        } finally {
            try { ss.close() } catch (_: Throwable) {}
        }
    }

    @Test
    fun viaSocksWithNullFactoryKeepsDefaultSocketBehavior() {
        val ss = startFakeSocks5()
        try {
            val sample = LatencyProbe.viaSocks(
                proxyHost = "127.0.0.1",
                proxyPort = ss.localPort,
                targetHost = "www.gstatic.com",
                targetPort = 80,
                timeoutMs = 2000,
                socketFactory = null
            )
            assertTrue("기본 소켓으로 성공해야 한다: ${sample.detail}", sample.ok)
        } finally {
            try { ss.close() } catch (_: Throwable) {}
        }
    }

    @Test
    fun viaSocksReportsFactoryFailureWithoutThrowing() {
        val sample = LatencyProbe.viaSocks(
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            timeoutMs = 500,
            socketFactory = CountingSocketFactory(fail = true)
        )
        assertFalse(sample.ok)
        assertEquals(-1, sample.ms)
        assertNotNull(sample.detail)
        assertTrue(sample.detail.contains("IOException"))
    }
}
