package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.35 단위 테스트 (안드로이드 의존 없는 순수 로직).
 *  1) 서버-클라이언트 동시 실행 차단 정책 [ServerClientGuardPolicy]
 *  2) 진단 로그 스로틀 [DiagLogThrottle]
 *  3) 소스 회귀 검사 — 서비스 가드·bindProcessToNetwork(null)·UDP 전송 실패 로그·버전
 */
class V135ServerClientGuardTest {

    private val blockMsg =
        "핫스팟 서버가 켜져 있어 클라이언트 연결을 켤 수 없습니다. 서버 폰에서는 서버만 켜 두세요."

    // ── 1. 서버-클라이언트 동시 실행 차단 정책 ──────────────────────────────

    @Test
    fun blockMessageIsExact() {
        assertEquals(blockMsg, ServerClientGuardPolicy.BLOCK_MESSAGE)
    }

    @Test
    fun remoteClientModesAreUdpAndTcpOnly() {
        assertTrue(ServerClientGuardPolicy.isRemoteClientMode("udp"))
        assertTrue(ServerClientGuardPolicy.isRemoteClientMode("tcp"))
        assertFalse(ServerClientGuardPolicy.isRemoteClientMode("local"))
        assertFalse(ServerClientGuardPolicy.isRemoteClientMode(""))
        assertFalse(ServerClientGuardPolicy.isRemoteClientMode(null))
        assertTrue(ServerClientGuardPolicy.isLocalGuardMode("local"))
        assertFalse(ServerClientGuardPolicy.isLocalGuardMode("udp"))
    }

    @Test
    fun udpAndTcpBlockedWhileServerServiceRuns() {
        for (mode in listOf("udp", "tcp")) {
            val d = ServerClientGuardPolicy.evaluateClientStart(mode, serverServiceRunning = true, localHotspotActive = false)
            assertFalse("ServerService 실행 중 $mode 는 차단", d.allowed)
            assertEquals(ServerClientGuardPolicy.BLOCKED_BY_SERVER_SERVICE, d.blockedBy)
            assertEquals(blockMsg, d.message)
        }
    }

    @Test
    fun udpAndTcpBlockedWhileLocalHotspotActive() {
        for (mode in listOf("udp", "tcp")) {
            val d = ServerClientGuardPolicy.evaluateClientStart(mode, serverServiceRunning = false, localHotspotActive = true)
            assertFalse("LocalHotspot 실행 중 $mode 는 차단", d.allowed)
            assertEquals(ServerClientGuardPolicy.BLOCKED_BY_LOCAL_HOTSPOT, d.blockedBy)
            assertEquals(blockMsg, d.message)
        }
    }

    @Test
    fun serverServiceTakesPriorityWhenBothActive() {
        val d = ServerClientGuardPolicy.evaluateClientStart("tcp", serverServiceRunning = true, localHotspotActive = true)
        assertFalse(d.allowed)
        assertEquals(ServerClientGuardPolicy.BLOCKED_BY_SERVER_SERVICE, d.blockedBy)
    }

    @Test
    fun localGuardVpnIsAllowedEvenWhileServerActive() {
        val d1 = ServerClientGuardPolicy.evaluateClientStart("local", serverServiceRunning = true, localHotspotActive = false)
        assertTrue("로컬 보호 VPN 은 핫스팟 서버와 별개이므로 허용", d1.allowed)
        assertNull(d1.blockedBy)
        assertNull(d1.message)

        val d2 = ServerClientGuardPolicy.evaluateClientStart("local", serverServiceRunning = true, localHotspotActive = true)
        assertTrue(d2.allowed)
    }

    @Test
    fun remoteClientAllowedWhenNoServerActive() {
        for (mode in listOf("udp", "tcp")) {
            val d = ServerClientGuardPolicy.evaluateClientStart(mode, serverServiceRunning = false, localHotspotActive = false)
            assertTrue(d.allowed)
            assertNull(d.blockedBy)
            assertNull(d.message)
        }
    }

    @Test
    fun shouldBlockMatchesEvaluateClientStart() {
        assertTrue(ServerClientGuardPolicy.shouldBlockRemoteClient("udp", true, false))
        assertTrue(ServerClientGuardPolicy.shouldBlockRemoteClient("tcp", false, true))
        assertFalse(ServerClientGuardPolicy.shouldBlockRemoteClient("udp", false, false))
        assertFalse(ServerClientGuardPolicy.shouldBlockRemoteClient("local", true, true))
        assertTrue(ServerClientGuardPolicy.isServerActive(true, false))
        assertTrue(ServerClientGuardPolicy.isServerActive(false, true))
        assertFalse(ServerClientGuardPolicy.isServerActive(false, false))
    }

    @Test
    fun serverStartStopsRemoteClientAndAlwaysUnbinds() {
        val udp = ServerClientGuardPolicy.evaluateServerStart(vpnRunning = true, activeClientMode = "udp")
        assertTrue(udp.stopRemoteClient)
        assertTrue(udp.unbindProcessNetwork)
        assertEquals("remote-client-running(udp)", udp.reason)

        val tcp = ServerClientGuardPolicy.evaluateServerStart(vpnRunning = true, activeClientMode = "tcp")
        assertTrue(tcp.stopRemoteClient)
        assertEquals("remote-client-running(tcp)", tcp.reason)

        val none = ServerClientGuardPolicy.evaluateServerStart(vpnRunning = false, activeClientMode = "")
        assertFalse(none.stopRemoteClient)
        assertTrue(none.unbindProcessNetwork)
        assertEquals("none", none.reason)

        // VPN 이 꺼져 있으면 모드가 udp 여도 멈출 대상은 없다
        val off = ServerClientGuardPolicy.evaluateServerStart(vpnRunning = false, activeClientMode = "udp")
        assertFalse(off.stopRemoteClient)
    }

    @Test
    fun serverStartKeepsLocalGuardVpnButStillUnbinds() {
        val d = ServerClientGuardPolicy.evaluateServerStart(vpnRunning = true, activeClientMode = "local")
        assertFalse("로컬 보호 VPN 은 핫스팟 서버 시작 때 유지", d.stopRemoteClient)
        assertTrue(d.unbindProcessNetwork)
        assertEquals("local-guard-kept", d.reason)
    }

    @Test
    fun logLinesCarryKeyInformation() {
        val blockLog = ServerClientGuardPolicy.clientBlockLog("tcp", ServerClientGuardPolicy.BLOCKED_BY_SERVER_SERVICE)
        assertTrue(blockLog.contains("tcp"))
        assertTrue(blockLog.contains("차단"))
        assertTrue(blockLog.contains("server-service"))

        val stopLog = ServerClientGuardPolicy.serverStartStopLog("tcp")
        assertTrue(stopLog.contains("tcp"))
        assertTrue(stopLog.contains("중지"))
        assertTrue(ServerClientGuardPolicy.SERVER_UNBIND_LOG.contains("bindProcessToNetwork(null)"))
    }

    // ── 2. 진단 로그 스로틀 ─────────────────────────────────────────────────

    @Test
    fun throttleAllowsFirstThenBlocksUntilIntervalPasses() {
        val t = DiagLogThrottle(intervalMs = 15_000L)
        assertTrue(t.shouldLog("udp:1.2.3.4:53", 1_000L))
        assertFalse(t.shouldLog("udp:1.2.3.4:53", 1_001L))
        assertFalse(t.shouldLog("udp:1.2.3.4:53", 15_999L))
        assertTrue(t.shouldLog("udp:1.2.3.4:53", 16_000L))
        assertFalse(t.shouldLog("udp:1.2.3.4:53", 30_000L))
        assertTrue(t.shouldLog("udp:1.2.3.4:53", 31_000L))
    }

    @Test
    fun throttleKeysAreIndependent() {
        val t = DiagLogThrottle(intervalMs = 15_000L)
        assertTrue(t.shouldLog("a", 0L))
        assertTrue(t.shouldLog("b", 0L))
        assertFalse(t.shouldLog("a", 1L))
        assertEquals(2, t.size())
    }

    @Test
    fun throttleResetsWhenClockGoesBackwards() {
        val t = DiagLogThrottle(intervalMs = 15_000L)
        assertTrue(t.shouldLog("k", 100_000L))
        assertTrue("시계가 뒤로 가면 다시 기록", t.shouldLog("k", 50_000L))
    }

    @Test
    fun throttleEvictsWhenMaxKeysExceededAndClears() {
        val t = DiagLogThrottle(intervalMs = 15_000L, maxKeys = 3)
        assertTrue(t.shouldLog("k1", 0L))
        assertTrue(t.shouldLog("k2", 0L))
        assertTrue(t.shouldLog("k3", 0L))
        assertTrue(t.shouldLog("k4", 0L)) // 자리 부족 → 표 비우고 기록
        assertEquals(1, t.size())
        assertTrue("비워졌으니 k1 은 다시 기록", t.shouldLog("k1", 0L))

        t.clear()
        assertEquals(0, t.size())
        assertTrue(t.shouldLog("k1", 0L))
    }

    @Test
    fun throttleDefaultIntervalIs15Seconds() {
        assertEquals(15_000L, DiagLogThrottle.DEFAULT_INTERVAL_MS)
    }

    // ── 3. 소스 회귀 검사 ──────────────────────────────────────────────────

    private fun source(rel: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$rel"),
        File("app/src/main/java/com/myinternet/share/$rel")
    ).firstOrNull { it.isFile }

    private fun buildGradle(): File? = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
        .firstOrNull { it.isFile }

    @Test
    fun versionIsBumpedTo139AndCode22() {
        val g = buildGradle()
        assertNotNull("build.gradle.kts 를 찾을 수 없습니다", g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 22"))
        assertTrue(src.contains("versionName = \"1.39\""))
        val main = source("MainActivity.kt")!!.readText()
        assertFalse(main.contains("?: \"1.35\""))
        assertFalse(main.contains("?: \"1.36\""))
        assertFalse(main.contains("?: \"1.37\""))
        assertTrue(main.contains("?: \"1.39\""))
        assertTrue(main.contains("\"1.39\""))
    }

    @Test
    fun mainActivityGuardsClientStartAndPreparesServerStart() {
        val main = source("MainActivity.kt")!!.readText()
        assertTrue(main.contains("ServerClientGuardPolicy.evaluateClientStart("))
        assertTrue("connectClientMode 가드", main.contains("blockRemoteClientIfServerActive(mode)"))
        assertTrue("requestVpnPermissionAndStart 가드", main.contains("blockRemoteClientIfServerActive(selectedMode)"))

        // connectClientMode 안에 가드 호출이 들어 있어야 한다
        val connectIdx = main.indexOf("private fun connectClientMode(mode: String)")
        assertTrue(connectIdx >= 0)
        val connectBody = main.substring(connectIdx, main.indexOf("private fun startQrScanLegacy", connectIdx))
        assertTrue(connectBody.contains("blockRemoteClientIfServerActive(mode)"))

        // requestVpnPermissionAndStart·startVpn 에도 가드
        val reqIdx = main.indexOf("private fun requestVpnPermissionAndStart(host: String)")
        assertTrue(main.substring(reqIdx, reqIdx + 600).contains("blockRemoteClientIfServerActive(selectedMode)"))
        val startIdx = main.indexOf("private fun startVpn(host: String)")
        assertTrue(main.substring(startIdx, startIdx + 500).contains("blockRemoteClientIfServerActive(selectedMode)"))

        // 차단 시 토스트 + AppLog
        val helperIdx = main.indexOf("private fun blockRemoteClientIfServerActive(mode: String)")
        assertTrue(helperIdx >= 0)
        val helper = main.substring(helperIdx, helperIdx + 1200)
        assertTrue(helper.contains("Toast.makeText("))
        assertTrue(helper.contains("AppLog.e("))
        assertTrue(helper.contains("BLOCK_MESSAGE"))

        // 서버 시작 전 준비: 원격 클라이언트 중지 + 망 고정 해제
        assertTrue(main.contains("ServerClientGuardPolicy.evaluateServerStart("))
        val prepIdx = main.indexOf("private fun prepareServerStart()")
        assertTrue(prepIdx >= 0)
        val prep = main.substring(prepIdx, prepIdx + 1600)
        assertTrue(prep.contains("stopClientSafely("))
        assertTrue(prep.contains("bindProcessToNetwork(null)"))
        assertTrue(main.substring(main.indexOf("private fun startServerMode()"), main.indexOf("private fun startServerMode()") + 1500)
            .contains("prepareServerStart()"))
    }

    @Test
    fun braveVpnServiceBlocksRemoteClientWhileServerActive() {
        val vpn = source("BraveVPNService.kt")!!.readText()
        assertTrue(vpn.contains("ServerClientGuardPolicy.evaluateClientStart("))
        assertTrue(vpn.contains("ServerClientGuardPolicy.BLOCK_MESSAGE"))
        assertTrue(vpn.contains("Toast.makeText("))
        assertTrue(vpn.contains("AppLog.e("))
        // onStartCommand 에서 서비스 시작 전 차단
        val onStart = vpn.indexOf("override fun onStartCommand(")
        val body = vpn.substring(onStart, vpn.indexOf("private fun blockRemoteClientStart", onStart))
        assertTrue(body.contains("ServerClientGuardPolicy.evaluateClientStart("))
        assertTrue(body.contains("blockRemoteClientStart(mode, blockDecision)"))
        assertTrue(body.contains("return START_NOT_STICKY"))
        // Wi-Fi 고정 직전에도 한 번 더 확인
        val bindIdx = vpn.lastIndexOf("cm.bindProcessToNetwork(wifiNet)")
        assertTrue(bindIdx >= 0)
        assertTrue(vpn.substring((bindIdx - 1500).coerceAtLeast(0), bindIdx).contains("lateGuard"))
    }

    @Test
    fun serverServiceAndLocalHotspotUnbindProcessNetwork() {
        val srv = source("ServerService.kt")!!.readText()
        assertTrue(srv.contains("ServerClientGuardPolicy.evaluateServerStart("))
        assertTrue(srv.contains("bindProcessToNetwork(null)"))
        assertTrue(srv.contains("BraveVPNService::class.java"))

        val hs = source("LocalHotspot.kt")!!.readText()
        assertTrue(hs.contains("ServerClientGuardPolicy.evaluateServerStart("))
        assertTrue(hs.contains("bindProcessToNetwork(null)"))
        assertTrue(hs.contains("BraveVPNService::class.java"))
    }

    @Test
    fun socks5ServerLogsUdpSendFailuresWithThrottle() {
        val socks = source("Socks5Server.kt")!!.readText()
        assertTrue("DiagLogThrottle 사용", socks.contains("DiagLogThrottle()"))
        assertTrue("UDP 전송 실패 문구", socks.contains("UDP 전송 실패"))
        assertTrue("AppLog.e(\"srv\", ...) 로 기록", socks.contains("AppLog.e(\"srv\", msg)"))
        assertTrue("스로틀 헬퍼", socks.contains("private fun logUdpSendFailure("))

        // us.send / upUs.send 의 catch 가 더 이상 무음(_: Exception) 이 아니어야 한다
        val lines = socks.lines()
        val sendIdx = lines.indices.filter {
            lines[it].contains("us.send(sp)") || lines[it].contains("upUs.send(sp)")
        }
        assertTrue("send 호출이 있어야 한다", sendIdx.isNotEmpty())
        for (idx in sendIdx) {
            val block = lines.subList(idx, (idx + 3).coerceAtMost(lines.size)).joinToString("\n")
            assertTrue("무음 send catch 가 남아 있다: ${lines[idx]}", block.contains("logUdpSendFailure("))
            assertFalse("catch (_: Exception) 가 남아 있다: ${lines[idx]}", lines[idx].contains("catch (_: Exception) { continue }"))
            assertFalse(lines[idx].contains("catch (_: Exception)"))
        }
        // UDP_ASSOCIATE 정상 시작/종료 진단 로그
        assertTrue(socks.contains("UDP_ASSOCIATE 시작"))
        assertTrue(socks.contains("UDP_ASSOCIATE 종료"))
        // TCP 성공 진단(스로틀)
        assertTrue(socks.contains("CONNECT 성공"))
    }
}
