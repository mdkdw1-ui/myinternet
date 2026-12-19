package com.myinternet.share

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID

object EmbeddedXrayManager {
    private const val PREFS = "embedded_xray_prefs"
    private const val KEY_PROFILES = "profiles_json"
    private const val KEY_ACTIVE_ID = "active_id"

    const val DEFAULT_SOCKS_HOST = "127.0.0.1"
    const val DEFAULT_SOCKS_PORT = 10808

    data class XrayProfile(
        val id: String,
        val name: String,
        val protocol: String,
        val uri: String,
        val summary: String,
        val warning: String = ""
    )

    data class ImportResult(
        val addedCount: Int,
        val activeProfile: XrayProfile?,
        val warnings: List<String>,
        val error: String = ""
    )

    /**
     * 저장된 프로필 목록. (v1.23)
     * 읽을 때 [ProfileSanitizer] 를 거쳐 중복·깨진 항목이 화면과 연결 경로에 섞이지 않게 한다.
     * (실제 저장소 정리는 [repairProfiles] — 앱 시작·진단 복구 때 한 번 수행)
     */
    fun getProfiles(ctx: Context): List<XrayProfile> {
        return ProfileSanitizer.sanitize(readRecords(ctx)).kept.map(::toProfile)
    }

    private fun readRecords(ctx: Context): List<ProfileRecord> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PROFILES, "[]") ?: "[]"
        val out = ArrayList<ProfileRecord>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val uri = o.optString("uri").trim()
                if (uri.isEmpty()) continue
                out.add(
                    ProfileRecord(
                        id = o.optString("id").trim(),
                        name = o.optString("name", "프로필"),
                        protocol = o.optString("protocol", "vless"),
                        uri = uri,
                        summary = o.optString("summary", ""),
                        warning = o.optString("warning", "")
                    )
                )
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun toProfile(r: ProfileRecord): XrayProfile = XrayProfile(
        id = r.id,
        name = r.name,
        protocol = r.protocol,
        uri = r.uri,
        summary = r.summary,
        warning = r.warning
    )

    private fun toRecord(p: XrayProfile): ProfileRecord = ProfileRecord(
        id = p.id,
        name = p.name,
        protocol = p.protocol,
        uri = p.uri,
        summary = p.summary,
        warning = p.warning
    )

    /**
     * 아직 저장소에 남아 있는 중복·깨진 항목(정리 전 상태). 자가 진단이 "정리 필요"를 판단할 때 쓴다.
     */
    fun pendingCleanup(ctx: Context): ProfileSanitizer.Result =
        ProfileSanitizer.sanitize(readRecords(ctx))

    /**
     * 저장된 프로필 목록을 실제로 정리한다: 중복(같은 링크, 이름만 다름) 제거,
     * id/링크가 깨진 항목 복구, 지원하지 않는 프로토콜 제거, 활성 id 정합.
     * @return 사용자에게 보여줄 정리 결과 한 줄
     */
    fun repairProfiles(ctx: Context): String {
        val result = ProfileSanitizer.sanitize(readRecords(ctx))
        if (result.changed) {
            saveProfiles(ctx, result.kept.map(::toProfile))
            AppLog.i(
                "xray",
                "프로필 정리: 남김 ${result.kept.size} · 중복 ${result.duplicateCount} · " +
                    "제거 ${result.dropped.size} · id 복구 ${result.repairedIds}"
            )
        }
        val before = getActiveProfileId(ctx)
        val after = ProfileSanitizer.resolveActiveId(result.kept, before)
        if (after != before) setActiveProfileId(ctx, after)
        return if (result.changed) {
            "프로필 정리 완료 — 남김 ${result.kept.size}개(중복 ${result.duplicateCount}건, 깨진 항목 ${result.dropped.size}건 제거)"
        } else {
            "프로필 ${result.kept.size}개 · 정리할 항목 없음"
        }
    }

    private fun saveProfiles(ctx: Context, list: List<XrayProfile>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("protocol", p.protocol)
                    .put("uri", p.uri)
                    .put("summary", p.summary)
                    .put("warning", p.warning)
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PROFILES, arr.toString()).apply()
    }

    fun getActiveProfileId(ctx: Context): String {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_ID, "") ?: ""
    }

    fun setActiveProfileId(ctx: Context, id: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE_ID, id).apply()
    }

    fun getActiveProfile(ctx: Context): XrayProfile? {
        val list = getProfiles(ctx)
        if (list.isEmpty()) return null
        val id = getActiveProfileId(ctx)
        return list.firstOrNull { it.id == id } ?: list.first()
    }

    fun deleteProfile(ctx: Context, id: String) {
        val list = getProfiles(ctx).filterNot { it.id == id }
        saveProfiles(ctx, list)
        if (getActiveProfileId(ctx) == id) {
            setActiveProfileId(ctx, list.firstOrNull()?.id ?: "")
        }
    }

    fun importLinks(ctx: Context, rawText: String): ImportResult {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            return ImportResult(0, getActiveProfile(ctx), emptyList(), "붙여넣을 링크가 비어 있습니다.")
        }

        val candidates = ArrayList<String>()
        if (trimmed.startsWith("{")) {
            candidates.add(trimmed)
        } else {
            val regex = Regex("(?:vless|hysteria2|hy2)://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
            for (m in regex.findAll(trimmed)) {
                val token = m.value.trim().trimEnd(',', ';', ')', ']')
                if (token.isNotEmpty() && !candidates.contains(token)) {
                    candidates.add(token)
                }
            }
        }

        if (candidates.isEmpty()) {
            return ImportResult(
                0,
                getActiveProfile(ctx),
                emptyList(),
                "유효한 vless:// 또는 hysteria2:// 링크를 찾을 수 없습니다."
            )
        }

        val current = getProfiles(ctx).toMutableList()
        val warnings = ArrayList<String>()
        val imported = ArrayList<XrayProfile>()
        val parseErrors = ArrayList<String>()

        for (item in candidates) {
            try {
                val parsed = parseProfile(item)
                // JSON 빌드 사전 검증
                buildXrayConfigJson(parsed.uri, DEFAULT_SOCKS_PORT)
                // 같은 서버 링크를 이름만 바꿔 다시 붙여넣어도 목록이 늘지 않게 한다(#이름은 무시).
                val key = ProfileSanitizer.uriKey(parsed.uri)
                current.removeAll { ProfileSanitizer.uriKey(it.uri) == key }
                current.add(0, parsed)
                imported.add(parsed)
                if (parsed.warning.isNotEmpty()) {
                    warnings.add("${parsed.name}: ${parsed.warning}")
                }
            } catch (t: Throwable) {
                parseErrors.add(t.message ?: t.javaClass.simpleName)
            }
        }

        if (imported.isEmpty()) {
            return ImportResult(
                0,
                getActiveProfile(ctx),
                warnings,
                parseErrors.firstOrNull() ?: "링크 해석에 실패했습니다."
            )
        }

        saveProfiles(ctx, current)
        // vless:// 링크가 함께 있으면 Reality를 기본 활성으로 우선 선택
        val preferred = imported.firstOrNull { it.protocol == "vless" } ?: imported.first()
        setActiveProfileId(ctx, preferred.id)
        return ImportResult(imported.size, preferred, warnings, "")
    }

    private fun percentDecode(input: String): String {
        if (!input.contains('%')) return input
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length) {
                val hex = input.substring(i + 1, i + 3)
                val b = hex.toIntOrNull(16)
                if (b != null) {
                    out.write(b)
                    i += 3
                    continue
                }
            }
            val bytes = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes)
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun parseQueryMap(rawQuery: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (rawQuery.isEmpty()) return map
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = percentDecode(if (eq >= 0) pair.substring(0, eq) else pair).trim()
            val v = percentDecode(if (eq >= 0) pair.substring(eq + 1) else "").trim()
            if (k.isNotEmpty()) map[k] = v
        }
        return map
    }

    private data class ParsedUri(
        val scheme: String,
        val userInfo: String,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val fragment: String
    )

    private fun splitAuthority(authority: String, defaultPort: Int): Triple<String, String, Int> {
        val at = authority.lastIndexOf('@')
        val userInfo = if (at >= 0) percentDecode(authority.substring(0, at)) else ""
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) throw IllegalArgumentException("잘못된 IPv6 주소 형식")
            host = hostPort.substring(1, close)
            val rest = hostPort.substring(close + 1)
            port = if (rest.startsWith(":")) {
                rest.substring(1).toIntOrNull() ?: defaultPort
            } else {
                defaultPort
            }
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon > 0) {
                host = hostPort.substring(0, colon).trim()
                port = hostPort.substring(colon + 1).trim().toIntOrNull()
                    ?: throw IllegalArgumentException("잘못된 포트 번호")
            } else {
                host = hostPort.trim()
                port = defaultPort
            }
        }
        if (host.isEmpty()) throw IllegalArgumentException("서버 주소가 비어 있습니다")
        if (port !in 1..65535) throw IllegalArgumentException("포트 범위 오류: $port")
        return Triple(userInfo, host, port)
    }

    private fun parseGenericUri(rawUri: String): ParsedUri {
        val sIdx = rawUri.indexOf("://")
        if (sIdx <= 0) throw IllegalArgumentException("지원하지 않는 링크 형식")
        val scheme = rawUri.substring(0, sIdx).lowercase()
        val afterScheme = rawUri.substring(sIdx + 3)

        val hashIdx = afterScheme.indexOf('#')
        val fragment = if (hashIdx >= 0) percentDecode(afterScheme.substring(hashIdx + 1)).trim() else ""
        val beforeHash = if (hashIdx >= 0) afterScheme.substring(0, hashIdx) else afterScheme

        val qIdx = beforeHash.indexOf('?')
        val rawQuery = if (qIdx >= 0) beforeHash.substring(qIdx + 1) else ""
        val beforeQuery = if (qIdx >= 0) beforeHash.substring(0, qIdx) else beforeHash

        val slashIdx = beforeQuery.indexOf('/')
        val authority = if (slashIdx >= 0) beforeQuery.substring(0, slashIdx) else beforeQuery

        val defaultPort = 443
        val (userInfo, host, port) = splitAuthority(authority, defaultPort)
        val query = parseQueryMap(rawQuery)
        return ParsedUri(scheme, userInfo, host, port, query, fragment)
    }

    /**
     * pinSHA256 값을 Xray 코어가 받는 형식(쉼표로 구분한 64자리 hex)으로 정규화한다.
     *
     * 번들 코어(xtls/xray-core 676eaf66 · v26.11.9)의 infra/conf/transport_security.go 는
     * `pinnedPeerCertSha256` 문자열을 쉼표로 나눈 뒤 각 값을 hex.DecodeString(콜론 제거) 으로 읽고
     * 길이가 정확히 32바이트가 아니면 설정 전체를 실패시킨다(`incorrect pinnedPeerCertSha256 length`).
     * 따라서 OpenSSL 지문(hex·콜론)과 클라이언트별 base64/base64url 표기를 모두 hex 로 맞춘다.
     */
    private fun normalizePinSha256(raw: String): String {
        if (raw.isBlank()) return ""
        val out = ArrayList<String>()
        for (partRaw in raw.split(',', '|', ';')) {
            var part = partRaw.trim()
                .removePrefix("sha256/")
                .removePrefix("SHA256/")
                .removePrefix("SHA256 Fingerprint=")
                .replace(" ", "")
            if (part.isEmpty()) continue
            val hexCandidate = part.replace(":", "").lowercase()
            if (hexCandidate.matches(Regex("^[0-9a-f]{64}$"))) {
                if (!out.contains(hexCandidate)) out.add(hexCandidate)
                continue
            }
            // base64 / base64url 로 적힌 32바이트 지문도 받아준다.
            val b64 = part.replace('-', '+').replace('_', '/').trimEnd('=')
            if (b64.length < 40) continue
            val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
            val decoded = try {
                Base64.getDecoder().decode(padded)
            } catch (_: Throwable) {
                try {
                    Base64.getUrlDecoder().decode(padded)
                } catch (_: Throwable) {
                    null
                }
            }
            if (decoded != null && decoded.size == 32) {
                val hex = decoded.joinToString("") { String.format("%02x", it) }
                if (!out.contains(hex)) out.add(hex)
            }
        }
        return out.joinToString(",")
    }

    /** 밖에서 받아온 지문(hex/base64)을 코어용 hex 로 정규화. */
    fun normalizedPin(raw: String): String = normalizePinSha256(raw)

    /** 링크에 이미 들어 있는 pinSHA256(hex) 값. 없으면 "". */
    fun pinOf(rawUri: String): String {
        return try {
            val q = parseGenericUri(rawUri.trim()).query
            normalizePinSha256(q["pinSHA256"] ?: q["pcs"] ?: q["pin"] ?: q["pinsha256"] ?: "")
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * 자체 서명 인증서라 pin 없이는 TLS 검증이 불가능한 링크인지.
     * (Hysteria2 는 항상, VLESS 는 security=tls + insecure=1 일 때만)
     */
    fun needsPin(rawUri: String): Boolean {
        return try {
            val p = parseGenericUri(rawUri.trim())
            if (p.scheme == "hysteria2" || p.scheme == "hy2") {
                pinOf(rawUri).isEmpty()
            } else if (p.scheme == "vless") {
                val sec = (p.query["security"] ?: "none").lowercase()
                val insecure = p.query["insecure"] == "1" || p.query["allowInsecure"] == "1"
                sec == "tls" && insecure && pinOf(rawUri).isEmpty()
            } else false
        } catch (_: Throwable) {
            false
        }
    }

    data class TlsProbe(val host: String, val port: Int, val serverName: String, val quic: Boolean)

    /** libv2ray.fetchQuicCertSha256/fetchTlsCertSha256 로 지문을 받아올 대상. */
    fun tlsProbeOf(rawUri: String): TlsProbe? {
        return try {
            val p = parseGenericUri(rawUri.trim())
            val quic = p.scheme == "hysteria2" || p.scheme == "hy2"
            val sni = (p.query["sni"] ?: p.query["peer"] ?: p.host).trim().ifEmpty { p.host }
            TlsProbe(p.host, p.port, sni, quic)
        } catch (_: Throwable) {
            null
        }
    }

    /** 링크의 쿼리에 pinSHA256=<hex> 를 넣는다(기존 핀 파라미터는 제거). */
    fun withPin(rawUri: String, pinHex: String): String {
        val pin = normalizePinSha256(pinHex)
        if (pin.isEmpty()) return rawUri
        val uri = rawUri.trim()
        val hashIdx = uri.indexOf('#')
        val fragment = if (hashIdx >= 0) uri.substring(hashIdx) else ""
        val beforeHash = if (hashIdx >= 0) uri.substring(0, hashIdx) else uri
        val qIdx = beforeHash.indexOf('?')
        val base = if (qIdx >= 0) beforeHash.substring(0, qIdx) else beforeHash
        val rawQuery = if (qIdx >= 0) beforeHash.substring(qIdx + 1) else ""
        val kept = rawQuery.split('&')
            .filter { it.isNotEmpty() }
            .filterNot {
                val k = it.substringBefore('=').lowercase()
                k == "pinsha256" || k == "pcs" || k == "pin"
            }
        val merged = (kept + "pinSHA256=${pin.split(',')[0]}").joinToString("&")
        return "$base?$merged$fragment"
    }

    fun parseProfile(rawInput: String): XrayProfile {
        val trimmed = rawInput.trim()
        if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val outs = obj.optJSONArray("outbounds")
            if (outs == null || outs.length() == 0) {
                throw IllegalArgumentException("Xray JSON에 outbounds가 없습니다.")
            }
            val firstProto = outs.optJSONObject(0)?.optString("protocol", "json") ?: "json"
            return XrayProfile(
                id = UUID.randomUUID().toString(),
                name = "Xray JSON ($firstProto)",
                protocol = firstProto,
                uri = trimmed,
                summary = "직접 Xray JSON 설정"
            )
        }

        val parsed = parseGenericUri(trimmed)
        return when (parsed.scheme) {
            "vless" -> {
                if (parsed.userInfo.isEmpty()) throw IllegalArgumentException("VLESS UUID가 비어 있습니다.")
                val sec = (parsed.query["security"] ?: "none").lowercase()
                val net = (parsed.query["type"] ?: "tcp").lowercase()
                val name = parsed.fragment.ifEmpty { "VLESS-${parsed.host}:${parsed.port}" }
                val summary = "VLESS · ${sec.uppercase()} · ${net.uppercase()} (${parsed.host}:${parsed.port})"
                XrayProfile(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    protocol = "vless",
                    uri = trimmed,
                    summary = summary
                )
            }
            "hysteria2", "hy2" -> {
                if (parsed.userInfo.isEmpty()) throw IllegalArgumentException("Hysteria2 비밀번호(auth)가 비어 있습니다.")
                val rawPin = parsed.query["pinSHA256"] ?: parsed.query["pcs"] ?: parsed.query["pin"]
                    ?: parsed.query["pinsha256"] ?: ""
                val pin = normalizePinSha256(rawPin)
                val warning = if (pin.isEmpty()) {
                    "pinSHA256 인증서 지문이 없습니다. 번들 코어(v26.11.9)는 allowInsecure 를 제거해서 자체 서명 인증서는 핀으로만 검증됩니다 → 켤 때 지문을 자동으로 받아옵니다(실패하면 로그 확인)."
                } else ""
                val name = parsed.fragment.ifEmpty { "Hysteria2-${parsed.host}:${parsed.port}" }
                val pinTag = if (pin.isNotEmpty()) "pinSHA256" else "TLS"
                val summary = "Hysteria2 · UDP · $pinTag (${parsed.host}:${parsed.port})"
                XrayProfile(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    protocol = "hysteria2",
                    uri = trimmed,
                    summary = summary,
                    warning = warning
                )
            }
            else -> throw IllegalArgumentException("지원하지 않는 프로토콜: ${parsed.scheme}")
        }
    }

    /** Xray 코어가 직접 쓰는 로그 파일 이름 (LogActivity·진단에서 함께 본다). */
    const val XRAY_LOG = "xray.log"
    const val XRAY_ACCESS_LOG = "xray-access.log"

    fun xrayLogFile(ctx: Context) = File(ctx.filesDir, XRAY_LOG)
    fun xrayAccessLogFile(ctx: Context) = File(ctx.filesDir, XRAY_ACCESS_LOG)

    fun buildXrayConfigJson(
        rawInput: String,
        socksPort: Int = DEFAULT_SOCKS_PORT,
        filesDir: File? = null,
        dohServers: List<String>? = null
    ): String {
        val trimmed = rawInput.trim()
        if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            val inbounds = root.optJSONArray("inbounds")
            if (inbounds == null || inbounds.length() == 0) {
                root.put("inbounds", JSONArray().put(buildSocksInbound(socksPort)))
            }
            if (root.optJSONObject("log") == null) {
                root.put("log", buildLogConfig(filesDir))
            }
            applyDnsAndQuicFix(root, blockQuic = usesVisionOrHysteria(root), dohServers = dohServers)
            return root.toString()
        }

        val parsed = parseGenericUri(trimmed)
        val proxyOutbound = when (parsed.scheme) {
            "vless" -> buildVlessOutbound(parsed)
            "hysteria2", "hy2" -> buildHysteria2Outbound(parsed)
            else -> throw IllegalArgumentException("지원하지 않는 프로토콜: ${parsed.scheme}")
        }

        val root = JSONObject()
        // Xray 내부 오류(TLS·인증서·다이얼 실패)를 파일로 남긴다.
        // libv2ray 는 Go 코어의 stdout 을 잡아주지 않으므로, 코어가 직접 쓰는 log.error/access 를 쓴다.
        root.put("log", buildLogConfig(filesDir))
        root.put("inbounds", JSONArray().put(buildSocksInbound(socksPort)))
        root.put(
            "outbounds",
            JSONArray()
                .put(proxyOutbound)
                .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
                .put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
                .put(JSONObject().put("tag", DNS_OUT_TAG).put("protocol", "dns"))
        )
        // DNS 질의(198.18.0.2:53)는 dns-out 이 받고, QUIC(UDP 443)은 막는다 — buildDnsRule/buildQuicBlockRule 주석 참고.
        val rules = buildBaseRules()
        rules.put(
            JSONObject()
                .put("type", "field")
                .put("ip", JSONArray().put("127.0.0.0/8").put("::1/128"))
                .put("outboundTag", "direct")
        )
        rules.put(
            JSONObject()
                .put("type", "field")
                .put("port", "1-65535")
                .put("outboundTag", "proxy")
        )
        root.put("dns", buildDnsConfig(dohServers))
        root.put(
            "routing",
            JSONObject()
                // domainStrategy=AsIs: 로컬 DNS 질의를 아예 하지 않고 도메인을 그대로 서버로 넘긴다.
                // (이 앱은 hev 의 mapdns 가 가짜 IP 를 내주고 도메인을 ATYP=3 으로 전달하므로
                //  여기서 UseIP 로 바꾸면 오히려 폰의 느린 로컬 DNS 지연이 끼여들어 느려진다.)
                .put("domainStrategy", "AsIs")
                .put("rules", rules)
        )
        return root.toString()
    }

    /** hev mapdns·VPN DNS 주소. 이 주소:53 으로 들어온 DNS 질의는 내장 DNS 가 받아야 한다. */
    private const val FAKE_DNS_IP = "198.18.0.2"

    /** 내장 DNS(dns) 아웃바운드 태그. */
    private const val DNS_OUT_TAG = "dns-out"

    /**
     * 내장 DNS 설정 — dns 아웃바운드가 이 서버들로 직접 질의한다.
     *
     * 번들 코어(xtls/xray-core 676eaf66 · v26.11.9) 실측(SOCKS5 UDP 로 198.18.0.2:53 질의):
     *  · `servers` 만으로도 dns-out 이 A/AAAA 를 조회해 응답하고, 조회 트래픽은 routing 규칙을
     *    그대로 타서 proxy(터널)로 나간다 → 중국 DNS 오염을 피한다.
     *  · `queryStrategy=UseIPv4`: AAAA 질의에는 빈 응답(NOERROR·0 answers)을 준다. 실제 AAAA 를 주면
     *    앱이 서버가 나갈 수 없는 IPv6 주소로 먼저 붙다 실패하므로, 이 앱의 가짜 IPv4(mapdns)→도메인
     *    경로만 쓰게 한다.
     *  · HTTPS(SVCB) 질의는 코어 기본값(nonIPQuery=reject)대로 빈 응답을 준다 — 타임아웃 없음.
     */
    private fun buildDnsConfig(dohServers: List<String>? = null): JSONObject {
        val servers = JSONArray()
        val list = (dohServers?.filter { it.isNotBlank() }?.ifEmpty { null } ?: DEFAULT_DOH_SERVERS).distinct()
        for (s in list) servers.put(s)
        return JSONObject()
            .put("servers", servers)
            .put("queryStrategy", "UseIPv4")
    }

    private val DEFAULT_DOH_SERVERS = listOf("1.1.1.1", "8.8.8.8")

    /**
     * 모든 내장 우회 프로필 공통 라우팅 앞머리.
     * 1) hev 의 mapdns 는 A 레코드만 직접 응답하고 AAAA·HTTPS 같은 질의는 198.18.0.2:53 목적지 그대로
     *    SOCKS5 로 넘긴다. 이걸 proxy 아웃바운드로 보내면 존재하지 않는 198.18.0.2:53 으로 나가
     *    타임아웃·무응답만 쌓인다(xray.log 에 초당 수 건). dns-out 이 받아 실제로 질의하게 한다.
     * 2) VLESS(flow=xtls-rprx-vision)도 Hysteria2 도 QUIC(UDP 443)을 나르지 못한다.
     *    · Vision: proxy/vless/outbound 가 `XTLS rejected UDP/443 traffic` 으로 즉시 거절(실측 로그)
     *    · Hysteria2: QUIC DATAGRAM MaxDatagramFrameSize 1200 초과 패킷 유실
     *    UDP 443 만 막으면 브라우저·유튜브가 바로 TCP(HTTPS)로 내려와 훨씬 안정적이다.
     */
    private fun buildBaseRules(): JSONArray {
        val rules = JSONArray()
        rules.put(buildDnsRule())
        rules.put(buildQuicBlockRule())
        return rules
    }

    private fun buildDnsRule(): JSONObject {
        return JSONObject()
            .put("type", "field")
            .put("network", "udp")
            .put("ip", JSONArray().put(FAKE_DNS_IP))
            .put("port", 53)
            .put("outboundTag", DNS_OUT_TAG)
    }

    private fun buildQuicBlockRule(): JSONObject {
        return JSONObject()
            .put("type", "field")
            .put("network", "udp")
            .put("port", 443)
            .put("outboundTag", "block")
    }

    /** 직접 넣은 Xray JSON 프로필에도 같은 DNS·QUIC 수정을 건다(이미 있으면 건드리지 않는다). */
    private fun applyDnsAndQuicFix(root: JSONObject, blockQuic: Boolean, dohServers: List<String>? = null) {
        if (root.optJSONObject("dns") == null) root.put("dns", buildDnsConfig(dohServers))

        val outbounds = root.optJSONArray("outbounds")
            ?: JSONArray().also { root.put("outbounds", it) }
        var hasDnsOut = false
        for (i in 0 until outbounds.length()) {
            val o = outbounds.optJSONObject(i) ?: continue
            if (o.optString("protocol") == "dns" || o.optString("tag") == DNS_OUT_TAG) {
                hasDnsOut = true
                break
            }
        }
        if (!hasDnsOut) {
            outbounds.put(JSONObject().put("tag", DNS_OUT_TAG).put("protocol", "dns"))
        }
        // QUIC 차단 규칙이 없는 blackhole 태그를 가리키면 코어가 `non existing outTag: block`
        // 경고만 남기고 패킷을 버린다(동작은 하지만 로그가 지저분하다) → 블록 아웃바운드를 보장한다.
        if (blockQuic && !hasBlockOutbound(outbounds)) {
            outbounds.put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        }

        val routing = root.optJSONObject("routing")
            ?: JSONObject().put("domainStrategy", "AsIs").also { root.put("routing", it) }
        val existing = routing.optJSONArray("rules") ?: JSONArray()
        val merged = JSONArray()
        // 규칙은 앞에서부터 먼저 맞는 것이 이기므로 수정 규칙을 맨 앞에 둔다.
        merged.put(buildDnsRule())
        if (blockQuic) merged.put(buildQuicBlockRule())
        for (i in 0 until existing.length()) merged.put(existing.opt(i))
        routing.put("rules", merged)
    }

    /** 이 JSON 이 QUIC 을 나르지 못하는 아웃바운드(flow=vision VLESS·Hysteria2)를 쓰는지. */
    private fun usesVisionOrHysteria(root: JSONObject): Boolean {
        val outbounds = root.optJSONArray("outbounds") ?: return false
        for (i in 0 until outbounds.length()) {
            val o = outbounds.optJSONObject(i) ?: continue
            when (o.optString("protocol")) {
                "hysteria" -> return true
                "vless" -> {
                    val vnext = o.optJSONObject("settings")?.optJSONArray("vnext") ?: continue
                    for (j in 0 until vnext.length()) {
                        val users = vnext.optJSONObject(j)?.optJSONArray("users") ?: continue
                        for (k in 0 until users.length()) {
                            val flow = users.optJSONObject(k)?.optString("flow") ?: ""
                            if (flow.contains("vision")) return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun hasBlockOutbound(outbounds: JSONArray): Boolean {
        for (i in 0 until outbounds.length()) {
            val o = outbounds.optJSONObject(i) ?: continue
            if (o.optString("tag") == "block" && o.optString("protocol") == "blackhole") return true
        }
        return false
    }

    private fun buildLogConfig(filesDir: File?): JSONObject {
        val logCfg = JSONObject().put("loglevel", "info")
        if (filesDir != null) {
            logCfg.put("error", File(filesDir, XRAY_LOG).absolutePath)
            logCfg.put("access", File(filesDir, XRAY_ACCESS_LOG).absolutePath)
        }
        return logCfg
    }

    private fun buildSocksInbound(port: Int): JSONObject {
        return JSONObject()
            .put("tag", "socks-in")
            .put("listen", DEFAULT_SOCKS_HOST)
            .put("port", port)
            .put("protocol", "socks")
            .put(
                "settings",
                JSONObject()
                    .put("auth", "noauth")
                    .put("udp", true)
                    .put("userLevel", 8)
            )
            .put("sniffing", JSONObject().put("enabled", false))
    }

    private fun buildVlessOutbound(parsed: ParsedUri): JSONObject {
        val q = parsed.query
        val network = (q["type"] ?: "tcp").lowercase()
        val security = (q["security"] ?: "none").lowercase()
        val encryption = (q["encryption"] ?: "none").ifEmpty { "none" }
        val flow = (q["flow"] ?: "").trim()

        val user = JSONObject()
            .put("id", parsed.userInfo)
            .put("encryption", encryption)
            .put("level", 8)
        if (flow.isNotEmpty()) {
            user.put("flow", flow)
        }

        val vnextItem = JSONObject()
            .put("address", parsed.host)
            .put("port", parsed.port)
            .put("users", JSONArray().put(user))

        val stream = JSONObject()
            .put("network", network)
            .put("security", security)

        when (security) {
            "reality" -> {
                val pbk = (q["pbk"] ?: "").trim()
                if (pbk.isEmpty()) {
                    throw IllegalArgumentException("VLESS Reality 링크에 publicKey(pbk)가 없습니다.")
                }
                val sni = (q["sni"] ?: "").trim()
                val fp = (q["fp"] ?: "chrome").ifEmpty { "chrome" }
                val sid = (q["sid"] ?: "").trim()
                val spx = (q["spx"] ?: "/").ifEmpty { "/" }
                val reality = JSONObject()
                    .put("fingerprint", fp)
                    .put("publicKey", pbk)
                    .put("shortId", sid)
                    .put("spiderX", spx)
                if (sni.isNotEmpty()) reality.put("serverName", sni)
                stream.put("realitySettings", reality)
            }
            "tls" -> {
                val tls = JSONObject()
                val sni = (q["sni"] ?: q["host"] ?: parsed.host).trim()
                if (sni.isNotEmpty()) tls.put("serverName", sni)
                val fp = (q["fp"] ?: "chrome").trim()
                if (fp.isNotEmpty()) tls.put("fingerprint", fp)
                val alpn = (q["alpn"] ?: "").trim()
                if (alpn.isNotEmpty()) {
                    val arr = JSONArray()
                    alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { arr.put(it) }
                    if (arr.length() > 0) tls.put("alpn", arr)
                }
                val rawPin = q["pinSHA256"] ?: q["pcs"] ?: q["pin"] ?: q["pinsha256"] ?: ""
                val pin = normalizePinSha256(rawPin)
                if (pin.isNotEmpty()) {
                    // 핀이 있으면 코어가 InsecureSkipVerify + 지문 검증으로 처리한다.
                    // (allowInsecure 는 v26.11.9 에서 제거되어 설정 전체를 실패시키므로 절대 넣지 않는다)
                    tls.put("pinnedPeerCertSha256", pin)
                } else if (q["allowInsecure"] == "1" || q["insecure"] == "1" || q["allowinsecure"] == "1") {
                    // 자체 서명 + 핀 없음: 이 코어로는 검증을 통과할 수 없다. 켤 때 핀을 자동 계산한다.
                } else {
                    // 공인 인증서면 시스템 루트로 검증된다.
                }
                stream.put("tlsSettings", tls)
            }
        }

        when (network) {
            "ws" -> {
                val ws = JSONObject().put("path", (q["path"] ?: "/").ifEmpty { "/" })
                val wsHost = (q["host"] ?: "").trim()
                if (wsHost.isNotEmpty()) {
                    ws.put("headers", JSONObject().put("Host", wsHost))
                }
                stream.put("wsSettings", ws)
            }
            "grpc" -> {
                val grpc = JSONObject()
                    .put("serviceName", q["serviceName"] ?: "")
                    .put("multiMode", (q["mode"] ?: "").equals("multi", ignoreCase = true))
                stream.put("grpcSettings", grpc)
            }
            "httpupgrade" -> {
                val hu = JSONObject().put("path", (q["path"] ?: "/").ifEmpty { "/" })
                val huHost = (q["host"] ?: "").trim()
                if (huHost.isNotEmpty()) hu.put("host", huHost)
                stream.put("httpupgradeSettings", hu)
            }
            "xhttp", "splithttp" -> {
                val xh = JSONObject().put("path", (q["path"] ?: "/").ifEmpty { "/" })
                val xhHost = (q["host"] ?: "").trim()
                if (xhHost.isNotEmpty()) xh.put("host", xhHost)
                val mode = (q["mode"] ?: "").trim()
                if (mode.isNotEmpty()) xh.put("mode", mode)
                stream.put(if (network == "xhttp") "xhttpSettings" else "splithttpSettings", xh)
            }
        }

        // 서버로 나가는 TCP 를 호텔 공유기·중국 NAT 가 조용히 끊어버리지 않도록 keepalive 를 조인다.
        // 번들 코어(v26.11.9 · xtls/xray-core 676eaf6) 실측:
        //  · infra/conf/transport_sockopt.go 의 SocketConfig 에는 tcpKeepAliveIdle/tcpKeepAliveInterval(초),
        //    tcpUserTimeout(ms) 만 있고 tcpNoDelay 는 없다(모르는 키는 조용히 무시된다 — 넣지 않는다).
        //  · 기본값은 코어가 쓰는 크롬 값(45초/45초, transport/internet/system_dialer.go)이라
        //    유휴 45초 뒤에야 첫 keepalive 가 나간다 → 유휴 30초·간격 15초로 앞당긴다.
        //  · tcpUserTimeout 120000ms: 회선이 죽었을 때 데이터가 2분 넘게 미확인 상태로 매달리지 않고
        //    소켓이 오류로 끝나 앱이 새 연결을 걸게 한다(무응답 '먹통' 방지).
        //  · `xray run -test` 로 이 JSON 이 v26.11.9 에서 "Configuration OK" 로 통과함을 확인했다.
        stream.put(
            "sockopt",
            JSONObject()
                .put("tcpKeepAliveIdle", 30)
                .put("tcpKeepAliveInterval", 15)
                .put("tcpUserTimeout", 120000)
        )

        return JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(vnextItem)))
            .put("streamSettings", stream)
    }

    private fun buildHysteria2Outbound(parsed: ParsedUri): JSONObject {
        val q = parsed.query
        val sni = (q["sni"] ?: q["peer"] ?: parsed.host).trim()
        val tls = JSONObject()
            .put("serverName", sni)
            .put("alpn", JSONArray().put("h3"))
        val rawPin = q["pinSHA256"] ?: q["pcs"] ?: q["pin"] ?: q["pinsha256"] ?: ""
        val pin = normalizePinSha256(rawPin)
        if (pin.isNotEmpty()) {
            tls.put("pinnedPeerCertSha256", pin)
        }
        // 번들 코어(app/libs/libv2ray.aar → xtls/xray-core commit 676eaf66 · v26.11.9) 검증 결과:
        //  · 아웃바운드 settings(infra/conf/hysteria.go HysteriaClientConfig)는 version/address/port 만 받는다.
        //    여기에 auth 를 넣으면 조용히 무시되어 서버 인증(Hysteria-Auth)이 빈 값으로 나가고
        //    "auth failed code ..." 로 모든 연결이 죽는다. (이전 버전의 실제 고장 원인)
        //  · auth/udpIdleTimeout 은 전송 계층 설정인 streamSettings.hysteriaSettings 가 받는다.
        //    (infra/conf/transport_method.go HysteriaConfig{version, auth, udpIdleTimeout, masquerade})
        val hySettings = JSONObject()
            .put("version", 2)
            .put("auth", parsed.userInfo)
            .put("udpIdleTimeout", 60)

        val stream = JSONObject()
            .put("network", "hysteria")
            .put("security", "tls")
            .put("tlsSettings", tls)
            .put("hysteriaSettings", hySettings)
            // 유일하게 검증된 QUIC 튜닝 경로(streamSettings.finalmask.quicParams).
            //  - keepAlivePeriod: 기본 0(없음)이면 30초 유휴 후 QUIC 연결이 끊겨 다음 요청마다
            //    인증 핸드셰이크를 다시 한다. 10초 유지로 첫 패킷 지연을 줄인다(허용 2~60).
            //  - maxIdleTimeout: 기본 30초 → 60초로 늘려 호텔 와이파이처럼 끊김 잦은 망에서 재연결을 줄인다.
            //  - brutal 혼잡제어(brutalUp/Down)는 서버가 CC-RX 를 되돌려줄 때만 동작하고,
            //    실제 회선 속도를 모르는 상태에서 강제하면 오히려 손실이 커져 켜지 않는다.
            .put(
                "finalmask",
                JSONObject().put(
                    "quicParams",
                    JSONObject()
                        .put("keepAlivePeriod", 10)
                        .put("maxIdleTimeout", 60)
                )
            )

        return JSONObject()
            .put("tag", "proxy")
            .put("protocol", "hysteria")
            .put(
                "settings",
                JSONObject()
                    .put("version", 2)
                    .put("address", parsed.host)
                    .put("port", parsed.port)
            )
            .put("streamSettings", stream)
    }
}
