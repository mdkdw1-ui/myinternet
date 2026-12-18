package com.myinternet.share

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * "연결 뒤 대상 사이트가 정말 열리는지"를 확인한 결과 종류 (v1.26).
 */
enum class SiteVerdict {
    /** HTTP 200~399 이고 차단 문구가 없음 → 열림 확인. */
    OPEN,
    /** Cloudflare 차단/챌린지 페이지(예: 403 + "Sorry, you have been blocked"). */
    CLOUDFLARE_BLOCKED,
    /** 그 밖의 HTTP 오류(404·500·차단 문구 없는 403 등). */
    HTTP_ERROR,
    /** 연결/타임아웃/DNS 등으로 응답을 받지 못함. */
    NETWORK_ERROR
}

data class SiteCheckResult(
    val url: String,
    val verdict: SiteVerdict,
    val httpCode: Int,
    val matchedMarker: String = "",
    val detail: String = "",
    val elapsedMs: Long = 0L
) {
    val isOpen: Boolean get() = verdict == SiteVerdict.OPEN
    val isBlocked: Boolean get() = verdict == SiteVerdict.CLOUDFLARE_BLOCKED

    /** 화면 배지/상태 문구용 짧은 요약. */
    val badge: String
        get() = when (verdict) {
            SiteVerdict.OPEN -> "✅ 사이트 열림 확인! (HTTP $httpCode, ${elapsedMs}ms)"
            SiteVerdict.CLOUDFLARE_BLOCKED ->
                "⛔ Cloudflare 차단됨 (HTTP $httpCode" + (if (matchedMarker.isNotEmpty()) " · $matchedMarker" else "") + ")"
            SiteVerdict.HTTP_ERROR -> "⚠ 사이트 응답 HTTP $httpCode — 차단 아님/오류"
            SiteVerdict.NETWORK_ERROR -> "⚠ 사이트 확인 실패: $detail"
        }
}

/**
 * 임시 OpenVPN 연결 후 대상 URL 에 실제 HTTP 요청을 보내 열림/차단을 판정한다 (v1.26).
 *
 * - OpenVPN 은 VpnService 이므로 앱이 여는 소켓은 터널을 통해 나간다.
 * - 리다이렉트는 프로토콜 변경(http↔https)까지 직접 따라간다(최대 5회).
 * - 403 등에 Cloudflare 차단 문구("Sorry, you have been blocked", "Attention Required",
 *   "cf-chl", "Just a moment" 등)가 있으면 Cloudflare 차단으로 본다.
 * - 판정 로직([judge]/[findBlockMarker])은 순수 함수라 JVM 단위 테스트로 검증한다.
 */
object SiteAccessChecker {
    const val DEFAULT_CHECK_URL = "https://kr49.topgirl.co"
    const val DEFAULT_TIMEOUT_MS = 8000
    const val MAX_BODY_BYTES = 64 * 1024
    const val MAX_REDIRECTS = 5

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    /** Cloudflare 차단/챌린지 페이지에서 흔히 보이는 문구(소문자 비교). */
    val CLOUDFLARE_BLOCK_MARKERS = listOf(
        "sorry, you have been blocked",
        "attention required",
        "cf-chl",
        "just a moment",
        "checking your browser",
        "cf-browser-verification"
    )

    /** 본문에서 차단 문구를 찾아 실제로 일치한 문구를 돌려준다(없으면 null). */
    fun findBlockMarker(body: String): String? {
        if (body.isEmpty()) return null
        val lower = body.lowercase(Locale.US)
        return CLOUDFLARE_BLOCK_MARKERS.firstOrNull { lower.contains(it) }
    }

    /**
     * HTTP 응답 하나로 판정한다.
     *  - 200~399 이고 차단 문구 없음 → OPEN
     *  - 차단 문구 있음 또는 cf-mitigated: challenge 헤더 → CLOUDFLARE_BLOCKED
     *  - 그 밖(403/404/5xx 등) → HTTP_ERROR
     */
    fun judge(httpCode: Int, body: String, headers: Map<String, String> = emptyMap()): SiteVerdict {
        val cfChallengeHeader = headers.entries.any { (k, v) ->
            k.equals("cf-mitigated", ignoreCase = true) && v.contains("challenge", ignoreCase = true)
        }
        val marker = findBlockMarker(body)
        if (cfChallengeHeader || marker != null) return SiteVerdict.CLOUDFLARE_BLOCKED
        if (httpCode in 200..399) return SiteVerdict.OPEN
        return SiteVerdict.HTTP_ERROR
    }

    /** 대소문자·공백을 정리하고 스킴이 없으면 https:// 를 붙인다. http/https 가 아니면 null. */
    fun normalizeUrl(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val withScheme = when {
            t.startsWith("http://", ignoreCase = true) -> "http://" + t.substring(7)
            t.startsWith("https://", ignoreCase = true) -> "https://" + t.substring(8)
            "://" in t -> return null
            else -> "https://$t"
        }
        return try {
            val u = URL(withScheme)
            val host = u.host ?: return null
            if (host.isBlank()) return null
            withScheme
        } catch (_: Throwable) {
            null
        }
    }

    private data class HttpSnapshot(
        val code: Int,
        val headers: Map<String, String>,
        val body: String,
        val location: String?
    )

    private fun readLimited(input: InputStream?): String {
        if (input == null) return ""
        return try {
            input.use { ins ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (total < MAX_BODY_BYTES) {
                    val want = minOf(buf.size, MAX_BODY_BYTES - total)
                    val r = ins.read(buf, 0, want)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    total += r
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun requestOnce(url: String, timeoutMs: Int): HttpSnapshot {
        val conn = (URL(url).openConnection() as? HttpURLConnection)
            ?: throw IOException("HTTP 연결을 만들 수 없습니다")
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Cache-Control", "no-cache")
            conn.setRequestProperty("Connection", "close")
            val code = conn.responseCode
            val headers = LinkedHashMap<String, String>()
            val fields = conn.headerFields
            if (fields != null) {
                for ((k, v) in fields) {
                    if (k == null) continue
                    headers[k.lowercase(Locale.US)] = (v ?: emptyList()).joinToString(", ")
                }
            }
            val stream = try {
                if (code in 200..299) conn.inputStream else conn.errorStream
            } catch (_: Throwable) {
                null
            }
            val body = if (code in 300..399) "" else readLimited(stream)
            return HttpSnapshot(code, headers, body, conn.getHeaderField("Location"))
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    /**
     * URL 을 실제로 열어 결과를 판정한다. 리다이렉트를 따라가 최종 응답으로 판정한다.
     * 예외를 던지지 않고 항상 [SiteCheckResult] 를 돌려준다.
     */
    fun check(urlText: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): SiteCheckResult {
        val startUrl = normalizeUrl(urlText)
            ?: return SiteCheckResult(
                urlText.trim(), SiteVerdict.NETWORK_ERROR, 0,
                detail = "주소 형식 오류"
            )
        val t0 = System.currentTimeMillis()
        val perCall = timeoutMs.coerceIn(1000, 30000)
        var current = startUrl
        var redirects = 0
        return try {
            while (true) {
                val snap = requestOnce(current, perCall)
                val location = snap.location?.trim().orEmpty()
                if (snap.code in 300..399 && location.isNotEmpty() && redirects < MAX_REDIRECTS) {
                    val next = try {
                        URL(URL(current), location).toString()
                    } catch (_: Throwable) {
                        null
                    }
                    if (next != null && (next.startsWith("http://", true) || next.startsWith("https://", true))) {
                        current = next
                        redirects++
                        continue
                    }
                }
                val marker = findBlockMarker(snap.body)
                val verdict = judge(snap.code, snap.body, snap.headers)
                val elapsed = System.currentTimeMillis() - t0
                val detail = when {
                    marker != null -> "차단 문구: $marker"
                    verdict == SiteVerdict.CLOUDFLARE_BLOCKED -> "Cloudflare 챌린지 헤더"
                    verdict == SiteVerdict.OPEN -> "정상 응답"
                    else -> "HTTP ${snap.code}"
                }
                return SiteCheckResult(
                    url = current,
                    verdict = verdict,
                    httpCode = snap.code,
                    matchedMarker = marker ?: "",
                    detail = detail,
                    elapsedMs = elapsed
                )
            }
            @Suppress("UNREACHABLE_CODE")
            SiteCheckResult(startUrl, SiteVerdict.NETWORK_ERROR, 0, detail = "응답 없음", elapsedMs = System.currentTimeMillis() - t0)
        } catch (t: Throwable) {
            SiteCheckResult(
                url = current,
                verdict = SiteVerdict.NETWORK_ERROR,
                httpCode = 0,
                detail = (t.message?.trim().orEmpty().ifEmpty { t.javaClass.simpleName }).take(120),
                elapsedMs = System.currentTimeMillis() - t0
            )
        }
    }
}
