package com.myinternet.share

/**
 * v1.35: 핫스팟 서버(로컬 핫스팟 + Socks5Server)와 원격 클라이언트(udp/tcp)의 동시 실행을 막는 순수 정책.
 *
 * 배경(2026-12-20 실제 로그):
 *  · 서버 폰(SM-S926N)에서 13:50:16 핫스팟과 Socks5Server(0.0.0.0:1080)가 정상 시작됐고,
 *    클라 폰(SM-N981N)이 13:51:22 에 연결을 시작했다.
 *  · 그런데 13:52:32 에 서버 폰에서 원격 클라이언트 연결(mode=tcp, host=10.226.165.1:1080)이
 *    동시에 시작되면서 BraveVPNService 가 bindProcessToNetwork(wifiNet) 으로 프로세스 기본 망을
 *    Wi-Fi 에 고정해 버렸다. 같은 프로세스에서 돌던 Socks5Server 의 업스트림까지 모바일 데이터로
 *    못 나가 CONNECT 실패 ... ENETUNREACH / 클라에 "연결 거부됨(SOCKS5 0x05)"가 났다.
 *  · 그래서 (1) 핫스팟 서버가 켜져 있으면 원격 클라이언트(udp/tcp) 시작을 차단하고,
 *          (2) 서버를 시작할 때는 켜져 있던 원격 클라이언트 VPN 을 먼저 끄고
 *              프로세스 망 고정을 해제(bindProcessToNetwork(null))한다.
 *  · 로컬 보호 VPN(mode="local")은 핫스팟 서버와 별개(프로세스 망을 Wi-Fi 에 묶지 않는다)이므로
 *    차단하지 않고 기존 동작을 유지한다.
 *
 * Android 클래스에 의존하지 않는 계산만 하므로 JVM 단위 테스트로 검증한다.
 */

/** 원격 클라이언트 시작 가능 여부. */
data class ClientStartDecision(
    val allowed: Boolean,
    /** 차단 원인: "server-service" | "local-hotspot" | null */
    val blockedBy: String?,
    /** 사용자 안내 문구(차단 시 [ServerClientGuardPolicy.BLOCK_MESSAGE]). */
    val message: String?
)

/** 서버 시작 준비 동작. */
data class ServerStartDecision(
    /** 켜져 있는 원격 클라이언트(udp/tcp) VPN 을 먼저 끄어야 하는가. */
    val stopRemoteClient: Boolean,
    /** 프로세스 기본 망 고정을 해제(bindProcessToNetwork(null))해야 하는가. */
    val unbindProcessNetwork: Boolean,
    /** "remote-client-running(udp)" | "local-guard-kept" | "none" */
    val reason: String
)

object ServerClientGuardPolicy {
    /** 차단 시 사용자에게 표시하는 안내 문구(토스트 · 상태 · AppLog). */
    const val BLOCK_MESSAGE =
        "핫스팟 서버가 켜져 있어 클라이언트 연결을 켤 수 없습니다. 서버 폰에서는 서버만 켜 두세요."

    const val BLOCKED_BY_SERVER_SERVICE = "server-service"
    const val BLOCKED_BY_LOCAL_HOTSPOT = "local-hotspot"

    /** 서버 시작 후 프로세스 망 고정 해제 로그. */
    const val SERVER_UNBIND_LOG = "서버 폰 프로세스 기본 망 고정 해제(bindProcessToNetwork(null))"

    /** 원격 클라이언트 모드(udp/tcp). "local" 은 이 폰 보호 VPN 이라 원격이 아니다. */
    fun isRemoteClientMode(mode: String?): Boolean = mode == "udp" || mode == "tcp"

    /** 이 폰 보호 VPN 모드인가. */
    fun isLocalGuardMode(mode: String?): Boolean = mode == "local"

    /** 핫스팟 서버(서비스 또는 로컬 핫스팟)가 실행 중인가. */
    fun isServerActive(serverServiceRunning: Boolean, localHotspotActive: Boolean): Boolean =
        serverServiceRunning || localHotspotActive

    /**
     * 원격 클라이언트(udp/tcp) 시작 판정.
     *  · 로컬 보호 VPN(local)은 서버가 켜져 있어도 허용.
     *  · udp/tcp 는 ServerService 또는 LocalHotspot 이 실행 중이면 차단 + 안내 문구.
     */
    fun evaluateClientStart(
        mode: String?,
        serverServiceRunning: Boolean,
        localHotspotActive: Boolean
    ): ClientStartDecision {
        if (!isRemoteClientMode(mode)) return ClientStartDecision(true, null, null)
        if (serverServiceRunning) {
            return ClientStartDecision(false, BLOCKED_BY_SERVER_SERVICE, BLOCK_MESSAGE)
        }
        if (localHotspotActive) {
            return ClientStartDecision(false, BLOCKED_BY_LOCAL_HOTSPOT, BLOCK_MESSAGE)
        }
        return ClientStartDecision(true, null, null)
    }

    /** 위 판정을 boolean 으로만 쓸 때. */
    fun shouldBlockRemoteClient(
        mode: String?,
        serverServiceRunning: Boolean,
        localHotspotActive: Boolean
    ): Boolean = !evaluateClientStart(mode, serverServiceRunning, localHotspotActive).allowed

    /**
     * 서버 시작 준비 판정.
     *  · 실행 중인 VPN 이 원격 클라이언트(udp/tcp)면 먼저 끄게 한다.
     *  · 로컬 보호 VPN(local)은 핫스팟 서버와 독립이므로 그대로 둔다.
     *  · 어느 경우든 프로세스 기본 망 고정은 해제해서 서버 업스트림이 절대 Wi-Fi 에 묶이지 않게 한다.
     */
    fun evaluateServerStart(vpnRunning: Boolean, activeClientMode: String?): ServerStartDecision {
        val stopRemote = vpnRunning && isRemoteClientMode(activeClientMode)
        val reason = when {
            stopRemote -> "remote-client-running(${activeClientMode ?: "?"})"
            vpnRunning && isLocalGuardMode(activeClientMode) -> "local-guard-kept"
            else -> "none"
        }
        return ServerStartDecision(
            stopRemoteClient = stopRemote,
            unbindProcessNetwork = true,
            reason = reason
        )
    }

    /** 클라이언트 차단 로그 한 줄(AppLog.e 용). */
    fun clientBlockLog(mode: String?, blockedBy: String?): String =
        "클라이언트(${mode ?: "?"}) 시작 차단: 핫스팟 서버 실행 중(${blockedBy ?: "?"}) — 서버 폰에서는 서버만 실행"

    /** 서버 시작 시 원격 클라이언트를 끄는 로그 한 줄(AppLog.i 용). */
    fun serverStartStopLog(activeClientMode: String?): String =
        "서버 시작 준비: 원격 클라이언트(${activeClientMode ?: "?"}) VPN 을 먼저 중지하고 프로세스 망 고정을 해제합니다"
}
