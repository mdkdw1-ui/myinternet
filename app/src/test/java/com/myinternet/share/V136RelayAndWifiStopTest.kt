package com.myinternet.share

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.36: 원격 클라이언트 로컬 릴레이 + 서버 셀룰러 바인딩 + 연결 끊기 시 Wi-Fi 중단.
 *  1) hev -> 127.0.0.1 릴레이 -> Wi-Fi 묶인 Java 소켓 -> 핫스팟 서버
 *  2) 서버 직접 포워딩은 검증된 인터넷 망(셀룰러 우선)에 묶고 UDP는 소켓 분리
 *  3) 상단 [연결 끊기]가 핫스팟·연결된 Wi-Fi까지 중단
 */
class V136RelayAndWifiStopTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    @Test
    fun remoteClientUsesLocalRelayBoundToWifi() {
        val brave = source("BraveVPNService.kt")!!.readText()
        assertTrue(brave.contains("relayUpstreamHost = host"))
        assertTrue(brave.contains("relayNetwork = wifiNet"))
        assertTrue(brave.contains("로컬 릴레이 시작"))
        val socks = source("Socks5Server.kt")!!.readText()
        assertTrue(socks.contains("relayNetwork?.socketFactory?.createSocket()"))
        assertTrue(socks.contains("relayNetwork?.bindSocket(upUs)"))
    }

    @Test
    fun serverOutboundBindsToValidatedInternetNetwork() {
        val socks = source("Socks5Server.kt")!!.readText()
        assertTrue(socks.contains("NET_CAPABILITY_VALIDATED"))
        assertTrue(socks.contains("TRANSPORT_CELLULAR"))
        assertTrue(socks.contains("outboundNetwork()?.bindSocket(netUs)"))
        assertTrue(socks.contains("newOutboundSocket()"))
        assertTrue(socks.contains("outboundNetwork()?.getAllByName(host)"))
    }

    @Test
    fun disconnectStopsConnectedWifiAndHotspot() {
        val main = source("MainActivity.kt")!!.readText()
        assertTrue(main.contains("stopConnectedWifi()"))
        assertTrue(main.contains("LocalHotspot.stop()"))
        assertTrue(main.contains("wm.disconnect()"))
        assertTrue(main.contains("wm.disableNetwork(netId)"))
    }

    @Test
    fun versionIs137() {
        val g = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .firstOrNull { it.isFile }
        assertNotNull(g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 20"))
        assertTrue(src.contains("versionName = \"1.37\""))
    }
}
