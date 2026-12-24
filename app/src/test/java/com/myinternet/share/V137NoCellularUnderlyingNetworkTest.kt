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
    fun vpnServiceAppliesUnderlyingNetworksUnderRemotePolicyGuard() {
        val f = source("BraveVPNService.kt")
        assertNotNull("BraveVPNService.kt 를 찾을 수 없습니다", f)
        val src = f!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }

        assertTrue(
            "원격 클라이언트 모드의 기반 망 선언은 ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null) 로 정해야 한다 (v1.40)",
            codeLines.any { it.contains("ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null)") }
        )
        assertTrue(
            "SDK 가드(LOLLIPOP_MR1 이상) 안에서 builder.setUnderlyingNetworks(...) 를 호출해야 한다",
            codeLines.any { it.contains("builder.setUnderlyingNetworks(emptyArray())") } &&
                codeLines.any { it.contains("builder.setUnderlyingNetworks(arrayOf(") }
        )
        assertTrue(
            "Build.VERSION_CODES.LOLLIPOP_MR1 가드가 있어야 한다",
            codeLines.any { it.contains("Build.VERSION_CODES.LOLLIPOP_MR1") }
        )

        // 정책 계산 줄이 builder 호출들보다 앞서야 한다.
        val guardIdx = codeLines.indexOfFirst { it.contains("ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null)") }
        val wifiCallIdx = codeLines.indexOfFirst { it.contains("builder.setUnderlyingNetworks(arrayOf(") }
        val emptyCallIdx = codeLines.indexOfFirst { it.contains("builder.setUnderlyingNetworks(emptyArray())") }
        assertTrue("guardIdx=$guardIdx wifiCallIdx=$wifiCallIdx", guardIdx >= 0 && wifiCallIdx > guardIdx)
        assertTrue("guardIdx=$guardIdx emptyCallIdx=$emptyCallIdx", guardIdx >= 0 && emptyCallIdx > guardIdx)

        // local(DEFAULT) 모드는 builder.setUnderlyingNetworks 를 호출하지 않는다 — switch 문에 DEFAULT 분기가 없거나 else 로 비어 있어야 한다.
        assertFalse(
            "local(DEFAULT) 분기에서 setUnderlyingNetworks 를 호출하면 안 된다",
            codeLines.any { it.contains("UnderlyingNetworksMode.DEFAULT ->") && it.contains("setUnderlyingNetworks") }
        )
    }

    @Test
    fun vpnServiceLogsClearDiagnosticMessage() {
        val src = source("BraveVPNService.kt")!!.readText()
        assertTrue(src.contains("원격 클라이언트: 모바일 데이터 없는 기기 대응"))
        assertTrue(src.contains("기반 망 독립(emptyArray)"))
        assertTrue(src.contains("자체 인터넷 검증 허용"))
    }

    @Test
    fun v140PassesHotspotWifiAsUnderlyingNetworkForUnmeteredPlayStore() {
        // v1.40: Android 12~15 는 기반 망이 비어 있으면(emptyArray) VPN 을 무조건 metered 로 판정하므로
        //   핫스팟 Wi-Fi 를 기반 망으로 선언해야 NOT_METERED·TRANSPORT_WIFI 가 VPN 에 붙는다.
        val src = source("BraveVPNService.kt")!!.readText()
        val codeLines = src.lines().filterNot { it.trimStart().startsWith("//") }
        assertTrue(
            "v1.40: builder.setUnderlyingNetworks(arrayOf(wn)) 로 핫스팟 Wi-Fi 를 기반 망으로 선언해야 한다",
            codeLines.any { it.contains("builder.setUnderlyingNetworks(arrayOf(") }
        )
        // 원격 클라이언트에서도 이 앱은 VPN 예외이고 프로세스 소켓은 핫스팟 Wi-Fi 에 고정된다.
        assertTrue(src.contains("bindProcessToNetwork(wifiNet)"))
    }

    @Test
    fun versionIs142AndCode25() {
        val g = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .firstOrNull { it.isFile }
        assertNotNull(g)
        val src = g!!.readText()
        assertTrue(src.contains("versionCode = 25"))
        assertTrue(src.contains("versionName = \"1.42\""))
        val main = source("MainActivity.kt")!!.readText()
        assertTrue(main.contains("?: \"1.42\""))
        assertTrue(main.contains("\"1.42\""))
    }
}
