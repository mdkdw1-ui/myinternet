package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.39 단위 테스트: Play Store / DownloadManager 업데이트 '대기 중...' 수정.
 *
 *  - 클라 폰(모바일 데이터·유심 없음, 핫스팟 Wi-Fi 만 연결)에서는 v1.37 의
 *    setUnderlyingNetworks(emptyArray()) 로 기반 망이 없어진 VPN 을 Android 가 과금(metered) 망으로
 *    취급해, Play Store·DownloadManager 가 "Wi-Fi 에서만 다운로드" 정책으로 업데이트를 멈춘다.
 *  - 원격 클라이언트(udp/tcp) 모드에서는 builder.setMetered(false) (API 29+) 로 VPN 을
 *    비과금(unmetered, NET_CAPABILITY_NOT_METERED) 망으로 선언해야 한다.
 *  - local(이 폰 보호 VPN) 모드는 setMetered 를 호출하지 않아 실제 기반 망의 과금 상태를 따른다.
 */
class V139UnmeteredVpnTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    // ── 1. 순수 정책 함수 ─────────────────────────────────────────────────

    @Test
    fun remoteClientModesDeclareUnmetered() {
        assertTrue("udp(원격 클라이언트)는 비과금 선언 대상", ClientNetworkPolicy.shouldSetUnmetered("udp"))
        assertTrue("tcp(원격 클라이언트)는 비과금 선언 대상", ClientNetworkPolicy.shouldSetUnmetered("tcp"))
    }

    @Test
    fun localModeDoesNotDeclareUnmetered() {
        assertFalse(
            "local(이 폰 보호 VPN)은 실제 기반 망(Wi-Fi/셀룰러)의 과금 상태를 따라야 한다",
            ClientNetworkPolicy.shouldSetUnmetered("local")
        )
    }

    @Test
    fun unknownOrEmptyModesDoNotDeclareUnmetered() {
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered(null))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered(""))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered("UDP"))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered("TCP"))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered("Local"))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered("wifi"))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered("direct"))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered("other"))
    }

    @Test
    fun shouldSetUnmeteredMatchesRemoteClientModeForAllModes() {
        for (mode in listOf("udp", "tcp", "local", "", null, "other")) {
            assertEquals(
                "mode=$mode",
                ClientNetworkPolicy.isRemoteClientMode(mode),
                ClientNetworkPolicy.shouldSetUnmetered(mode)
            )
            assertEquals(
                "mode=$mode (v1.37 기반 망 독립 선언과 같은 대상)",
                ClientNetworkPolicy.shouldSetEmptyUnderlyingNetworks(mode),
                ClientNetworkPolicy.shouldSetUnmetered(mode)
            )
        }
    }

    @Test
    fun shouldSetUnmeteredIsTrueForEveryNonLocalClientMode() {
        // 원격 클라이언트 모드(udp/tcp)는 모두 true, local·모르는 모드는 false
        assertTrue(ClientNetworkPolicy.shouldSetUnmetered("udp"))
        assertTrue(ClientNetworkPolicy.shouldSetUnmetered("tcp"))
        assertFalse(ClientNetworkPolicy.shouldSetUnmetered("local"))
    }

    // ── 2. BraveVPNService 적용 회귀 검사 ─────────────────────────────────

    @Test
    fun vpnServiceCallsPolicyGuardForSetMetered() {
        val f = source("BraveVPNService.kt")
        assertNotNull("BraveVPNService.kt 를 찾을 수 없습니다", f)
        val src = f!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }

        val guardCalls = codeLines.filter { it.contains("ClientNetworkPolicy.shouldSetUnmetered(mode)") }
        assertEquals("shouldSetUnmetered(mode) 정책 가드는 한 곳에서 쓴다: $guardCalls", 1, guardCalls.size)
        assertTrue(
            "SDK 가드(API 29 / VERSION_CODES.Q 이상) 안에서 builder.setMetered(false) 를 호출해야 한다",
            codeLines.any { it.contains("builder.setMetered(false)") }
        )
        assertTrue(
            "Build.VERSION_CODES.Q 가드가 있어야 한다",
            codeLines.any { it.contains("Build.VERSION_CODES.Q") }
        )
        assertTrue(
            "SDK_INT 비교(>= VERSION_CODES.Q) 가 있어야 한다",
            codeLines.any { it.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q") }
        )
    }

    @Test
    fun setMeteredCallIsAfterPolicyGuardAndInsideQBlock() {
        val src = source("BraveVPNService.kt")!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }

        val guardIdx = codeLines.indexOfFirst { it.contains("ClientNetworkPolicy.shouldSetUnmetered(mode)") }
        val qIdx = codeLines.indexOfFirst { it.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q") }
        val callIdx = codeLines.indexOfFirst { it.contains("builder.setMetered(false)") }
        assertTrue("guardIdx=$guardIdx callIdx=$callIdx", guardIdx >= 0 && callIdx > guardIdx)
        assertTrue("qIdx=$qIdx callIdx=$callIdx", qIdx >= 0 && callIdx > qIdx)

        // 가드 블록보다 안쪽(들여쓰기 깊이)에서 호출돼야 한다.
        val qIndent = codeLines[qIdx].indexOfFirst { it != ' ' }
        val callIndent = codeLines[callIdx].indexOfFirst { it != ' ' }
        assertTrue("Q 가드($qIndent) 안쪽에서 호출해야 한다: $callIndent", callIndent > qIndent)
    }

    @Test
    fun setMeteredIsNeverCalledTrue() {
        val src = source("BraveVPNService.kt")!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }
        val calls = codeLines.filter { it.contains("setMetered(") }
        assertEquals("setMetered 호출은 하나여야 한다: $calls", 1, calls.size)
        assertTrue("setMetered(false) 만 허용한다: $calls", calls[0].contains("setMetered(false)"))
        assertFalse(
            "setMetered(true) 가 남아 있으면 안 된다",
            codeLines.any { it.contains("setMetered(true)") }
        )
    }

    @Test
    fun v140UnderlyingDeclarationAndSetMeteredFalseBothPresentInOrder() {
        // v1.40: setMetered(false) 만으로는 부족하다 — 기반 망이 비어 있으면 안드로이드가 metered=true 로 덮어쓴다.
        //   핫스팟 Wi-Fi 기반 망 선언(arrayOf) + 비과금 선언(setMetered(false))이 둘 다 있고, 기반 망 선언이 먼저다.
        val src = source("BraveVPNService.kt")!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }
        assertTrue(
            "v1.40: 핫스팟 Wi-Fi 기반 망 선언(builder.setUnderlyingNetworks(arrayOf(...)))이 있어야 한다",
            codeLines.any { it.contains("builder.setUnderlyingNetworks(arrayOf(") }
        )
        assertTrue(
            "v1.37 회귀: Wi-Fi 를 못 찾았을 때의 기반 망 독립(emptyArray) 선언이 유지되어야 한다",
            codeLines.any { it.contains("builder.setUnderlyingNetworks(emptyArray())") }
        )
        val underlyingIdx = codeLines.indexOfFirst { it.contains("builder.setUnderlyingNetworks(") }
        val meteredIdx = codeLines.indexOfFirst { it.contains("builder.setMetered(false)") }
        assertTrue(
            "기반 망 선언($underlyingIdx) 뒤에 비과금 선언($meteredIdx)이 이어져야 한다",
            underlyingIdx >= 0 && meteredIdx > underlyingIdx
        )
        // 기반 망 선언은 Builder(빌드 전)에서만 한다 — establish 후 setUnderlyingNetworks 는 폴백(빈 배열) 전용.
        val postEstablishCalls = codeLines.filter { it.contains("setUnderlyingNetworks(") && !it.contains("builder.setUnderlyingNetworks(") }
        assertTrue(
            "빌드 후 setUnderlyingNetworks 호출은 빈 배열 폴백(emptyArray)뿐이어야 한다: $postEstablishCalls",
            postEstablishCalls.isNotEmpty() && postEstablishCalls.all { it.contains("setUnderlyingNetworks(emptyArray())") }
        )
    }

    @Test
    fun vpnServiceLogsClearUnmeteredDiagnosticMessage() {
        val src = source("BraveVPNService.kt")!!.readText()
        assertTrue("앱 로그 채널은 vpn", src.contains("AppLog.i(\n                        \"vpn\"") || src.contains("AppLog.i(\"vpn\""))
        assertTrue(src.contains("원격 클라이언트: 비과금(unmetered) 망 선언"))
        assertTrue(src.contains("setMetered=false"))
        assertTrue(src.contains("Play Store"))
        assertTrue(src.contains("DownloadManager"))
        assertTrue(src.contains("업데이트 대기 해소"))
    }

    // ── 3. 버전 단언 ──────────────────────────────────────────────────────

    @Test
    fun versionIs142AndCode25() {
        val g = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .firstOrNull { it.isFile }
        assertNotNull(g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 25"))
        assertTrue(src.contains("versionName = \"1.42\""))
        val main = source("MainActivity.kt")!!.readText()
        assertFalse("옛 1.38 fallback 이 남아 있으면 안 된다", main.contains("?: \"1.38\""))
        assertTrue(main.contains("?: \"1.42\""))
        assertTrue(main.contains("\"1.42\""))
    }
}
