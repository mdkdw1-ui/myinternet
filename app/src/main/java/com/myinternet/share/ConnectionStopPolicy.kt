package com.myinternet.share

/**
 * 상단 우측 [연결 끊기] 버튼과 전체 종료 정책 (v1.24 · v1.32 개정).
 *
 * 지금 살아 있는 모든 연결(BraveVPN/Xray 내장 우회, 핫스팟 ServerService·LocalHotspot,
 * WireGuard, 임시 OpenVPN)을 한 번에 정리하는 순서를 Android 의존 없이 결정한다.
 *
 * v1.32: 상단 [연결 끊기]는 정리 후 앱 자체도 완전히 종료한다(기존 checkAndKill 패턴).
 *   → [StopPlan.exitApp], [AppExitPolicy] 가 종료 대기/킬 타이밍을 순수 Kotlin 으로 계산한다.
 */
data class ConnectionFlags(
    val braveVpn: Boolean = false,
    val wireGuard: Boolean = false,
    val hotspotServer: Boolean = false,
    val localHotspot: Boolean = false,
    val embeddedXray: Boolean = false,
    val tempOpenVpn: Boolean = false,
    val connecting: Boolean = false
) {
    val anyActive: Boolean
        get() = braveVpn || wireGuard || hotspotServer || localHotspot || embeddedXray || tempOpenVpn || connecting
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
    val cancelPendingConnect: Boolean,
    /** v1.32: 상단 [연결 끊기] 뒤 앱 프로세스까지 완전히 종료할지 여부. */
    val exitApp: Boolean = false
) {
    val needed: Boolean get() = targets.isNotEmpty() || cancelPendingConnect
}

data class HeaderStopState(
    val label: String,
    val enabled: Boolean,
    val highlighted: Boolean
)

enum class ExitAction {
    /** 아직 내려가는 서비스가 있으니 조금 더 기다린다. */
    WAIT,
    /** 이제 앱을 finish + killProcess 한다. */
    EXIT
}

/**
 * v1.32: [연결 끊기]·[앱 종료] 뒤 서비스들이 내려갈 때까지 기다렸다가 앱을 완전히 끝내는 정책.
 * 기존 MainActivity.checkAndKill(): 300ms 뒤 첫 확인, 250ms 간격 최대 6회 확인 후 즉시 종료.
 */
object AppExitPolicy {
    const val FIRST_CHECK_DELAY_MS = 300L
    const val POLL_INTERVAL_MS = 250L
    const val MAX_POLL_TRIES = 6

    fun isBusy(
        braveVpn: Boolean,
        wireGuard: Boolean,
        hotspotServer: Boolean,
        embeddedXray: Boolean,
        tempOpenVpn: Boolean
    ): Boolean = braveVpn || wireGuard || hotspotServer || embeddedXray || tempOpenVpn

    /** busy 이고 tries 가 남아 있으면 WAIT, 아니면(또는 maxTries 도달 시) EXIT. */
    fun nextAction(busy: Boolean, tries: Int, maxTries: Int = MAX_POLL_TRIES): ExitAction {
        if (!busy) return ExitAction.EXIT
        if (tries >= maxTries) return ExitAction.EXIT
        return ExitAction.WAIT
    }
}

object ConnectionStopPolicy {

    /**
     * VPN 인터페이스를 먼저 비운 뒤(임시 OpenVPN → 이 폰 보호 VPN → WireGuard),
     * 내장 우회 코어(Xray)와 핫스팟 서버(로컬 핫스팟 포함)를 정리한다.
     * 핫스팟 서버는 마지막에 꺼서 진행 중인 클라이언트 연결이 VPN 해제 중 끊기지 않게 한다.
     * v1.32: 상단 [연결 끊기] 동작이므로 정리할 것이 있으면 exitApp=true 로 앱까지 종료한다.
     */
    fun plan(flags: ConnectionFlags): StopPlan {
        val targets = ArrayList<StopTarget>(5)
        if (flags.tempOpenVpn) targets += StopTarget.TEMP_OPENVPN
        if (flags.braveVpn) targets += StopTarget.BRAVE_VPN
        if (flags.wireGuard) targets += StopTarget.WIREGUARD
        if (flags.embeddedXray) targets += StopTarget.EMBEDDED_XRAY
        if (flags.hotspotServer || flags.localHotspot) targets += StopTarget.HOTSPOT_SERVER
        val cancelPending = flags.connecting
        return StopPlan(
            targets = targets,
            cancelPendingConnect = cancelPending,
            exitApp = targets.isNotEmpty() || cancelPending
        )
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
