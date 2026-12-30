package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.44: 자가 진단 결과 공유 문구·화면 연결 테스트.
 */
class V144DiagShareTest {

    private fun source(rel: String): String = listOf(
        File("src/main/java/com/myinternet/share/$rel"),
        File("app/src/main/java/com/myinternet/share/$rel")
    ).first { it.isFile }.readText()

    private val checks = listOf(
        DiagCheck("profile", "우회 프로필", CheckState.OK, "도쿄 01 · vless"),
        DiagCheck("socks", "로컬 SOCKS5", CheckState.FAIL, "포트 응답 없음", FixAction.RESTART_CORE),
        DiagCheck("battery", "절전 최적화", CheckState.WARN, "배터리 최적화가 켜져 있습니다", FixAction.OPEN_BATTERY_SETTINGS),
        DiagCheck("udp", "UDP 릴레이", CheckState.SKIP, "")
    )

    @Test
    fun shareTextHasVersionTimeDeviceAndReport() {
        val text = DiagVerdict.shareText(checks, "1.44", "2026-12-31 05:10", "SM-G991N · Android 14 (SDK 34)")
        val lines = text.split("\n")
        assertEquals("MyInternet v1.44 자가 진단 결과", lines[0])
        assertEquals("시각: 2026-12-31 05:10", lines[1])
        assertEquals("기기: SM-G991N · Android 14 (SDK 34)", lines[2])
        // 그 아래는 기존 report 와 같은 본문(요약 + 항목 + 복구 가능)
        assertTrue(text.contains(DiagVerdict.report(checks)))
        assertTrue(text.contains("문제 1건 · 주의 1건 — 자동 복구를 실행하세요"))
        assertTrue(text.contains("✕ 로컬 SOCKS5 — 포트 응답 없음"))
        assertTrue(text.contains("복구 가능: 로컬 SOCKS5, 절전 최적화"))
    }

    @Test
    fun shareTextOmitsBlankTimeAndDevice() {
        val text = DiagVerdict.shareText(checks, "v1.44")
        val lines = text.split("\n")
        assertEquals("MyInternet v1.44 자가 진단 결과", lines[0])
        assertEquals(DiagVerdict.headline(checks), lines[1])
        assertFalse(lines.any { it.startsWith("시각:") })
        assertFalse(lines.any { it.startsWith("기기:") })
        // 공백만 있는 값도 줄을 만들지 않는다
        val blank = DiagVerdict.shareText(checks, " 1.44 ", "   ", "  ")
        assertFalse(blank.contains("시각:"))
        assertFalse(blank.contains("기기:"))
        assertTrue(blank.startsWith("MyInternet v1.44 자가 진단 결과\n"))
    }

    @Test
    fun shareTextWorksForEmptyChecksAndAllOk() {
        val empty = DiagVerdict.shareText(emptyList(), "1.44")
        assertTrue(empty.contains("진단 항목 없음"))
        val ok = DiagVerdict.shareText(listOf(DiagCheck("a", "항목", CheckState.OK, "정상")), "1.44")
        assertTrue(ok.contains("✓ 항목 — 정상"))
        assertFalse(ok.contains("복구 가능"))
    }

    @Test
    fun shareSubjectIncludesVersionOnce() {
        assertEquals("MyInternet v1.44 진단 결과", DiagVerdict.shareSubject("1.44"))
        assertEquals("MyInternet v1.44 진단 결과", DiagVerdict.shareSubject("v1.44"))
        assertEquals("MyInternet v1.44 진단 결과", DiagVerdict.shareSubject(" 1.44 "))
    }

    @Test
    fun mainActivityWiresShareButtonAndClipboardFallback() {
        val main = source("MainActivity.kt")
        // 진단 결과 대화상자: 가운데 버튼이 '공유'
        assertTrue(main.contains(".setNeutralButton(\"공유\", null)"))
        assertTrue(main.contains("shareDiagnostics(checks)"))
        assertTrue(main.contains("private fun shareDiagnostics(checks: List<DiagCheck>)"))
        assertTrue(main.contains("DiagVerdict.shareText(checks, version, stamp, device)"))
        assertTrue(main.contains("DiagVerdict.shareSubject(version)"))
        assertTrue(main.contains("Intent(Intent.ACTION_SEND)"))
        assertTrue(main.contains("Intent.createChooser(send, \"진단 결과 공유\")"))
        // 공유 시트를 못 열면 클립보드에라도 복사
        assertTrue(main.contains("as android.content.ClipboardManager"))
        assertTrue(main.contains("진단 결과를 클립보드에 복사했습니다"))
        // 자동 복구 결과 대화상자에서도 복구 후 상태를 공유할 수 있다
        assertTrue(main.contains(".setNeutralButton(\"공유\") { _, _ -> if (again.isNotEmpty()) shareDiagnostics(again) }"))
        // 로그 화면은 메인 화면의 [로그] 버튼으로 그대로 열 수 있다
        assertTrue(main.contains("heroAction(\"로그\") { startActivity(Intent(this@MainActivity, LogActivity::class.java)) }"))
        // 진단 결과 본문은 기존 report 그대로
        assertTrue(main.contains(".setMessage(DiagVerdict.report(checks, \"MyInternet v\${appVersionName()}\"))"))
    }

    @Test
    fun versionBumpedTo144() {
        val src = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.isFile }.readText()
        assertTrue(src.contains("versionCode = 27"))
        assertTrue(src.contains("versionName = \"1.44\""))
        val main = source("MainActivity.kt")
        assertTrue(main.contains("?: \"1.44\""))
        assertTrue(main.contains("\"1.44\""))
    }
}
