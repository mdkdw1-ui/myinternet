package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.23 자가 진단 판정 문구 검증. */
class DiagVerdictTest {

    private fun check(id: String, state: CheckState, fix: FixAction = FixAction.NONE) =
        DiagCheck(id = id, title = id, state = state, detail = "$id 상세", fix = fix)

    @Test
    fun worstPicksFailureOverWarning() {
        assertEquals(
            CheckState.FAIL,
            DiagVerdict.worst(listOf(check("a", CheckState.OK), check("b", CheckState.WARN), check("c", CheckState.FAIL)))
        )
        assertEquals(CheckState.WARN, DiagVerdict.worst(listOf(check("a", CheckState.OK), check("b", CheckState.WARN))))
        assertEquals(CheckState.OK, DiagVerdict.worst(listOf(check("a", CheckState.OK))))
        assertEquals(CheckState.SKIP, DiagVerdict.worst(emptyList()))
    }

    @Test
    fun headlineReportsAllClear() {
        val checks = listOf(check("a", CheckState.OK), check("b", CheckState.OK), check("c", CheckState.SKIP))
        assertEquals("모두 정상 (2/3)", DiagVerdict.headline(checks))
    }

    @Test
    fun headlineReportsProblemsAndWarnings() {
        val checks = listOf(
            check("a", CheckState.OK),
            check("b", CheckState.WARN),
            check("c", CheckState.FAIL)
        )
        val text = DiagVerdict.headline(checks)
        assertTrue(text.contains("문제 1건"))
        assertTrue(text.contains("주의 1건"))
    }

    @Test
    fun countsGroupsStates() {
        val counts = DiagVerdict.counts(
            listOf(check("a", CheckState.OK), check("b", CheckState.OK), check("c", CheckState.FAIL))
        )
        assertEquals(2, counts[CheckState.OK])
        assertEquals(1, counts[CheckState.FAIL])
        assertEquals(0, counts[CheckState.WARN])
    }

    @Test
    fun actionableOnlyListsFixableProblems() {
        val checks = listOf(
            check("ok", CheckState.OK, FixAction.RESTART_CORE),
            check("fail", CheckState.FAIL, FixAction.RESTART_CORE),
            check("warn", CheckState.WARN, FixAction.OPEN_BATTERY_SETTINGS),
            check("skip", CheckState.SKIP, FixAction.START_CORE),
            check("nofix", CheckState.WARN, FixAction.NONE)
        )
        val fixes = DiagVerdict.actionable(checks).map { it.id }
        assertEquals(listOf("fail", "warn"), fixes)
    }

    @Test
    fun lineShowsSymbolTitleAndDetail() {
        assertEquals("✕ 내장 코어 — 멈춤", DiagVerdict.line(check("내장 코어", CheckState.FAIL).copy(detail = "멈춤")))
        assertEquals("✓ 항목", DiagVerdict.line(check("항목", CheckState.OK).copy(detail = " ")))
    }

    @Test
    fun reportContainsHeadlineThenEveryCheck() {
        val checks = listOf(check("코어", CheckState.FAIL, FixAction.RESTART_CORE), check("절전", CheckState.OK))
        val report = DiagVerdict.report(checks, header = "MyInternet v1.23")
        val lines = report.lines()
        assertEquals("MyInternet v1.23", lines[0])
        XCTAssertHeadline(lines[1])
        assertTrue(report.contains("코어"))
        assertTrue(report.contains("절전"))
        assertTrue(report.contains("복구 가능"))
    }

    private fun XCTAssertHeadline(text: String) {
        assertTrue("headline: $text", text.contains("문제 1건"))
    }
}
