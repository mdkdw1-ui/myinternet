package com.myinternet.share

/**
 * 상단 우측 [연결 끊기] 버튼과 전체 종료 정책 (v1.24).
 *
 * 지금 살아 있는 모든 연결(BraveVPN/Xray 내장 우회, 핫스팟 ServerService, WireGuard,
 * 임시 OpenVPN)을 한 번에 정리하는 순서를 Android 의존 없이 결정한다.
 */
data class ConnectionFlags(
    val braveVpn: Boolean = false,
    val wireGuard: Boolean = false,
    val hotspotServer: Boolean = false,
    val embeddedXray: Boolean = false,
    val tempOpenVpn: Boolean = false,
    val connecting: Boolean = false
) {
    val anyActive: Boolean get() = braveVpn || wireGuard || hotspotServer || embeddedXray || tempOpenVpn || connecting
}

enum class StopTarget {
    TEMP_OPENVPN,
    BRAVE_VPN,
    WIREGUARD,
    EMBEDDED_XRAY,
    HOTSPOT_SERVER
}

data class StopPlan(
    val targets: List<StopTarget>,
    val cancelPendingConnect: Boolean
) {
    val needed: Boolean get() = targets.isNotEmpty() || cancelPendingConnect
}

data class HeaderStopState(
    val label: String,
    val enabled: Boolean,
    val highlighted: Boolean
)

object ConnectionStopPolicy {

    /**
     * VPN 인터페이스를 먼저 비운 뒤(임시 OpenVPN → 이 폰 보호 VPN → WireGuard),
     * 내장 우회 코어(Xray)와 핫스팟 서버를 정리한다.
     * 핫스팟 서버는 마지막에 꺼서 진행 중인 클라이언트 연결이 VPN 해제 중 끊기지 않게 한다.
     */
    fun plan(flags: ConnectionFlags): StopPlan {
        val targets = ArrayList<StopTarget>(5)
        if (flags.tempOpenVpn) targets += StopTarget.TEMP_OPENVPN
        if (flags.braveVpn) targets += StopTarget.BRAVE_VPN
        if (flags.wireGuard) targets += StopTarget.WIREGUARD
        if (flags.embeddedXray) targets += StopTarget.EMBEDDED_XRAY
        if (flags.hotspotServer) targets += StopTarget.HOTSPOT_SERVER
        return StopPlan(targets, cancelPendingConnect = flags.connecting)
    }

    fun headerState(flags: ConnectionFlags): HeaderStopState {
        val active = flags.anyActive
        return HeaderStopState(
            label = if (active) "■ 연결 끊기" else "연결 끊기",
            enabled = active,
            highlighted = active
        )
    }

    fun isAnyActive(flags: ConnectionFlags): Boolean = flags.anyActive
}
