package com.myinternet.share

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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

    fun getProfiles(ctx: Context): List<XrayProfile> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PROFILES, "[]") ?: "[]"
        val out = ArrayList<XrayProfile>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val uri = o.optString("uri").trim()
                if (id.isEmpty() || uri.isEmpty()) continue
                out.add(
                    XrayProfile(
                        id = id,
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
                current.removeAll { it.uri == parsed.uri }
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

    private fun normalizePinSha256(raw: String): String {
        val parts = raw.split(',')
            .map { part ->
                part.trim()
                    .removePrefix("sha256/")
                    .removePrefix("SHA256/")
                    .removePrefix("SHA256 Fingerprint=")
                    .replace(":", "")
                    .replace(" ", "")
                    .lowercase()
            }
            .filter { it.matches(Regex("^[0-9a-f]{64}$")) }
        return parts.joinToString(",")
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
                val rawPin = parsed.query["pinSHA256"] ?: parsed.query["pcs"] ?: parsed.query["pinsha256"] ?: ""
                val pin = normalizePinSha256(rawPin)
                val insecure = parsed.query["insecure"] == "1" || parsed.query["allowInsecure"] == "1"
                val warning = if (pin.isEmpty() && insecure) {
                    "pinSHA256 인증서 지문이 없어 자체 서명 인증서 검증에 실패할 수 있습니다. VLESS+Reality 또는 최신 오라클 스크립트 링크를 사용하세요."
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

    fun buildXrayConfigJson(rawInput: String, socksPort: Int = DEFAULT_SOCKS_PORT): String {
        val trimmed = rawInput.trim()
        if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            val inbounds = root.optJSONArray("inbounds")
            if (inbounds == null || inbounds.length() == 0) {
                root.put("inbounds", JSONArray().put(buildSocksInbound(socksPort)))
            }
            return root.toString()
        }

        val parsed = parseGenericUri(trimmed)
        val proxyOutbound = when (parsed.scheme) {
            "vless" -> buildVlessOutbound(parsed)
            "hysteria2", "hy2" -> buildHysteria2Outbound(parsed)
            else -> throw IllegalArgumentException("지원하지 않는 프로토콜: ${parsed.scheme}")
        }

        val root = JSONObject()
        root.put("log", JSONObject().put("loglevel", "warning"))
        root.put("inbounds", JSONArray().put(buildSocksInbound(socksPort)))
        root.put(
            "outbounds",
            JSONArray()
                .put(proxyOutbound)
                .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
                .put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        )
        root.put(
            "routing",
            JSONObject()
                // domainStrategy=AsIs: 로컬 DNS 질의를 아예 하지 않고 도메인을 그대로 서버로 넘긴다.
                // (이 앱은 hev 의 mapdns 가 가짜 IP 를 내주고 도메인을 ATYP=3 으로 전달하므로
                //  여기서 UseIP 로 바꾸면 오히려 폰의 느린 로컬 DNS 지연이 끼여들어 느려진다.)
                .put("domainStrategy", "AsIs")
                .put(
                    "rules",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("type", "field")
                                .put("ip", JSONArray().put("127.0.0.0/8").put("::1/128"))
                                .put("outboundTag", "direct")
                        )
                        .put(
                            JSONObject()
                                .put("type", "field")
                                .put("port", "1-65535")
                                .put("outboundTag", "proxy")
                        )
                )
        )
        return root.toString()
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
                val rawPin = q["pinSHA256"] ?: q["pcs"] ?: q["pinsha256"] ?: ""
                val pin = normalizePinSha256(rawPin)
                if (pin.isNotEmpty()) {
                    tls.put("pinnedPeerCertSha256", pin)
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

        return JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(vnextItem)))
            .put("streamSettings", stream)
    }

    private fun buildHysteria2Outbound(parsed: ParsedUri): JSONObject {
        val q = parsed.query
        val sni = (q["sni"] ?: parsed.host).trim()
        val tls = JSONObject()
            .put("serverName", sni)
            .put("alpn", JSONArray().put("h3"))
        val rawPin = q["pinSHA256"] ?: q["pcs"] ?: q["pinsha256"] ?: ""
        val pin = normalizePinSha256(rawPin)
        if (pin.isNotEmpty()) {
            tls.put("pinnedPeerCertSha256", pin)
        }
        // 번들 코어(app/libs/libv2ray.aar → xtls/xray-core v1.260327.1 · commit 676eaf66)의
        // hysteria 클라이언트 설정 스키마는 version/address/port 세 개뿐이다.
        // (infra/conf/hysteria.go 의 HysteriaClientConfig). up/down/bandwidth 같은 대역폭 필드는
        // 이 코어에 존재하지 않아 넣어도 조용히 무시된다 → 넣지 않는다.
        val hySettings = JSONObject()
            .put("version", 2)
            .put("auth", parsed.userInfo)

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
