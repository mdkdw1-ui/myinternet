package com.myinternet.share

/**
 * 자가 진단 결과 모델과 판정 문구. (v1.23)
 *
 * 화면·알림에 그대로 나가는 문구를 만드는 순수 함수라 JVM 단위 테스트로 검증한다.
 */
enum class CheckState(val symbol: String, val label: String) {
    OK("✓", "정상"),
    WARN("!", "주의"),
    FAIL("✕", "문제"),
    SKIP("–", "해당 없음")
}

enum class FixAction {
    NONE,
    REPAIR_PROFILES,
    START_CORE,
    RESTART_CORE,
    REATTACH_TUNNEL,
    OPEN_BATTERY_SETTINGS,
    OPEN_NOTIFICATION_SETTINGS
}

data class DiagCheck(
    val id: String,
    val title: String,
    val state: CheckState,
    val detail: String,
    val fix: FixAction = FixAction.NONE
)

object DiagVerdict {
    private fun rank(state: CheckState): Int = when (state) {
        CheckState.FAIL -> 3
        CheckState.WARN -> 2
        CheckState.OK -> 1
        CheckState.SKIP -> 0
    }

    /** 가장 나쁜 상태. 모두 SKIP 이면 SKIP. */
    fun worst(checks: List<DiagCheck>): CheckState =
        checks.maxByOrNull { rank(it.state) }?.state ?: CheckState.SKIP

    fun counts(checks: List<DiagCheck>): Map<CheckState, Int> =
        CheckState.values().associateWith { state -> checks.count { it.state == state } }

    /** 한 줄 요약: "모두 정상 (9/9)" / "주의 1건 · 문제 1건" */
    fun headline(checks: List<DiagCheck>): String {
        if (checks.isEmpty()) return "진단 항목 없음"
        val c = counts(checks)
        val fail = c[CheckState.FAIL] ?: 0
        val warn = c[CheckState.WARN] ?: 0
        val ok = c[CheckState.OK] ?: 0
        return when {
            fail > 0 && warn > 0 -> "문제 ${fail}건 · 주의 ${warn}건 — 자동 복구를 실행하세요"
            fail > 0 -> "문제 ${fail}건 — 자동 복구를 실행하세요"
            warn > 0 -> "주의 ${warn}건 — 대부분 정상입니다"
            ok == 0 -> "확인한 항목 없음"
            else -> "모두 정상 (${ok}/${checks.size})"
        }
    }

    /** 자동 복구로 실제 조치할 수 있는 항목만. */
    fun actionable(checks: List<DiagCheck>): List<DiagCheck> =
        checks.filter { it.fix != FixAction.NONE && it.state != CheckState.OK && it.state != CheckState.SKIP }

    /** 화면·로그에 붙는 한 줄. */
    fun line(check: DiagCheck): String {
        val detail = check.detail.trim()
        return if (detail.isEmpty()) {
            "${check.state.symbol} ${check.title}"
        } else {
            "${check.state.symbol} ${check.title} — $detail"
        }
    }

    /**
     * v1.44: 진단 결과 공유 문구 — 앱 버전·시각·기기 정보를 머리글에 붙여 누구에게나 보낼 수 있게 한다.
     * 빈 시각·기기 정보는 줄을 넣지 않는다.
     */
    fun shareText(checks: List<DiagCheck>, appVersion: String, timestamp: String = "", deviceInfo: String = ""): String {
        val head = mutableListOf<String>()
        head.add("MyInternet v${appVersion.trim().removePrefix("v")} 자가 진단 결과")
        if (timestamp.isNotBlank()) head.add("시각: ${timestamp.trim()}")
        if (deviceInfo.isNotBlank()) head.add("기기: ${deviceInfo.trim()}")
        return report(checks, head.joinToString("\n"))
    }

    /** v1.44: 진단 결과 공유 시트 제목. */
    fun shareSubject(appVersion: String): String =
        "MyInternet v${appVersion.trim().removePrefix("v")} 진단 결과"

    fun report(checks: List<DiagCheck>, header: String = ""): String {
        val sb = StringBuilder()
        if (header.isNotEmpty()) sb.append(header).append('\n')
        sb.append(headline(checks))
        for (c in checks) {
            sb.append('\n').append(line(c))
        }
        val fixes = actionable(checks)
        if (fixes.isNotEmpty()) {
            sb.append("\n\n복구 가능: ").append(fixes.joinToString(", ") { it.title })
        }
        return sb.toString()
    }
}
