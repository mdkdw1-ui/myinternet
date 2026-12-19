package com.myinternet.share

import java.net.URLEncoder

/**
 * v1.31: DNS over HTTPS(DoH) 프리셋.
 *
 * RethinkDNS(celzero/rethink-app)·Intra(Jigsaw-Code/Intra)처럼 사용자가 신뢰하는
 * DoH 리졸버를 직접 고를 수 있게 한다.
 *  - Cloudflare(1.1.1.1) · Google(8.8.8.8) · AdGuard · Quad9 · 사용자 지정 URL
 *  - [Socks5Server] 의 자바 DoH 조회, [VpnGateClient] 의 부트스트랩 DoH,
 *    [EmbeddedXrayManager] 의 내장 코어 DNS 서버 설정이 모두 이 한 곳을 읽는다.
 *
 * 안드로이드 API 에 의존하지 않는 순수 Kotlin 이라 JVM 단위 테스트로 검증한다.
 */
data class DohPreset(
    val id: String,
    val label: String,
    val shortLabel: String,
    val queryTemplate: String,
    val xrayServer: String
)

object DohPresets {
    const val CLOUDFLARE = "cloudflare"
    const val GOOGLE = "google"
    const val ADGUARD = "adguard"
    const val QUAD9 = "quad9"
    const val CUSTOM = "custom"

    const val DEFAULT_ID = CLOUDFLARE
    // Xray 내장 코어는 부트스트랩 DNS 없이 DoH 서버 주소로 바로 연결하므로 IP 주소를 쓴다.
    const val CLOUDFLARE_XRAY = "https://1.1.1.1/dns-query"
    const val GOOGLE_XRAY = "https://8.8.8.8/dns-query"
    const val ADGUARD_XRAY = "https://94.140.14.14/dns-query"
    const val QUAD9_XRAY = "https://9.9.9.9/dns-query"

    /** 화면에 보여 주는 순서 그대로. */
    val ALL: List<DohPreset> = listOf(
        DohPreset(
            CLOUDFLARE, "Cloudflare (1.1.1.1)", "Cloudflare",
            "https://1.1.1.1/dns-query?name={name}&type=A", CLOUDFLARE_XRAY
        ),
        DohPreset(
            GOOGLE, "Google (8.8.8.8)", "Google",
            "https://dns.google/resolve?name={name}&type=A", GOOGLE_XRAY
        ),
        DohPreset(
            ADGUARD, "AdGuard DNS (광고·추적 차단)", "AdGuard",
            "https://dns.adguard-dns.com/resolve?name={name}&type=A", ADGUARD_XRAY
        ),
        DohPreset(
            QUAD9, "Quad9 (9.9.9.9 · 보안)", "Quad9",
            "https://dns.quad9.net:5053/dns-query?name={name}&type=A", QUAD9_XRAY
        )
    )

    fun find(id: String): DohPreset? = ALL.firstOrNull { it.id == id }

    /** id 가 없거나 알 수 없으면 기본(Cloudflare) 프리셋. */
    fun presetOrNull(id: String): DohPreset? = find(id)

    /**
     * 사용자 지정 DoH URL 검증. https:// 로 시작하고 호스트가 있으며 공백이 없어야 한다.
     * @return 정리된 URL, 또는 올바르지 않으면 null
     */
    fun normalizeCustomUrl(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || t.length > 300) return null
        if (!t.startsWith("https://", ignoreCase = true)) return null
        if (t.any { it.isWhitespace() }) return null
        val rest = t.substring("https://".length)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.startsWith(":") || authority.contains("@")) return null
        val host = authority.substringBefore(':')
        if (host.isEmpty() || host.startsWith(".") || host.endsWith(".")) return null
        return t
    }

    /**
     * JSON 조회용 URL. 템플릿에 {name}/{type} 자리가 있으면 바꿔 끼우고,
     * 없으면 기존 쿼리 뒤에 name=...&type=A 를 붙인다.
     */
    fun queryUrl(presetId: String, customUrl: String?, host: String): String {
        val encoded = try {
            URLEncoder.encode(host.trim(), "UTF-8")
        } catch (_: Throwable) {
            host.trim()
        }
        val template = when (presetId) {
            CUSTOM -> normalizeCustomUrl(customUrl)?.let { t ->
                if (t.contains("{name}")) t else appendJsonQuery(t)
            } ?: (find(CLOUDFLARE)!!.queryTemplate)
            else -> (find(presetId) ?: find(CLOUDFLARE)!!).queryTemplate
        }
        return template
            .replace("{name}", encoded)
            .replace("{type}", "A")
    }

    private fun appendJsonQuery(base: String): String {
        val sep = if (base.contains('?')) "&" else "?"
        return base + sep + "name={name}&type=A"
    }

    /**
     * Xray 내장 코어(dns.servers)에 넣을 DoH 서버 주소.
     * 사용자 지정 URL 은 {name} 템플릿을 뺀 기본 주소를 쓴다.
     */
    fun xrayServers(presetId: String, customUrl: String?): List<String> {
        if (presetId == CUSTOM) {
            val normalized = normalizeCustomUrl(customUrl)
            if (normalized != null) {
                return listOf(normalized.substringBefore('?').substringBefore('#'))
            }
            return listOf(CLOUDFLARE_XRAY)
        }
        val preset = find(presetId) ?: find(CLOUDFLARE)!!
        return listOf(preset.xrayServer)
    }

    /** 짧은 표시 이름. */
    fun shortLabel(presetId: String, customUrl: String?): String {
        if (presetId == CUSTOM) {
            val n = normalizeCustomUrl(customUrl) ?: return "사용자 지정(미입력)"
            return "직접 설정 · " + n.removePrefix("https://").substringBefore('/').take(24)
        }
        return (find(presetId) ?: find(CLOUDFLARE)!!).shortLabel
    }

    /** 상태 줄용 긴 이름. */
    fun label(presetId: String, customUrl: String?): String {
        if (presetId == CUSTOM) {
            val n = normalizeCustomUrl(customUrl) ?: return "사용자 지정 URL"
            return "사용자 지정 ($n)"
        }
        return (find(presetId) ?: find(CLOUDFLARE)!!).label
    }
}

/** DoH JSON 응답에서 IPv4 A 레코드만 꺼낸다. Cloudflare/Google/AdGuard/Quad9 표기를 모두 받는다. */
object DohResponseParser {
    fun isIpv4(text: String): Boolean {
        val parts = text.trim().split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' } &&
                (p.toIntOrNull() ?: 256) in 0..255
        }
    }

    fun parseIpv4(jsonText: String): List<String> {
        return try {
            val root = org.json.JSONObject(jsonText)
            val answers = root.optJSONArray("Answer") ?: root.optJSONArray("answers") ?: return emptyList()
            val out = LinkedHashSet<String>()
            for (i in 0 until answers.length()) {
                val obj = answers.optJSONObject(i) ?: continue
                val type = obj.optInt("type", 1)
                if (type != 1) continue
                val data = obj.optString("data", obj.optString("Data", "")).trim()
                if (isIpv4(data)) out.add(data)
            }
            out.toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
