package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.23 프로필 정리(중복·깨진 항목 방어) 검증. */
class ProfileSanitizerTest {

    private val vless = "vless://11111111-2222-3333-4444-555555555555@193.123.167.118:9443" +
        "?encryption=none&security=reality&sni=www.microsoft.com&pbk=abc&type=tcp#Yantai"
    private val hy2 = "hysteria2://password123@193.123.167.118:8443?sni=bing.com#Yantai-HY2"

    private fun p(id: String, name: String, uri: String, protocol: String = "vless") =
        ProfileRecord(id = id, name = name, protocol = protocol, uri = uri, summary = "요약")

    @Test
    fun keepsValidProfilesInOrder() {
        val result = ProfileSanitizer.sanitize(listOf(p("a", "A", vless), p("b", "B", hy2, "hysteria2")))
        assertEquals(listOf("a", "b"), result.kept.map { it.id })
        assertFalse(result.changed)
        assertEquals(0, result.dropped.size)
    }

    @Test
    fun removesDuplicateUriIgnoringFragmentName() {
        val renamed = vless.replace("#Yantai", "#옌타이-새이름")
        val result = ProfileSanitizer.sanitize(listOf(p("new", "새 이름", renamed), p("old", "옛 이름", vless)))
        assertEquals(1, result.kept.size)
        assertEquals("new", result.kept[0].id)
        assertEquals(1, result.duplicateCount)
        assertTrue(result.changed)
    }

    @Test
    fun differentServersAreNotDuplicates() {
        val other = vless.replace("193.123.167.118", "10.0.0.5")
        val result = ProfileSanitizer.sanitize(listOf(p("a", "A", vless), p("b", "B", other)))
        assertEquals(2, result.kept.size)
        assertEquals(0, result.duplicateCount)
    }

    @Test
    fun dropsUnsupportedAndEmpty() {
        val result = ProfileSanitizer.sanitize(
            listOf(
                p("a", "A", "ss://abcd@1.2.3.4:8388#ss"),
                p("b", "B", "   "),
                p("c", "C", "vless://uuid@host:443?security=reality&pbk=k#ok")
            )
        )
        assertEquals(listOf("c"), result.kept.map { it.id })
        assertEquals(2, result.dropped.size)
        assertTrue(result.changed)
    }

    @Test
    fun recoversMissingIdInsteadOfDroppingProfile() {
        val result = ProfileSanitizer.sanitize(listOf(p("", "이름", hy2, "hysteria2")))
        assertEquals(1, result.kept.size)
        assertTrue(result.kept[0].id.startsWith("auto-"))
        assertEquals(1, result.repairedIds)
        assertTrue(result.changed)
        // 같은 URI 면 항상 같은 id (앱을 다시 켜도 활성 프로필이 흔들리지 않는다)
        val again = ProfileSanitizer.sanitize(listOf(p("", "이름", hy2, "hysteria2")))
        assertEquals(result.kept[0].id, again.kept[0].id)
    }

    @Test
    fun fillsEmptyName() {
        val result = ProfileSanitizer.sanitize(listOf(p("a", "  ", hy2, "hysteria2")))
        assertTrue(result.kept[0].name.contains("193.123.167.118"))
    }

    @Test
    fun resolveActiveIdFallsBackToFirstAlive() {
        val records = listOf(p("a", "A", vless), p("b", "B", hy2, "hysteria2"))
        assertEquals("b", ProfileSanitizer.resolveActiveId(records, "b"))
        assertEquals("a", ProfileSanitizer.resolveActiveId(records, "없는id"))
        assertEquals("a", ProfileSanitizer.resolveActiveId(records, ""))
        assertEquals("", ProfileSanitizer.resolveActiveId(emptyList(), "b"))
    }

    @Test
    fun hostAndSchemeParsing() {
        assertEquals("vless", ProfileSanitizer.schemeOf(vless))
        assertEquals("193.123.167.118", ProfileSanitizer.hostOf(vless))
        assertEquals("193.123.167.118", ProfileSanitizer.hostOf("vless://uuid@193.123.167.118:443?x=1#n"))
        assertEquals("", ProfileSanitizer.hostOf("깨진 링크"))
        assertTrue(ProfileSanitizer.uriKey(vless) == ProfileSanitizer.uriKey(vless.replace("#Yantai", "#다른이름")))
    }

    @Test
    fun jsonProfileIsAccepted() {
        val json = "{\"outbounds\":[{\"protocol\":\"vless\"}]}"
        val result = ProfileSanitizer.sanitize(listOf(ProfileRecord("j", "JSON", "json", json)))
        assertEquals(1, result.kept.size)
    }
}
