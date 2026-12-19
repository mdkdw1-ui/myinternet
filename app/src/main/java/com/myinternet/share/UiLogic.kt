package com.myinternet.share

/**
 * v1.30: 화면 기능 보강용 순수 로직(안드로이드 의존 없음 · JVM 단위 테스트 대상).
 */

/** 후보 목록 필터 칩. */
enum class TempGradeFilter(val label: String) {
    ALL("전체"),
    FAST("빠름"),
    NORMAL("보통"),
    SLOW("느림"),
    HANDSHAKE("핸드셰이크"),
    FAVORITES("★ 즐겨찾기")
}

/** 임시 OpenVPN 후보 목록을 등급·핸드셰이크·즐겨찾기로 거르는 필터. 속도순(원래 순서)은 그대로 유지한다. */
object TempCandidateFilter {
    fun matches(p: ServerProbe, filter: TempGradeFilter): Boolean = matches(p, filter, emptySet())

    fun matches(p: ServerProbe, filter: TempGradeFilter, favorites: Set<String>): Boolean = when (filter) {
        TempGradeFilter.ALL -> true
        TempGradeFilter.FAST -> OpenVpnProbe.speedGradeOf(p) == VpnSpeedGrade.FAST
        TempGradeFilter.NORMAL -> OpenVpnProbe.speedGradeOf(p) == VpnSpeedGrade.NORMAL
        TempGradeFilter.SLOW -> OpenVpnProbe.speedGradeOf(p) == VpnSpeedGrade.SLOW
        TempGradeFilter.HANDSHAKE -> p.handshakeOk
        TempGradeFilter.FAVORITES -> p.server.id in favorites
    }

    fun apply(list: List<ServerProbe>, filter: TempGradeFilter): List<ServerProbe> =
        apply(list, filter, emptySet())

    fun apply(list: List<ServerProbe>, filter: TempGradeFilter, favorites: Set<String>): List<ServerProbe> =
        if (filter == TempGradeFilter.ALL) list else list.filter { matches(it, filter, favorites) }

    fun counts(list: List<ServerProbe>): Map<VpnSpeedGrade, Int> =
        VpnSpeedGrade.values().associateWith { g -> list.count { OpenVpnProbe.speedGradeOf(it) == g } }

    /** 예: "빠름 3 · 보통 5 · 느림 2" */
    fun summary(list: List<ServerProbe>): String {
        val c = counts(list)
        return VpnSpeedGrade.values().joinToString(" · ") { "${it.label} ${c[it] ?: 0}" }
    }

    /** 필터 칩에 붙일 개수(전체 / 핸드셰이크 / 등급별 / 즐겨찾기). */
    fun filterCount(list: List<ServerProbe>, filter: TempGradeFilter): Int =
        filterCount(list, filter, emptySet())

    fun filterCount(list: List<ServerProbe>, filter: TempGradeFilter, favorites: Set<String>): Int =
        when (filter) {
            TempGradeFilter.ALL -> list.size
            TempGradeFilter.HANDSHAKE -> list.count { it.handshakeOk }
            TempGradeFilter.FAVORITES -> list.count { it.server.id in favorites }
            else -> apply(list, filter, favorites).size
        }
}

/**
 * 지연 실행(delayed connect) 취소 토큰.
 *
 * 예: [연결 끊기]를 누른 직후 550ms 뒤 예약된 임시 OpenVPN 연결 작업이 뒤늦게 실행되어
 * 꺼진 줄 알았던 VPN 이 다시 붙는 경쟁을 막는다. 요청마다 새 토큰을 발급하고,
 * 예약 작업은 실행 직전에 자기 토큰이 아직 최신인지 확인한다.
 */
class RequestGate {
    private var counter = 0
    private var currentToken = 0

    @Synchronized
    fun next(): Int {
        currentToken = ++counter
        return currentToken
    }

    /** 진행 중인 모든 예약 작업을 무효화한다(취소 뒤에는 어떤 토큰도 유효하지 않다). */
    @Synchronized
    fun cancel() {
        currentToken = 0
    }

    @Synchronized
    fun isCurrent(token: Int): Boolean = token > 0 && token == currentToken

    @Synchronized
    fun current(): Int = currentToken
}

enum class RecentKind { SUCCESS, FAILURE, NONE }

data class RecentEventInfo(val kind: RecentKind, val text: String)

/**
 * 히어로 카드의 "최근 성공/실패" 한 줄을 만든다.
 * 지금 연결된 것이 있으면 성공을 먼저 보여주고, 아무것도 연결되지 않았을 때 실패 이유를 보여준다.
 */
object RecentEventLogic {
    fun compose(
        vpnError: String,
        openVpnError: String,
        tempError: String,
        vpnConnected: Boolean,
        tempConnected: Boolean,
        wireGuardOn: Boolean,
        serverOn: Boolean,
        coreAlive: Boolean
    ): RecentEventInfo {
        // 현재 무언가 연결되어 있으면 그 성공이 가장 최근 이벤트다.
        when {
            tempConnected -> return RecentEventInfo(RecentKind.SUCCESS, "최근 성공 · 임시 OpenVPN 연결됨")
            vpnConnected -> return RecentEventInfo(RecentKind.SUCCESS, "최근 성공 · VPN 터널 연결됨")
            wireGuardOn -> return RecentEventInfo(RecentKind.SUCCESS, "최근 성공 · WireGuard 연결됨")
            serverOn -> return RecentEventInfo(RecentKind.SUCCESS, "최근 성공 · 핫스팟 서버 실행 중")
        }
        val fail = when {
            vpnError.isNotBlank() -> vpnError.trim()
            openVpnError.isNotBlank() -> openVpnError.trim()
            tempError.isNotBlank() -> tempError.trim()
            else -> ""
        }
        if (fail.isNotEmpty()) {
            return RecentEventInfo(RecentKind.FAILURE, "최근 실패 · ${fail.take(80)}")
        }
        if (coreAlive) {
            return RecentEventInfo(RecentKind.SUCCESS, "최근 준비 · 내장 우회 준비됨 (VPN 꺼짐)")
        }
        return RecentEventInfo(RecentKind.NONE, "최근 이벤트 없음")
    }
}
