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
    fun vpnServiceDeclaresUnderlyingByPolicyAndStillBindsProcessToWifi() {
        // v1.40: 기반 망 선언은 순수 정책(ClientNetworkPolicy.underlyingNetworksMode)으로 결정한다.
        //   - 핫스팟 Wi-Fi 를 찾았으면 그 Wi-Fi 를 기반 망으로 선언(arrayOf(wifiNet)) → NOT_METERED·Wi-Fi 전송 상속
        //   - 못 찾았으면 v1.37 처럼 emptyArray 로 독립 선언(폴백)
        //   - local 은 호출하지 않는다(DEFAULT)
        // 그와 별개로 프로세스 소켓은 계속 bindProcessToNetwork(wifiNet) 으로 핫스팟 Wi-Fi 에 고정한다.
        val f = source("BraveVPNService.kt")
        assertNotNull("BraveVPNService.kt 를 찾을 수 없습니다", f)
        val src = f!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }
        assertTrue(
            "기반 망 선언은 ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null) 정책으로 정해야 한다",
            codeLines.any { it.contains("ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null)") }
        )
        assertTrue(
            "v1.40: 핫스팟 Wi-Fi 를 기반 망으로 선언하는 builder.setUnderlyingNetworks(arrayOf(...)) 가 있어야 한다",
            codeLines.any { it.contains("builder.setUnderlyingNetworks(arrayOf(") }
        )
        assertTrue(
            "v1.37 회귀: Wi-Fi 를 못 찾았을 때의 기반 망 독립(emptyArray) 선언이 남아 있어야 한다",
            codeLines.any { it.contains("builder.setUnderlyingNetworks(emptyArray())") }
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
