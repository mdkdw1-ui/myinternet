package com.myinternet.share

/**
 * v1.33: 자가 진단 '내장 코어' 항목 판정 정책 (순수 Kotlin · JVM 단위 테스트 대상).
 *
 * 배경: 우회 프로필이 저장돼 있다는 이유만으로 코어 꺼짐을 FAIL 로 잡으면,
 * 한국/원격 클라이언트(핫스팟)처럼 내장 코어(중국 우회)를 쓰지 않는 상황에서도
 * "문제 1건 · 자동 복구를 실행하세요" 오탐이 떴다.
 *
 * 실제 이상일 때만 FAIL/복구 대상으로 본다:
 *  - 마지막 시작 오류가 남아 있음([lastError] 비어 있지 않음)
 *  - 이 폰 보호 VPN(local 모드)이 켜져 있는데 코어가 꺼져 있음
 * 그 외에 프로필만 있고 코어가 꺼져 있는 상태는 SKIP("꺼짐 · 중국 우회 미사용 중").
 */
object CoreDiagPolicy {
    const val DETAIL_UNUSED = "꺼짐 · 중국 우회 미사용 중"
    const val DETAIL_NEEDED_LOCAL = "꺼져 있습니다 — 이 폰 보호 VPN에 내장 코어가 필요합니다"
    const val DETAIL_NO_PROFILE = "프로필이 없어 확인하지 않았습니다"

    /**
     * @param coreAlive 코어가 실제로 살아 있는가
     * @param coreBusy 시작/전환 중인가
     * @param activeProfileName 살아 있을 때 화면에 보여 줄 프로필 이름
     * @param lastError XrayService.lastError (마지막 시작 오류)
     * @param hasActiveProfile 활성 우회 프로필이 저장돼 있는가
     * @param tunnelRunning VPN 터널이 켜져 있는가
     * @param tunnelMode 현재 켜진 VPN 모드 ("local" 이면 이 폰 보호 VPN)
     */
    fun classify(
        coreAlive: Boolean,
        coreBusy: Boolean,
        activeProfileName: String,
        lastError: String,
        hasActiveProfile: Boolean,
        tunnelRunning: Boolean,
        tunnelMode: String
    ): DiagCheck = when {
        coreAlive -> DiagCheck(
            "core", "내장 코어", CheckState.OK,
            if (activeProfileName.isNotEmpty()) "$activeProfileName 실행 중" else "실행 중"
        )
        coreBusy -> DiagCheck(
            "core", "내장 코어", CheckState.WARN,
            "시작·전환 중입니다(잠시 후 다시 진단)", FixAction.NONE
        )
        lastError.isNotEmpty() -> DiagCheck(
            "core", "내장 코어", CheckState.FAIL,
            lastError.take(140), FixAction.RESTART_CORE
        )
        hasActiveProfile && tunnelRunning && tunnelMode == "local" -> DiagCheck(
            "core", "내장 코어", CheckState.FAIL,
            DETAIL_NEEDED_LOCAL, FixAction.START_CORE
        )
        hasActiveProfile -> DiagCheck(
            "core", "내장 코어", CheckState.SKIP, DETAIL_UNUSED
        )
        else -> DiagCheck("core", "내장 코어", CheckState.SKIP, DETAIL_NO_PROFILE)
    }
}
