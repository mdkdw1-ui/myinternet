package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.33 단위 테스트.
 *  1) 자가 진단 '내장 코어' 판정 [CoreDiagPolicy] — 한국/원격 클라이언트에서 꺼짐 오탐 FAIL 제거
 *  2) 클라 VPN 이 일반 앱 인터넷을 막지 않도록 setUnderlyingNetworks 를 쓰지 않고
 *     bindProcessToNetwork(wifiNet) 만 쓰는지 소스 회귀 검사
 */
class V133VpnInternetAndCoreDiagTest {

    private fun classify(
        coreAlive: Boolean = false,
        coreBusy: Boolean = false,
        activeProfileName: String = "",
        lastError: String = "",
        hasActiveProfile: Boolean = true,
        tunnelRunning: Boolean = false,
        tunnelMode: String = ""
    ) = CoreDiagPolicy.classify(
        coreAlive = coreAlive,
        coreBusy = coreBusy,
        activeProfileName = activeProfileName,
        lastError = lastError,
        hasActiveProfile = hasActiveProfile,
        tunnelRunning = tunnelRunning,
        tunnelMode = tunnelMode
    )

    // ── 1. 내장 코어 진단 정책 ──────────────────────────────────────────────

    @Test
    fun aliveCoreIsOkWithProfileName() {
        val c = classify(coreAlive = true, activeProfileName = "중국 우회 A")
        assertEquals("core", c.id)
        assertEquals(CheckState.OK, c.state)
        assertEquals(FixAction.NONE, c.fix)
        assertTrue(c.detail.contains("중국 우회 A"))
        assertTrue(c.detail.contains("실행 중"))
    }

    @Test
    fun busyCoreIsWarnWithoutFix() {
        val c = classify(coreBusy = true, activeProfileName = "중국 우회 A")
        assertEquals(CheckState.WARN, c.state)
        assertEquals(FixAction.NONE, c.fix)
    }

    @Test
    fun lastErrorIsStillFailAndRestartable() {
        val c = classify(lastError = "xray 시작 실패: invalid config", tunnelRunning = false)
        assertEquals(CheckState.FAIL, c.state)
        assertEquals(FixAction.RESTART_CORE, c.fix)
        assertTrue(c.detail.contains("invalid config"))
    }

    @Test
    fun localProtectionVpnWithProfileButCoreOffIsFail() {
        val c = classify(hasActiveProfile = true, tunnelRunning = true, tunnelMode = "local")
        assertEquals(CheckState.FAIL, c.state)
        assertEquals(FixAction.START_CORE, c.fix)
        assertTrue(c.detail.contains("이 폰 보호 VPN"))
    }

    @Test
    fun remoteClientInKoreaWithCoreOffIsSkipNotFail() {
        for (mode in listOf("udp", "tcp")) {
            val c = classify(hasActiveProfile = true, tunnelRunning = true, tunnelMode = mode)
            assertEquals("mode=$mode", CheckState.SKIP, c.state)
            assertEquals(FixAction.NONE, c.fix)
            assertEquals(CoreDiagPolicy.DETAIL_UNUSED, c.detail)
            assertFalse(DiagVerdict.actionable(listOf(c)).contains(c))
        }
    }

    @Test
    fun vpnOffWithStoredProfileAndCoreOffIsSkipNotFail() {
        val c = classify(hasActiveProfile = true, tunnelRunning = false, tunnelMode = "")
        assertEquals(CheckState.SKIP, c.state)
        assertEquals(FixAction.NONE, c.fix)
        assertEquals(CoreDiagPolicy.DETAIL_UNUSED, c.detail)
    }

    @Test
    fun noProfileIsSkipWithNoProfileDetailEvenInLocalMode() {
        val c = classify(hasActiveProfile = false, tunnelRunning = true, tunnelMode = "local")
        assertEquals(CheckState.SKIP, c.state)
        assertEquals(FixAction.NONE, c.fix)
        assertEquals(CoreDiagPolicy.DETAIL_NO_PROFILE, c.detail)
    }

    @Test
    fun koreaDiagnosisHasNoProblemHeadlineOrAutoFix() {
        val checks = listOf(
            DiagCheck("profile", "우회 프로필", CheckState.OK, "중국 우회 A · VLESS"),
            classify(hasActiveProfile = true, tunnelRunning = true, tunnelMode = "udp"),
            DiagCheck("tunnel", "VPN 터널", CheckState.OK, "UDP 모드 · 상대 10.226.165.220")
        )
        val headline = DiagVerdict.headline(checks)
        assertFalse(headline.contains("문제"))
        assertFalse(headline.contains("자동 복구"))
        assertTrue(headline.contains("모두 정상"))
        assertTrue(DiagVerdict.actionable(checks).isEmpty())
    }

    @Test
    fun localCoreOffStillCountsAsProblemAndActionable() {
        val checks = listOf(
            DiagCheck("profile", "우회 프로필", CheckState.OK, "중국 우회 A · VLESS"),
            classify(hasActiveProfile = true, tunnelRunning = true, tunnelMode = "local")
        )
        val headline = DiagVerdict.headline(checks)
        assertTrue(headline.contains("문제 1건"))
        assertEquals(listOf(FixAction.START_CORE), DiagVerdict.actionable(checks).map { it.fix })
    }

    // ── 2. 클라 VPN 빌더 회귀 검사 ──────────────────────────────────────────

    private fun source(rel: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$rel"),
        File("app/src/main/java/com/myinternet/share/$rel")
    ).firstOrNull { it.isFile }

    @Test
    fun vpnServiceDoesNotSetUnderlyingNetworksToWifiButStillBindsProcessToWifi() {
        val f = source("BraveVPNService.kt")
        assertNotNull("BraveVPNService.kt 를 찾을 수 없습니다", f)
        val src = f!!.readText()
        // 주석에 남은 설명은 제외한다.
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }
        // v1.33: 핫스팟 Wi-Fi 를 기반 망으로 지정하면 VPN 이 오프라인으로 판정된다.
        assertFalse(
            "setUnderlyingNetworks(arrayOf(wifiNet)) 호출이 남아 있으면 핫스팟 Wi-Fi(인터넷 없음)에서 VPN 이 오프라인으로 판정된다",
            codeLines.any { it.contains("setUnderlyingNetworks(arrayOf") || it.contains("setUnderlyingNetworks(listOf") }
        )
        // v1.37: 허용되는 호출은 원격 클라이언트 모드의 기반 망 독립 선언(emptyArray)뿐이다.
        val calls = codeLines.filter { it.contains("setUnderlyingNetworks") }
        assertTrue("원격 클라이언트는 setUnderlyingNetworks(emptyArray()) 로 기반 망 상속을 끊어야 한다", calls.any { it.contains("setUnderlyingNetworks(emptyArray())") })
        assertTrue(
            "setUnderlyingNetworks 호출은 emptyArray() 선언 하나뿐이어야 한다: $calls",
            calls.all { it.contains("setUnderlyingNetworks(emptyArray())") }
        )
        assertTrue("bindProcessToNetwork(wifiNet) 로 프로세스 소켓을 Wi-Fi 에 고정해야 한다", src.contains("bindProcessToNetwork(wifiNet)"))
    }

    @Test
    fun diagnosticsUsesCorePolicyAndVersionIs133() {
        val diag = source("SelfDiagnostics.kt")!!.readText()
        assertTrue(diag.contains("CoreDiagPolicy.classify("))
        val main = source("MainActivity.kt")!!.readText()
        assertFalse(main.contains("?: \"1.32\""))
    }
}
