package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.26 연결 후 사이트 열림/Cloudflare 차단 판별 테스트. */
class SiteAccessCheckerTest {

    @Test
    fun judge200WithoutBlockMarkersIsOpen() {
        val html = "<!doctype html><html><head><title>kr49</title></head><body>OK</body></html>"
        assertEquals(SiteVerdict.OPEN, SiteAccessChecker.judge(200, html))
        assertEquals(SiteVerdict.OPEN, SiteAccessChecker.judge(301, ""))
        assertEquals(SiteVerdict.OPEN, SiteAccessChecker.judge(204, ""))
    }

    @Test
    fun judge403WithCloudflareBlockPageIsBlocked() {
        val body = """
            <!DOCTYPE html>
            <html><head><title>Attention Required! | Cloudflare</title></head>
            <body><h1>Sorry, you have been blocked</h1>
            <p>You are unable to access kr49.topgirl.co</p>
            <p>Cloudflare Ray ID: 8abc</p></body></html>
        """.trimIndent()
        assertEquals(SiteVerdict.CLOUDFLARE_BLOCKED, SiteAccessChecker.judge(403, body))
        assertEquals("sorry, you have been blocked", SiteAccessChecker.findBlockMarker(body))
    }

    @Test
    fun judgeDetectsOtherCloudflareChallengeMarkers() {
        assertEquals(
            SiteVerdict.CLOUDFLARE_BLOCKED,
            SiteAccessChecker.judge(403, "<html><title>Just a moment...</title><body>Checking your browser</body></html>")
        )
        assertEquals(
            SiteVerdict.CLOUDFLARE_BLOCKED,
            SiteAccessChecker.judge(503, "<html><body>... /cdn-cgi/challenge-platform/v1/cf-chl ...</body></html>")
        )
        assertEquals(
            SiteVerdict.CLOUDFLARE_BLOCKED,
            SiteAccessChecker.judge(403, "<html><body>no marker but challenge header</body></html>", mapOf("CF-Mitigated" to "challenge"))
        )
    }

    @Test
    fun judge403WithoutBlockMarkerIsHttpErrorNotCloudflareBlock() {
        assertEquals(SiteVerdict.HTTP_ERROR, SiteAccessChecker.judge(403, "<html><body>Forbidden</body></html>"))
        assertEquals(SiteVerdict.HTTP_ERROR, SiteAccessChecker.judge(404, "Not Found"))
        assertEquals(SiteVerdict.HTTP_ERROR, SiteAccessChecker.judge(502, "<html>Bad Gateway</html>"))
        assertEquals(SiteVerdict.OPEN, SiteAccessChecker.judge(200, ""))
        assertNull(SiteAccessChecker.findBlockMarker(""))
    }

    @Test
    fun normalizeUrlAddsHttpsAndRejectsBadInput() {
        assertEquals("https://kr49.topgirl.co", SiteAccessChecker.normalizeUrl("kr49.topgirl.co"))
        assertEquals("https://kr49.topgirl.co", SiteAccessChecker.normalizeUrl("  https://kr49.topgirl.co  "))
        assertEquals("http://example.com/a?b=1", SiteAccessChecker.normalizeUrl("http://example.com/a?b=1"))
        assertNull(SiteAccessChecker.normalizeUrl(""))
        assertNull(SiteAccessChecker.normalizeUrl("   "))
        assertNull(SiteAccessChecker.normalizeUrl("ftp://example.com"))
    }

    @Test
    fun checkRealHttpResponsesClassifiesBlockOpenRedirectAndPlain403() {
        val ss = java.net.ServerSocket(0, 20, java.net.InetAddress.getByName("127.0.0.1"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        Thread {
            while (running.get()) {
                try {
                    val sock = ss.accept()
                    sock.use { s ->
                        s.soTimeout = 2000
                        val reader = s.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: return@use
                        var line: String? = reader.readLine()
                        while (!line.isNullOrEmpty()) line = reader.readLine()
                        val path = requestLine.split(' ').getOrNull(1) ?: "/"
                        val code: Int
                        val headers: String
                        val body: String
                        when (path) {
                            "/ok" -> { code = 200; headers = ""; body = "<html><body>hello kr49</body></html>" }
                            "/blocked" -> {
                                code = 403; headers = ""
                                body = "<html><title>Attention Required! | Cloudflare</title><body>Sorry, you have been blocked</body></html>"
                            }
                            "/forbidden" -> { code = 403; headers = ""; body = "Forbidden" }
                            "/redir" -> { code = 302; headers = "Location: /ok\r\n"; body = "" }
                            "/challenge" -> { code = 200; headers = ""; body = "<html><body>Just a moment...</body></html>" }
                            else -> { code = 404; headers = ""; body = "Not Found" }
                        }
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 $code X\r\nContent-Length: ${bodyBytes.size}\r\n" +
                            "Content-Type: text/html\r\nConnection: close\r\n$headers\r\n" + body
                        s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        s.getOutputStream().flush()
                    }
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }.apply { isDaemon = true }.start()
        try {
            val base = "http://127.0.0.1:" + ss.localPort

            val ok = SiteAccessChecker.check("$base/ok", 3000)
            assertEquals(SiteVerdict.OPEN, ok.verdict)
            assertEquals(200, ok.httpCode)

            val blocked = SiteAccessChecker.check("$base/blocked", 3000)
            assertEquals(SiteVerdict.CLOUDFLARE_BLOCKED, blocked.verdict)
            assertEquals(403, blocked.httpCode)
            assertTrue(blocked.badge.contains("Cloudflare 차단됨"))

            val forbidden = SiteAccessChecker.check("$base/forbidden", 3000)
            assertEquals(SiteVerdict.HTTP_ERROR, forbidden.verdict)
            assertEquals(403, forbidden.httpCode)

            val redir = SiteAccessChecker.check("$base/redir", 3000)
            assertEquals(SiteVerdict.OPEN, redir.verdict)
            assertTrue(redir.url.endsWith("/ok"))

            // 200 이어도 Cloudflare 챌린지 문구가 있으면 차단으로 본다.
            val challenge200 = SiteAccessChecker.check("$base/challenge", 3000)
            assertEquals(SiteVerdict.CLOUDFLARE_BLOCKED, challenge200.verdict)
        } finally {
            running.set(false)
            try { ss.close() } catch (_: Throwable) {}
        }
    }

    @Test
    fun badgeTextsReflectVerdict() {
        val open = SiteCheckResult("https://example.com", SiteVerdict.OPEN, 200, elapsedMs = 120)
        assertTrue(open.isOpen)
        assertFalse(open.isBlocked)
        assertTrue(open.badge.contains("사이트 열림 확인"))

        val blocked = SiteCheckResult(
            "https://example.com", SiteVerdict.CLOUDFLARE_BLOCKED, 403,
            matchedMarker = "sorry, you have been blocked"
        )
        assertTrue(blocked.isBlocked)
        assertTrue(blocked.badge.contains("Cloudflare 차단됨"))
        assertTrue(blocked.badge.contains("403"))
    }
}
