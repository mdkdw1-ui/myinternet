package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.37 단위 테스트: 모바일 데이터가 없는 원격 클라이언트 폰의 VPN 인터넷 인식 수정.
 *
 *  - 클라 폰은 인터넷 없는 핫스팟 Wi-Fi(NOT_VALIDATED) 하나만 연결돼 있다.
 *  - 원격 클라이언트 모드(udp/tcp)에서는 builder.setUnderlyingNetworks(emptyArray()) 로
 *    기반 망 상속을 끊어 VPN 자체 인터넷 검증(generate_204)을 허용해야 한다.
 *  - local(이 폰 보호 VPN) 모드는 기존처럼 setUnderlyingNetworks 를 호출하지 않는다(기본 null).
 */
class V137NoCellularUnderlyingNetworkTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    // ── 1. 순수 정책 함수 ─────────────────────────────────────────────────

    @Test
    fun remoteClientModesDeclareEmptyUnderlyingNetworks() {
        assertTrue("udp(원격 클라이언트)는 기반 망 독립 선언 대상", ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks("udp"))
        assertTrue("tcp(원격 클라이언트)는 기반 망 독립 선언 대상", ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks("tcp"))
    }

    @Test
    fun localModeKeepsDefaultUnderlyingNetworks() {
        assertFalse("local(이 폰 보호 VPN)은 기본값(null) 유지 — 일반 Wi-Fi/셀룰러를 따른다", ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks("local"))
    }

    @Test
    fun unknownOrEmptyModesDoNotDeclareEmptyUnderlyingNetworks() {
        assertFalse(ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(null))
        assertFalse(ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(""))
        assertFalse(ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks("UDP"))
        assertFalse(ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks("TCP"))
        assertFalse(ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks("wifi"))
        assertFalse(ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks("direct"))
    }

    @Test
    fun policyMatchesRemoteClientModeForAllModes() {
        for (mode in listOf("udp", "tcp", "local", "", "other")) {
            assertEquals(
                "mode=$mode",
                ClientNetworkPolicy.isRemoteClientMode(mode),
                ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(mode)
            )
        }
    }

    // ── 2. BraveVPNService 적용 회귀 검사 ─────────────────────────────────

    @Test
    fun vpnServiceAppliesEmptyUnderlyingNetworksOnlyUnderRemotePolicyGuard() {
        val f = source("BraveVPNService.kt")
        assertNotNull("BraveVPNService.kt 를 찾을 수 없습니다", f)
        val src = f!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }

        assertTrue(
            "원격 클라이언트 모드 판단은 ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(mode) 를 써야 한다",
            codeLines.any { it.contains("ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(mode)") }
        )
        assertTrue(
            "SDK 가드(LOLLIPOP_MR1 이상) 안에서 builder.setUnderlyingNetworks(emptyArray()) 를 호출해야 한다",
            codeLines.any { it.contains("builder.setUnderlyingNetworks(emptyArray())") }
        )
        assertTrue(
            "Build.VERSION_CODES.LOLLIPOP_MR1 가드가 있어야 한다",
            codeLines.any { it.contains("Build.VERSION_CODES.LOLLIPOP_MR1") }
        )

        // 호출은 가드 블록 안에 있어야 한다: shouldSetEmptyUnderlyingNetworks(mode) 줄 뒤에 나온다.
        val guardIdx = codeLines.indexOfFirst { it.contains("ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(mode)") }
        val callIdx = codeLines.indexOfFirst { it.contains("builder.setUnderlyingNetworks(emptyArray())") }
        assertTrue("가드 줄($guardIdx)이 호출 줄($callIdx)보다 앞서야 한다", guardIdx >= 0 && callIdx > guardIdx)

        // setUnderlyingNetworks 호출은 emptyArray() 하나뿐이어야 한다(다른 곳에서 덮어쓰지 않는다).
        val calls = codeLines.filter { it.contains("setUnderlyingNetworks") }
        assertEquals("setUnderlyingNetworks 호출은 하나여야 한다: $calls", 1, calls.size)
        assertTrue(calls[0].contains("setUnderlyingNetworks(emptyArray())"))
    }

    @Test
    fun vpnServiceLogsClearDiagnosticMessage() {
        val src = source("BraveVPNService.kt")!!.readText()
        assertTrue(src.contains("원격 클라이언트: 모바일 데이터 없는 기기 대응"))
        assertTrue(src.contains("기반 망 독립(emptyArray)"))
        assertTrue(src.contains("자체 인터넷 검증 허용"))
    }

    @Test
    fun vpnServiceDoesNotPassWifiAsUnderlyingNetwork() {
        val src = source("BraveVPNService.kt")!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }
        assertFalse(
            "setUnderlyingNetworks(arrayOf(wifiNet)) 이 남아 있으면 안 된다",
            codeLines.any { it.contains("setUnderlyingNetworks(arrayOf") || it.contains("setUnderlyingNetworks(listOf") }
        )
        // 원격 클라이언트에서도 이 앱은 VPN 예외이고 프로세스 소켓은 핫스팟 Wi-Fi 에 고정된다.
        assertTrue(src.contains("bindProcessToNetwork(wifiNet)"))
    }

    @Test
    fun versionIs137AndCode20() {
        val g = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .firstOrNull { it.isFile }
        assertNotNull(g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 20"))
        assertTrue(src.contains("versionName = \"1.37\""))
        val main = source("MainActivity.kt")!!.readText()
        assertTrue(main.contains("?: \"1.37\""))
        assertTrue(main.contains("\"1.37\""))
    }
}
