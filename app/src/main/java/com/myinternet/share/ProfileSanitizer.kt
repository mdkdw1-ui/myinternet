package com.myinternet.share

/**
 * 저장된 우회 프로필 한 건. (v1.23)
 *
 * `EmbeddedXrayManager.XrayProfile` 은 그대로 두고, 정리(중복·깨진 항목 방어) 로직만
 * 안드로이드에 기대지 않는 순수 함수로 분리해 JVM 단위 테스트로 검증한다.
 */
data class ProfileRecord(
    val id: String,
    val name: String,
    val protocol: String,
    val uri: String,
    val summary: String = "",
    val warning: String = ""
)

/**
 * 프로필 목록 정리기.
 *
 * 왜 필요한가: 예전에는 `importLinks` 로 같은 링크를 이름만 바꿔 여러 번 붙여넣으면
 * 목록이 계속 늘고, 앱을 여러 번 업데이트하며 남은 옛 항목(id/uri 가 빈 값)이 그대로 남았다.
 * 그런 항목은 `getActiveProfile()` 이 "id 가 같다"는 조건을 못 찾아 목록 첫 항목으로
 * 떨어지면서, 사용자가 고른 프로필과 실제 연결 프로필이 어긋나 보이는 원인이 됐다.
 *
 * 정리 규칙
 *  1. URI 가 비었으면 버린다.
 *  2. URI 의 앞부분(#이름)을 뺀 값이 같으면 중복 → 먼저 나온 것(최근 가져온 것이 앞)을 남긴다.
 *  3. id 가 비었으면 URI 에서 만든 안정적인 값으로 되살린다(버리지 않는다 — 설정 유실 방지).
 *  4. vless/hysteria2/hy2 가 아닌 항목은 버린다.
 *  5. 활성 id 가 목록에 없으면 살아 있는 첫 프로필로 맞춘다.
 */
object ProfileSanitizer {
    val SUPPORTED_SCHEMES = setOf("vless", "hysteria2", "hy2")

    data class Dropped(val uri: String, val reason: String)

    data class Result(
        val kept: List<ProfileRecord>,
        val dropped: List<Dropped>,
        val duplicateCount: Int,
        val repairedIds: Int
    ) {
        /** 저장된 내용을 실제로 고쳐야 하는가. */
        val changed: Boolean get() = dropped.isNotEmpty() || duplicateCount > 0 || repairedIds > 0
    }

    fun schemeOf(uri: String): String {
        val trimmed = uri.trim()
        val idx = trimmed.indexOf("://")
        return if (idx <= 0) "" else trimmed.substring(0, idx).lowercase()
    }

    fun isJsonProfile(uri: String): Boolean = uri.trim().startsWith("{")

    /** 호스트 부분(중복 판정·이름 기본값에 쓴다). */
    fun hostOf(uri: String): String {
        val trimmed = uri.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) return ""
        var rest = trimmed.substring(schemeIdx + 3)
        val hash = rest.indexOf('#')
        if (hash >= 0) rest = rest.substring(0, hash)
        val q = rest.indexOf('?')
        if (q >= 0) rest = rest.substring(0, q)
        val slash = rest.indexOf('/')
        if (slash >= 0) rest = rest.substring(0, slash)
        val at = rest.lastIndexOf('@')
        if (at >= 0) rest = rest.substring(at + 1)
        return if (rest.startsWith("[")) {
            val close = rest.indexOf(']')
            if (close > 0) rest.substring(0, close + 1) else rest
        } else {
            rest.substringBefore(':')
        }
    }

    /** 중복 판정 키: 스킴 소문자 + #이름 제거 + 공백 제거. */
    fun uriKey(uri: String): String {
        val trimmed = uri.trim()
        val hash = trimmed.indexOf('#')
        val body = if (hash >= 0) trimmed.substring(0, hash) else trimmed
        val schemeIdx = body.indexOf("://")
        return if (schemeIdx <= 0) body.replace(" ", "") else
            body.substring(0, schemeIdx).lowercase() + body.substring(schemeIdx).replace(" ", "")
    }

    fun sanitize(records: List<ProfileRecord>): Result {
        val kept = ArrayList<ProfileRecord>(records.size)
        val dropped = ArrayList<Dropped>()
        val seen = HashSet<String>(records.size)
        var duplicates = 0
        var repairedIds = 0

        for (record in records) {
            val uri = record.uri.trim()
            if (uri.isEmpty()) {
                dropped.add(Dropped(record.uri, "링크 없음"))
                continue
            }
            if (!isJsonProfile(uri) && schemeOf(uri) !in SUPPORTED_SCHEMES) {
                dropped.add(Dropped(uri, "지원하지 않는 프로토콜"))
                continue
            }
            if (!isJsonProfile(uri) && hostOf(uri).isEmpty()) {
                dropped.add(Dropped(uri, "서버 주소 없음"))
                continue
            }
            val key = uriKey(uri)
            if (!seen.add(key)) {
                duplicates++
                continue
            }

            var id = record.id.trim()
            if (id.isEmpty()) {
                id = autoId(key)
                repairedIds++
            }
            val protocol = record.protocol.trim().lowercase().ifEmpty {
                if (isJsonProfile(uri)) "json" else schemeOf(uri)
            }
            val name = record.name.trim().ifEmpty {
                val host = hostOf(uri)
                when {
                    host.isNotEmpty() -> "${protocol.uppercase()} · $host"
                    else -> "프로필"
                }
            }
            kept.add(
                ProfileRecord(
                    id = id,
                    name = name,
                    protocol = protocol,
                    uri = uri,
                    summary = record.summary,
                    warning = record.warning
                )
            )
        }
        return Result(kept, dropped, duplicates, repairedIds)
    }

    /** 활성 프로필 id 를 실제 목록에 맞춘다. */
    fun resolveActiveId(records: List<ProfileRecord>, activeId: String): String {
        if (records.isEmpty()) return ""
        val wanted = activeId.trim()
        if (wanted.isNotEmpty() && records.any { it.id == wanted }) return wanted
        return records.first().id
    }

    /** URI 로 만든 안정적인 id (깨진 항목 복구용, 같은 URI 면 항상 같은 값). */
    fun autoId(uriKey: String): String = "auto-" + Integer.toHexString(uriKey.hashCode())
}
