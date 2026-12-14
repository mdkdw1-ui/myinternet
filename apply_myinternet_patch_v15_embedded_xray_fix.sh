#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

ROOT="/data/data/com.termux/files/home/myinternet"
if [ -d "$(pwd)/app/src/main" ]; then
  ROOT="$(pwd)"
fi
echo "Applying MyInternet patches to: $ROOT"
cd "$ROOT"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/UpstreamProxyManager.kt")"
cat <<'EOF_MYINTERNET_FILE_0' > "app/src/main/java/com/myinternet/share/UpstreamProxyManager.kt"
package com.myinternet.share

import android.content.Context
import java.io.DataInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

object UpstreamProxyManager {
    private const val PREFS = "upstream_proxy_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"

    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 10808

    private val KNOWN_PROXY_PACKAGES = arrayOf(
        "com.v2ray.ang",
        "com.v2ray.actinium",
        "moe.nb4a",
        "io.nekohasekai.sfa",
        "app.hiddify.com",
        "com.github.kr328.clash",
        "com.metacubed.clash.meta",
        "com.matsuri.android",
        "com.kitsunebi.kitsunebi4android",
        "org.shadowsocks.android",
        "com.github.shadowsocks",
        "com.termux"
    )

    private val LAUNCHABLE_PROXY_APPS = arrayOf(
        "v2rayNG" to "com.v2ray.ang",
        "v2rayNG (Actinium)" to "com.v2ray.actinium",
        "NekoBox" to "moe.nb4a",
        "sing-box" to "io.nekohasekai.sfa",
        "Hiddify" to "app.hiddify.com",
        "Clash Meta" to "com.metacubed.clash.meta"
    )

    fun findInstalledProxyApps(ctx: Context): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val pm = ctx.packageManager
        for ((label, pkg) in LAUNCHABLE_PROXY_APPS) {
            try {
                if (pm.getLaunchIntentForPackage(pkg) != null) {
                    out.add(label to pkg)
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getHost(ctx: Context): String {
        val h = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HOST, DEFAULT_HOST)?.trim()
        return if (h.isNullOrEmpty()) DEFAULT_HOST else h
    }

    fun getPort(ctx: Context): Int {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_PORT, DEFAULT_PORT)
        return if (p in 1..65535) p else DEFAULT_PORT
    }

    fun getEndpointText(ctx: Context): String = "${getHost(ctx)}:${getPort(ctx)}"

    fun setEndpoint(ctx: Context, raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        var host = text
        var port = getPort(ctx)
        val colon = text.lastIndexOf(':')
        if (colon > 0 && colon < text.length - 1 && !text.endsWith(']')) {
            val hPart = text.substring(0, colon).trim()
            val pPart = text.substring(colon + 1).trim().toIntOrNull() ?: return false
            if (hPart.isEmpty() || pPart !in 1..65535) return false
            host = hPart
            port = pPart
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOST, host)
            .putInt(KEY_PORT, port)
            .apply()
        return true
    }

    fun summaryText(ctx: Context): String {
        return if (isEnabled(ctx)) "ON (${getHost(ctx)}:${getPort(ctx)})" else "OFF"
    }

    private fun findListeningUidsForPort(port: Int): Set<Int> {
        val out = HashSet<Int>()
        val targetHex = String.format("%04X", port)
        for (path in arrayOf("/proc/net/tcp", "/proc/net/tcp6")) {
            try {
                val f = File(path)
                if (!f.canRead()) continue
                f.forEachLine { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 8 && cols[3] == "0A") {
                        val localAddr = cols[1]
                        val colon = localAddr.lastIndexOf(':')
                        if (colon > 0 && localAddr.substring(colon + 1).equals(targetHex, ignoreCase = true)) {
                            cols[7].toIntOrNull()?.let { if (it > 0) out.add(it) }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun getBypassPackages(ctx: Context): Set<String> {
        val out = LinkedHashSet<String>()
        val pm = ctx.packageManager
        for (pkg in KNOWN_PROXY_PACKAGES) {
            if (pkg == ctx.packageName) continue
            try {
                pm.getPackageInfo(pkg, 0)
                out.add(pkg)
            } catch (_: Throwable) {}
        }
        val uids = findListeningUidsForPort(getPort(ctx))
        for (uid in uids) {
            try {
                val pkgs = pm.getPackagesForUid(uid) ?: continue
                for (p in pkgs) {
                    if (p != ctx.packageName) out.add(p)
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun testConnection(host: String, port: Int): String {
        var s: Socket? = null
        return try {
            val sock = Socket()
            sock.connect(InetSocketAddress(host, port), 2500)
            sock.soTimeout = 2500
            s = sock
            val o = sock.getOutputStream()
            val i = DataInputStream(sock.getInputStream())
            o.write(byteArrayOf(5, 1, 0))
            o.flush()
            val ver = i.readUnsignedByte()
            val method = i.readUnsignedByte()
            if (ver == 5 && method == 0) {
                "연결 성공 ($host:$port) · SOCKS5 응답 정상"
            } else {
                "응답 오류 (ver=$ver method=$method) · 인증 없는 SOCKS5가 필요합니다"
            }
        } catch (t: Throwable) {
            "연결 실패 ($host:$port): ${t.message ?: t.javaClass.simpleName}\n※ v2rayNG / NekoBox / sing-box가 실행 중인지 확인하세요."
        } finally {
            try { s?.close() } catch (_: Throwable) {}
        }
    }
}
EOF_MYINTERNET_FILE_0
echo "Updated: app/src/main/java/com/myinternet/share/UpstreamProxyManager.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/EmbeddedXrayManager.kt")"
cat <<'EOF_MYINTERNET_FILE_1' > "app/src/main/java/com/myinternet/share/EmbeddedXrayManager.kt"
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
        val hySettings = JSONObject()
            .put("version", 2)
            .put("auth", parsed.userInfo)

        val stream = JSONObject()
            .put("network", "hysteria")
            .put("security", "tls")
            .put("tlsSettings", tls)
            .put("hysteriaSettings", hySettings)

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
EOF_MYINTERNET_FILE_1
echo "Updated: app/src/main/java/com/myinternet/share/EmbeddedXrayManager.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/XrayService.kt")"
cat <<'EOF_MYINTERNET_FILE_2' > "app/src/main/java/com/myinternet/share/XrayService.kt"
package com.myinternet.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

class XrayService : Service() {
    @Volatile private var controller: Any? = null
    @Volatile private var coreThread: Thread? = null
    @Volatile private var stopRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            stopCore()
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        val profileId = intent?.getStringExtra("profileId")
        val profile = if (!profileId.isNullOrEmpty()) {
            EmbeddedXrayManager.getProfiles(this).firstOrNull { it.id == profileId }
                ?: EmbeddedXrayManager.getActiveProfile(this)
        } else {
            EmbeddedXrayManager.getActiveProfile(this)
        }

        if (profile == null) {
            lastError = "저장된 VLESS 또는 Hysteria2 프로필이 없습니다."
            AppLog.e("xray", lastError)
            stopSelf()
            return START_NOT_STICKY
        }

        promoteForeground("내장 우회 시작 중 (${profile.name})")
        startCore(profile)
        return START_STICKY
    }

    private fun promoteForeground(statusText: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel("xray", "MyInternet 내장 우회", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val n = Notification.Builder(this, "xray")
                .setContentTitle("MyInternet 내장 중국 우회")
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(4, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(4, n)
            }
        } catch (t: Throwable) {
            AppLog.e("xray", "promoteForeground 실패", t)
        }
    }

    private fun startCore(profile: EmbeddedXrayManager.XrayProfile) {
        stopCore(disableUpstream = false)
        stopRequested = false
        starting = true
        running = false
        lastError = ""
        activeProfileName = profile.name

        val configJson = try {
            EmbeddedXrayManager.buildXrayConfigJson(profile.uri, EmbeddedXrayManager.DEFAULT_SOCKS_PORT)
        } catch (t: Throwable) {
            lastError = t.message ?: "설정 JSON 생성 실패"
            AppLog.e("xray", "설정 생성 실패", t)
            starting = false
            stopSelf()
            return
        }

        coreThread = thread(isDaemon = true, name = "xray-core") {
            try {
                val libCls = Class.forName("libv2ray.Libv2ray")
                val handlerCls = Class.forName("libv2ray.CoreCallbackHandler")

                // initCoreEnv(envPath, key) - 시그니처가 버전별로 달라도 안전하게 호출
                for (m in libCls.methods) {
                    if (m.name == "initCoreEnv") {
                        when (m.parameterTypes.size) {
                            2 -> m.invoke(null, filesDir.absolutePath, "")
                            1 -> m.invoke(null, filesDir.absolutePath)
                        }
                        break
                    }
                }

                val callbackProxy = Proxy.newProxyInstance(
                    handlerCls.classLoader,
                    arrayOf(handlerCls)
                ) { _, method, args ->
                    if (method.name == "onEmitStatus" && args != null && args.size >= 2) {
                        val msg = args[1]?.toString()
                        if (!msg.isNullOrBlank()) {
                            AppLog.i("xray", "core: $msg")
                        }
                    }
                    when (method.returnType) {
                        java.lang.Long.TYPE -> java.lang.Long.valueOf(0L)
                        java.lang.Integer.TYPE -> java.lang.Integer.valueOf(0)
                        java.lang.Boolean.TYPE -> java.lang.Boolean.FALSE
                        else -> null
                    }
                }

                val newCtrlMethod = libCls.methods.firstOrNull {
                    it.name == "newCoreController" && it.parameterTypes.size == 1
                } ?: throw IllegalStateException("Libv2ray.newCoreController 메서드를 찾을 수 없습니다.")

                val ctrl = newCtrlMethod.invoke(null, callbackProxy)
                    ?: throw IllegalStateException("CoreController 생성 실패")
                controller = ctrl

                val startLoop2 = ctrl.javaClass.methods.firstOrNull {
                    it.name == "startLoop" && it.parameterTypes.size == 2
                }
                val startLoop1 = ctrl.javaClass.methods.firstOrNull {
                    it.name == "startLoop" && it.parameterTypes.size == 1
                }

                if (startLoop2 != null) {
                    val p1Type = startLoop2.parameterTypes[1]
                    val zeroArg: Any = if (p1Type == java.lang.Long.TYPE) {
                        java.lang.Long.valueOf(0L)
                    } else {
                        java.lang.Integer.valueOf(0)
                    }
                    startLoop2.invoke(ctrl, configJson, zeroArg)
                } else if (startLoop1 != null) {
                    startLoop1.invoke(ctrl, configJson)
                } else {
                    throw IllegalStateException("CoreController.startLoop 메서드를 찾을 수 없습니다.")
                }

                val ready = waitForSocksPort(EmbeddedXrayManager.DEFAULT_SOCKS_HOST, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, 4000)
                if (stopRequested) return@thread

                if (!ready) {
                    lastError = "내장 코어 로컬 SOCKS5(10808) 포트가 열리지 않았습니다."
                    AppLog.e("xray", lastError)
                    starting = false
                    running = false
                    stopCore(disableUpstream = false)
                    stopSelf()
                    return@thread
                }

                socksPort = EmbeddedXrayManager.DEFAULT_SOCKS_PORT
                UpstreamProxyManager.setEndpoint(
                    this,
                    "${EmbeddedXrayManager.DEFAULT_SOCKS_HOST}:${EmbeddedXrayManager.DEFAULT_SOCKS_PORT}"
                )
                UpstreamProxyManager.setEnabled(this, true)
                ServerService.serverInstance?.clearDnsCache()
                BraveVPNService.localSocksInstance?.clearDnsCache()

                running = true
                starting = false
                lastError = ""
                promoteForeground("${profile.name} 실행 중 (127.0.0.1:$socksPort)")
                if (BraveVPNService.running) {
                    try {
                        startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                    } catch (_: Throwable) {}
                }
                AppLog.i("xray", "내장 코어 시작 완료: ${profile.summary}")
            } catch (t: Throwable) {
                val root = if (t is InvocationTargetException) t.targetException ?: t else t
                val msg = when (root) {
                    is ClassNotFoundException -> "libv2ray.aar 라이브러리가 빌드에 포함되지 않았습니다."
                    else -> root.message ?: root.javaClass.simpleName
                }
                if (!stopRequested) {
                    lastError = msg
                    AppLog.e("xray", "내장 코어 실행 실패: $msg", root)
                }
                running = false
                starting = false
                controller = null
                stopSelf()
            }
        }
    }

    private fun waitForSocksPort(host: String, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!stopRequested && System.currentTimeMillis() < deadline) {
            var s: Socket? = null
            try {
                s = Socket()
                s.connect(InetSocketAddress(host, port), 250)
                return true
            } catch (_: Throwable) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { return false }
            } finally {
                try { s?.close() } catch (_: Throwable) {}
            }
        }
        return false
    }

    private fun stopCore(disableUpstream: Boolean = true) {
        stopRequested = true
        running = false
        starting = false
        val c = controller
        controller = null
        if (c != null) {
            try {
                c.javaClass.methods.firstOrNull { it.name == "stopLoop" && it.parameterTypes.isEmpty() }?.invoke(c)
            } catch (t: Throwable) {
                AppLog.e("xray", "stopLoop 오류", t)
            }
        }
        coreThread?.interrupt()
        coreThread = null

        if (disableUpstream &&
            UpstreamProxyManager.getHost(this) == EmbeddedXrayManager.DEFAULT_SOCKS_HOST &&
            UpstreamProxyManager.getPort(this) == socksPort
        ) {
            UpstreamProxyManager.setEnabled(this, false)
            ServerService.serverInstance?.clearDnsCache()
            BraveVPNService.localSocksInstance?.clearDnsCache()
            if (BraveVPNService.running) {
                try {
                    startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onDestroy() {
        stopCore()
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        @Volatile var starting = false
        @Volatile var lastError = ""
        @Volatile var activeProfileName = ""
        @Volatile var socksPort = EmbeddedXrayManager.DEFAULT_SOCKS_PORT
    }
}
EOF_MYINTERNET_FILE_2
echo "Updated: app/src/main/java/com/myinternet/share/XrayService.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/FirewallManager.kt")"
cat <<'EOF_MYINTERNET_FILE_3' > "app/src/main/java/com/myinternet/share/FirewallManager.kt"
package com.myinternet.share

import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Process
import java.util.concurrent.ConcurrentHashMap

object FirewallManager {
    private const val PREFS = "firewall_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MODE = "mode"
    private const val KEY_BLOCKED = "blocked_apps"
    private const val KEY_ALLOWED = "allowed_apps"
    private const val KEY_BG_EXEMPT = "bg_exempt_apps"
    private const val KEY_APPLY_WG = "apply_wg"

    @Volatile var version: Long = 0L
        private set

    enum class Mode {
        FOREGROUND_ONLY, // 실행 중(화면 ON + 포그라운드 앱)만 허용, 백그라운드·화면 OFF 시 차단
        BLACKLIST,       // 선택 앱 항상 차단
        WHITELIST        // 선택 앱만 항상 허용
    }

    private class RuleSnapshot(
        val version: Long,
        val enabled: Boolean,
        val mode: Mode,
        val blockedPkgs: Set<String>,
        val allowedPkgs: Set<String>,
        val exemptPkgs: Set<String>
    )

    @Volatile private var cachedSnapshot: RuleSnapshot? = null
    private val uidMatchCache = ConcurrentHashMap<Int, Boolean>()

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        invalidateCache()
    }

    fun isApplyToWireGuard(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_APPLY_WG, true)

    fun setApplyToWireGuard(ctx: Context, apply: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_APPLY_WG, apply).apply()
    }

    fun getMode(ctx: Context): Mode {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, Mode.FOREGROUND_ONLY.name)
        return when (raw) {
            Mode.BLACKLIST.name -> Mode.BLACKLIST
            Mode.WHITELIST.name -> Mode.WHITELIST
            else -> Mode.FOREGROUND_ONLY
        }
    }

    fun setMode(ctx: Context, mode: Mode) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.name).apply()
        invalidateCache()
    }

    fun getBlockedApps(ctx: Context): Set<String> {
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_BLOCKED, emptySet()) ?: emptySet()
        return HashSet(set)
    }

    fun getAllowedApps(ctx: Context): Set<String> {
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_ALLOWED, emptySet()) ?: emptySet()
        return HashSet(set)
    }

    fun getBgExemptApps(ctx: Context): Set<String> {
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_BG_EXEMPT, emptySet()) ?: emptySet()
        return HashSet(set)
    }

    private fun keyForMode(mode: Mode): String = when (mode) {
        Mode.FOREGROUND_ONLY -> KEY_BG_EXEMPT
        Mode.BLACKLIST -> KEY_BLOCKED
        Mode.WHITELIST -> KEY_ALLOWED
    }

    fun getSelectedApps(ctx: Context): Set<String> = when (getMode(ctx)) {
        Mode.FOREGROUND_ONLY -> getBgExemptApps(ctx)
        Mode.BLACKLIST -> getBlockedApps(ctx)
        Mode.WHITELIST -> getAllowedApps(ctx)
    }

    fun setAppSelected(ctx: Context, packageName: String, selected: Boolean) {
        if (packageName == ctx.packageName) return
        val key = keyForMode(getMode(ctx))
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
        if (selected) updated.add(packageName) else updated.remove(packageName)
        prefs.edit().putStringSet(key, updated).apply()
        invalidateCache()
    }

    fun setAppsSelected(ctx: Context, packages: Collection<String>, selected: Boolean) {
        val key = keyForMode(getMode(ctx))
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
        for (pkg in packages) {
            if (pkg == ctx.packageName) continue
            if (selected) updated.add(pkg) else updated.remove(pkg)
        }
        prefs.edit().putStringSet(key, updated).apply()
        invalidateCache()
    }

    fun clearCurrentModeApps(ctx: Context) {
        val key = keyForMode(getMode(ctx))
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(key, emptySet()).apply()
        invalidateCache()
    }

    private fun invalidateCache() {
        version++
        uidMatchCache.clear()
        cachedSnapshot = null
    }

    private fun getSnapshot(ctx: Context): RuleSnapshot {
        val ver = version
        val existing = cachedSnapshot
        if (existing != null && existing.version == ver) return existing
        val snap = RuleSnapshot(
            version = ver,
            enabled = isEnabled(ctx),
            mode = getMode(ctx),
            blockedPkgs = getBlockedApps(ctx),
            allowedPkgs = getAllowedApps(ctx),
            exemptPkgs = getBgExemptApps(ctx)
        )
        cachedSnapshot = snap
        uidMatchCache.clear()
        return snap
    }

    fun isUidBlockedDynamic(ctx: Context, uid: Int): Boolean {
        if (uid <= 0 || uid == Process.myUid()) return false
        val snap = getSnapshot(ctx)
        if (!snap.enabled) return false

        return when (snap.mode) {
            Mode.BLACKLIST -> {
                uidMatchCache.getOrPut(uid) {
                    val pkgs = try { ctx.packageManager.getPackagesForUid(uid) } catch (_: Throwable) { null }
                    !pkgs.isNullOrEmpty() && pkgs.any { snap.blockedPkgs.contains(it) }
                }
            }
            Mode.WHITELIST -> {
                uidMatchCache.getOrPut(uid) {
                    val pkgs = try { ctx.packageManager.getPackagesForUid(uid) } catch (_: Throwable) { null }
                    pkgs.isNullOrEmpty() || pkgs.none { snap.allowedPkgs.contains(it) }
                }
            }
            Mode.FOREGROUND_ONLY -> {
                if (uid < Process.FIRST_APPLICATION_UID) return false
                val isExempt = uidMatchCache.getOrPut(uid) {
                    val pkgs = try { ctx.packageManager.getPackagesForUid(uid) } catch (_: Throwable) { null }
                    !pkgs.isNullOrEmpty() && pkgs.any { snap.exemptPkgs.contains(it) }
                }
                if (isExempt) return false
                !ForegroundAppTracker.isUidAllowedNow(ctx, uid)
            }
        }
    }

    fun summaryText(ctx: Context): String {
        if (!isEnabled(ctx)) return "방화벽 꺼짐 · 모든 앱 허용"
        return when (getMode(ctx)) {
            Mode.FOREGROUND_ONLY -> {
                val perm = if (ForegroundAppTracker.hasUsageAccess(ctx)) "" else " · 사용정보 권한 필요"
                "백그라운드 차단 (실행 중만 허용) · 예외 ${getBgExemptApps(ctx).size}개$perm"
            }
            Mode.BLACKLIST -> "항상 차단 모드 · ${getBlockedApps(ctx).size}개 앱 차단"
            Mode.WHITELIST -> "항상 허용 모드 · ${getAllowedApps(ctx).size}개 앱만 허용"
        }
    }

    private fun isPackageInstalled(ctx: Context, pkg: String): Boolean {
        return try {
            ctx.packageManager.getApplicationInfo(pkg, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 정적 VpnService.Builder 방화벽 정책 적용 (핫스팟 클라이언트 모드에서 BLACKLIST/WHITELIST 용도).
     */
    fun applyToVpnBuilder(ctx: Context, builder: VpnService.Builder) {
        if (!isEnabled(ctx) || getMode(ctx) == Mode.FOREGROUND_ONLY) {
            builder.addDisallowedApplication(ctx.packageName)
            return
        }

        when (getMode(ctx)) {
            Mode.BLACKLIST -> {
                builder.addDisallowedApplication(ctx.packageName)
                var count = 0
                for (pkg in getBlockedApps(ctx)) {
                    if (pkg == ctx.packageName) continue
                    try {
                        builder.addDisallowedApplication(pkg)
                        count++
                    } catch (_: PackageManager.NameNotFoundException) {
                    } catch (t: Throwable) {
                        AppLog.e("fw", "차단 앱 추가 실패: $pkg", t)
                    }
                }
                AppLog.i("fw", "방화벽[항상 차단] 적용: $count 개 앱 차단")
            }

            Mode.WHITELIST -> {
                val allowed = getAllowedApps(ctx).filter { it != ctx.packageName }
                var count = 0
                for (pkg in allowed) {
                    try {
                        builder.addAllowedApplication(pkg)
                        count++
                    } catch (_: PackageManager.NameNotFoundException) {
                    } catch (t: Throwable) {
                        AppLog.e("fw", "허용 앱 추가 실패: $pkg", t)
                    }
                }
                if (count == 0) {
                    try {
                        builder.addDisallowedApplication(ctx.packageName)
                        val installed = ctx.packageManager.getInstalledApplications(0)
                        for (app in installed) {
                            if (app.packageName == ctx.packageName) continue
                            try {
                                builder.addDisallowedApplication(app.packageName)
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                    AppLog.i("fw", "방화벽[항상 허용] 적용: 허용 앱 0개 → 전체 차단")
                } else {
                    AppLog.i("fw", "방화벽[항상 허용] 적용: $count 개 앱만 허용")
                }
            }

            Mode.FOREGROUND_ONLY -> {
                builder.addDisallowedApplication(ctx.packageName)
            }
        }
    }

    /**
     * WireGuard [Interface] 설정에 ExcludedApplications / IncludedApplications 주입.
     */
    fun applyToWireGuardConfig(ctx: Context, rawConf: String): String {
        if (!isEnabled(ctx) || !isApplyToWireGuard(ctx)) return rawConf
        val mode = getMode(ctx)
        if (mode == Mode.FOREGROUND_ONLY) return rawConf

        val lines = rawConf.lines()
        val out = StringBuilder()
        var inInterface = false
        var injected = false

        val ruleLine: String? = when (mode) {
            Mode.BLACKLIST -> {
                val blocked = getBlockedApps(ctx)
                    .filter { it != ctx.packageName && isPackageInstalled(ctx, it) }
                if (blocked.isEmpty()) null
                else "ExcludedApplications = ${blocked.joinToString(", ")}"
            }
            Mode.WHITELIST -> {
                val allowed = (getAllowedApps(ctx).filter { isPackageInstalled(ctx, it) } + ctx.packageName)
                    .distinct()
                "IncludedApplications = ${allowed.joinToString(", ")}"
            }
            Mode.FOREGROUND_ONLY -> null
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (inInterface && !injected && ruleLine != null) {
                    out.append(ruleLine).append('\n')
                    injected = true
                }
                inInterface = trimmed.equals("[Interface]", ignoreCase = true)
                out.append(line).append('\n')
                continue
            }
            if (inInterface) {
                val lower = trimmed.lowercase()
                if (lower.startsWith("excludedapplications") || lower.startsWith("includedapplications")) {
                    continue
                }
            }
            out.append(line).append('\n')
        }
        if (inInterface && !injected && ruleLine != null) {
            out.append(ruleLine).append('\n')
        }
        return out.toString()
    }
}
EOF_MYINTERNET_FILE_3
echo "Updated: app/src/main/java/com/myinternet/share/FirewallManager.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/ForegroundAppTracker.kt")"
cat <<'EOF_MYINTERNET_FILE_4' > "app/src/main/java/com/myinternet/share/ForegroundAppTracker.kt"
package com.myinternet.share

import android.app.Activity
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import java.util.concurrent.ConcurrentHashMap

object ForegroundAppTracker {
    @Volatile var isScreenActive: Boolean = true
        private set
    @Volatile var currentForegroundPkg: String? = null
        private set
    @Volatile var currentForegroundUid: Int = -1
        private set
    @Volatile private var hasUsageAccessCached: Boolean = false
    @Volatile private var lastPollAt: Long = 0L
    @Volatile private var lastEventTs: Long = 0L
    @Volatile private var receiverRegistered = false

    private val pkgUidCache = ConcurrentHashMap<String, Int>()
    private val pollLock = Any()

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            refreshScreenState(context)
        }
    }

    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        refreshScreenState(appCtx)
        hasUsageAccessCached = hasUsageAccess(appCtx)
        if (!receiverRegistered) {
            synchronized(this) {
                if (!receiverRegistered) {
                    val filter = IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_USER_PRESENT)
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            appCtx.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                        } else {
                            appCtx.registerReceiver(screenReceiver, filter)
                        }
                        receiverRegistered = true
                    } catch (_: Throwable) {}
                }
            }
        }
        lastEventTs = 0L
        lastPollAt = 0L
        tick(appCtx, force = true)
    }

    fun stop(ctx: Context) {
        if (receiverRegistered) {
            synchronized(this) {
                if (receiverRegistered) {
                    try {
                        ctx.applicationContext.unregisterReceiver(screenReceiver)
                    } catch (_: Throwable) {}
                    receiverRegistered = false
                }
            }
        }
    }

    fun refreshScreenState(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            isScreenActive = pm.isInteractive && !km.isKeyguardLocked
        } catch (_: Throwable) {}
    }

    fun hasUsageAccess(ctx: Context): Boolean {
        return try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    ctx.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    ctx.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    fun openUsageAccessSettings(activity: Activity) {
        try {
            val i = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                data = Uri.parse("package:" + activity.packageName)
            }
            activity.startActivity(i)
        } catch (_: Throwable) {
            try {
                activity.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Throwable) {}
        }
    }

    fun isBatteryOptimizationIgnored(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (_: Throwable) {
            true
        }
    }

    fun openBatteryOptimizationSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:" + activity.packageName)
            }
            activity.startActivity(i)
        } catch (_: Throwable) {
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {}
        }
    }

    fun tick(ctx: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPollAt < 250L) return
        synchronized(pollLock) {
            val nowLocked = System.currentTimeMillis()
            if (!force && nowLocked - lastPollAt < 250L) return
            lastPollAt = nowLocked

            refreshScreenState(ctx)
            val granted = hasUsageAccess(ctx)
            hasUsageAccessCached = granted
            if (!granted || !isScreenActive) return

            try {
                val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
                val begin = if (lastEventTs > 0L) {
                    (lastEventTs - 2000L).coerceAtLeast(nowLocked - 600_000L)
                } else {
                    nowLocked - 600_000L
                }
                val events = usm.queryEvents(begin, nowLocked)
                val ev = UsageEvents.Event()
                var latestPkg: String? = null
                var latestTs = lastEventTs

                while (events.hasNextEvent()) {
                    events.getNextEvent(ev)
                    val isFg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                    } else {
                        @Suppress("DEPRECATION")
                        ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                    }
                    if (isFg && ev.timeStamp >= latestTs) {
                        val pkg = ev.packageName ?: continue
                        if (pkg == "com.android.systemui") continue
                        latestPkg = pkg
                        latestTs = ev.timeStamp
                    }
                }

                if (latestPkg == null && currentForegroundPkg == null) {
                    val stats = usm.queryUsageStats(
                        UsageStatsManager.INTERVAL_DAILY,
                        nowLocked - 86_400_000L,
                        nowLocked
                    )
                    val recent = stats
                        ?.filter { it.packageName != null && it.packageName != "com.android.systemui" }
                        ?.maxByOrNull { it.lastTimeUsed }
                    if (recent != null && recent.lastTimeUsed > 0L) {
                        latestPkg = recent.packageName
                        latestTs = recent.lastTimeUsed
                    }
                }

                if (latestPkg != null) {
                    lastEventTs = latestTs
                    if (latestPkg != currentForegroundPkg) {
                        currentForegroundPkg = latestPkg
                        currentForegroundUid = resolvePkgUid(ctx, latestPkg)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun resolvePkgUid(ctx: Context, pkg: String): Int {
        pkgUidCache[pkg]?.let { return it }
        return try {
            val uid = ctx.packageManager.getApplicationInfo(pkg, 0).uid
            if (uid > 0) pkgUidCache[pkg] = uid
            uid
        } catch (_: Throwable) {
            -1
        }
    }

    fun isUidAllowedNow(ctx: Context, uid: Int): Boolean {
        tick(ctx)
        if (!isScreenActive) return false
        if (!hasUsageAccessCached) return true
        val fgUid = currentForegroundUid
        if (fgUid <= 0) return true
        return uid == fgUid
    }
}
EOF_MYINTERNET_FILE_4
echo "Updated: app/src/main/java/com/myinternet/share/ForegroundAppTracker.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/TunFirewallBridge.kt")"
cat <<'EOF_MYINTERNET_FILE_5' > "app/src/main/java/com/myinternet/share/TunFirewallBridge.kt"
package com.myinternet.share

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

object LocalDnsMap {
    private const val BASE_NET = 0x64400000 // 100.64.0.0/10
    private val seq = AtomicInteger(1)
    private val domainToIp = ConcurrentHashMap<String, Int>()
    private val ipToDomain = ConcurrentHashMap<Int, String>()

    fun reset() {
        domainToIp.clear()
        ipToDomain.clear()
        seq.set(1)
    }

    fun getOrAllocIp(domain: String): ByteArray {
        val d = domain.trim().lowercase().trimEnd('.')
        var ipInt = domainToIp[d]
        if (ipInt == null) {
            synchronized(this) {
                ipInt = domainToIp[d]
                if (ipInt == null) {
                    if (ipToDomain.size > 100_000) reset()
                    val n = ((seq.getAndIncrement() and 0x000FFFFF) shl 1) or 1
                    val candidate = BASE_NET or n
                    domainToIp[d] = candidate
                    ipToDomain[candidate] = d
                    ipInt = candidate
                }
            }
        }
        val v = ipInt!!
        return byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte()
        )
    }

    fun resolveDomain(ipHost: String): String? {
        val parts = ipHost.split('.')
        if (parts.size != 4) return null
        val b0 = parts[0].toIntOrNull() ?: return null
        val b1 = parts[1].toIntOrNull() ?: return null
        val b2 = parts[2].toIntOrNull() ?: return null
        val b3 = parts[3].toIntOrNull() ?: return null
        if (b0 !in 0..255 || b1 !in 0..255 || b2 !in 0..255 || b3 !in 0..255) return null
        val ipInt = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        return ipToDomain[ipInt]
    }

    fun resolveDomainBytes(a: ByteArray): String? {
        if (a.size != 4) return null
        val ipInt = ((a[0].toInt() and 0xFF) shl 24) or
            ((a[1].toInt() and 0xFF) shl 16) or
            ((a[2].toInt() and 0xFF) shl 8) or
            (a[3].toInt() and 0xFF)
        return ipToDomain[ipInt]
    }

    fun findIpBytes(domain: String): ByteArray? {
        val d = domain.trim().lowercase().trimEnd('.')
        val v = domainToIp[d] ?: return null
        return byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte()
        )
    }

    fun size(): Int = ipToDomain.size
}

class TunFirewallBridge(
    private val ctx: Context,
    private val tunFd: ParcelFileDescriptor,
    private val useLocalDnsMap: Boolean = false
) {
    private data class FlowKey(val proto: Int, val srcPort: Int, val dstIp: Int, val dstPort: Int)
    private data class FlowEntry(val uid: Int, val resolvedAt: Long)

    private val pfdBridge: ParcelFileDescriptor
    private val pfdHev: ParcelFileDescriptor
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val tunWriteLock = Any()

    @Volatile private var running = true
    private val flowUidCache = ConcurrentHashMap<FlowKey, FlowEntry>()

    val upPackets = AtomicLong(0)
    val downPackets = AtomicLong(0)
    val blockedPackets = AtomicLong(0)
    val writeDrops = AtomicLong(0)
    @Volatile var lastUpAt: Long = 0L
        private set
    @Volatile var lastDownAt: Long = 0L
        private set

    private var upThread: Thread? = null
    private var downThread: Thread? = null
    private val dnsTrace = ArrayDeque<String>()

    val hevFd: Int
        get() = pfdHev.fd

    init {
        val fd0 = FileDescriptor()
        val fd1 = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM, 0, fd0, fd1)
        pfdBridge = ParcelFileDescriptor.dup(fd0)
        pfdHev = ParcelFileDescriptor.dup(fd1)
        try { Os.close(fd0) } catch (_: Throwable) {}
        try { Os.close(fd1) } catch (_: Throwable) {}
    }

    fun isAlive(): Boolean {
        if (!running) return false
        val u = upThread
        val d = downThread
        return u != null && u.isAlive && d != null && d.isAlive
    }

    fun diagSummary(): String {
        val now = System.currentTimeMillis()
        val upAgo = if (lastUpAt > 0) "${now - lastUpAt}ms" else "never"
        val downAgo = if (lastDownAt > 0) "${now - lastDownAt}ms" else "never"
        return "alive=${isAlive()} upThread=${upThread?.isAlive == true} downThread=${downThread?.isAlive == true} " +
            "up=${upPackets.get()} down=${downPackets.get()} blocked=${blockedPackets.get()} drop=${writeDrops.get()} " +
            "lastUp=$upAgo lastDown=$downAgo cache=${flowUidCache.size}"
    }

    fun recentDnsTrace(): String {
        synchronized(dnsTrace) {
            return if (dnsTrace.isEmpty()) "(DNS 패킷 없음)" else dnsTrace.joinToString("\n")
        }
    }

    private fun traceDnsIfMatch(dir: String, buf: ByteArray, len: Int, blocked: Boolean = false) {
        try {
            if (len < 24) return
            val ver = (buf[0].toInt() ushr 4) and 0xF
            if (ver != 4) return
            val ihl = (buf[0].toInt() and 0xF) * 4
            if (ihl < 20 || len < ihl + 4) return
            val proto = buf[9].toInt() and 0xFF
            if (proto != OsConstants.IPPROTO_UDP && proto != OsConstants.IPPROTO_TCP) return
            val sport = ((buf[ihl].toInt() and 0xFF) shl 8) or (buf[ihl + 1].toInt() and 0xFF)
            val dport = ((buf[ihl + 2].toInt() and 0xFF) shl 8) or (buf[ihl + 3].toInt() and 0xFF)
            if (sport != 53 && dport != 53 && sport != 853 && dport != 853) return

            val srcIp = "${buf[12].toInt() and 255}.${buf[13].toInt() and 255}.${buf[14].toInt() and 255}.${buf[15].toInt() and 255}"
            val dstIp = "${buf[16].toInt() and 255}.${buf[17].toInt() and 255}.${buf[18].toInt() and 255}.${buf[19].toInt() and 255}"
            val pName = if (proto == OsConstants.IPPROTO_UDP) "UDP" else "TCP"
            var extra = ""
            if (proto == OsConstants.IPPROTO_UDP && (sport == 53 || dport == 53) && len >= ihl + 8 + 12) {
                val dnsOff = ihl + 8
                val qdCount = ((buf[dnsOff + 4].toInt() and 255) shl 8) or (buf[dnsOff + 5].toInt() and 255)
                val anCount = ((buf[dnsOff + 6].toInt() and 255) shl 8) or (buf[dnsOff + 7].toInt() and 255)
                val rcode = buf[dnsOff + 3].toInt() and 0x0F
                var pos = dnsOff + 12
                val qname = StringBuilder()
                while (pos < len && qname.length < 120) {
                    val l = buf[pos++].toInt() and 255
                    if (l == 0) break
                    if ((l and 0xC0) != 0 || pos + l > len) {
                        pos = len
                        break
                    }
                    if (qname.isNotEmpty()) qname.append('.')
                    for (k in 0 until l) {
                        val ch = (buf[pos + k].toInt() and 255)
                        qname.append(if (ch in 33..126) ch.toChar() else '?')
                    }
                    pos += l
                }
                val qtype = if (qdCount > 0 && pos + 2 <= len) {
                    ((buf[pos].toInt() and 255) shl 8) or (buf[pos + 1].toInt() and 255)
                } else -1
                val qtStr = when (qtype) {
                    1 -> "A"
                    28 -> "AAAA"
                    65 -> "HTTPS"
                    12 -> "PTR"
                    16 -> "TXT"
                    else -> if (qtype > 0) "T$qtype" else "?"
                }
                extra = " q=${qname.ifEmpty { "-" }} type=$qtStr" +
                    if (dir == "DOWN") " rc=$rcode ans=$anCount" else ""
            }
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(java.util.Date())
            val blk = if (blocked) " [BLOCKED]" else ""
            val line = "$ts $dir $pName $srcIp:$sport->$dstIp:$dport len=$len$extra$blk"
            synchronized(dnsTrace) {
                if (dnsTrace.size >= 25) dnsTrace.removeFirst()
                dnsTrace.addLast(line)
            }
        } catch (_: Throwable) {}
    }

    private fun isTransientErrno(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is ErrnoException) {
                val e = cur.errno
                if (e == OsConstants.EINTR || e == OsConstants.EAGAIN || e == OsConstants.ENOBUFS) return true
            }
            cur = cur.cause
        }
        val msg = t.message ?: return false
        return msg.contains("EAGAIN") || msg.contains("ENOBUFS") || msg.contains("Try again") || msg.contains("EINTR")
    }

    fun start() {
        ForegroundAppTracker.start(ctx)
        val tunRawFd = tunFd.fileDescriptor
        val bridgeFd = pfdBridge.fileDescriptor

        upThread = thread(isDaemon = true, name = "fw-tun-up") {
            val buf = ByteArray(32768)
            try {
                while (running) {
                    val n = try {
                        Os.read(tunRawFd, buf, 0, buf.size)
                    } catch (t: Throwable) {
                        if (isTransientErrno(t)) {
                            Thread.sleep(1)
                            continue
                        }
                        throw t
                    }
                    if (n <= 0) {
                        if (n < 0) break
                        continue
                    }
                    upPackets.incrementAndGet()
                    lastUpAt = System.currentTimeMillis()
                    val drop = shouldDropPacket(buf, n)
                    traceDnsIfMatch("UP", buf, n, drop)
                    if (!drop) {
                        if (useLocalDnsMap && tryHandleLocalDns(tunRawFd, buf, n)) {
                            continue
                        }
                        writeBridgeWithRetry(bridgeFd, buf, n)
                    } else {
                        blockedPackets.incrementAndGet()
                    }
                }
            } catch (t: Throwable) {
                if (running) AppLog.e("fw", "TunFirewallBridge upThread 중단", t)
            }
        }

        downThread = thread(isDaemon = true, name = "fw-tun-down") {
            val buf = ByteArray(32768)
            try {
                while (running) {
                    val n = try {
                        Os.read(bridgeFd, buf, 0, buf.size)
                    } catch (t: Throwable) {
                        if (isTransientErrno(t)) {
                            Thread.sleep(1)
                            continue
                        }
                        throw t
                    }
                    if (n <= 0) {
                        if (n < 0) break
                        continue
                    }
                    writeTunWithRetry(tunRawFd, buf, n)
                }
            } catch (t: Throwable) {
                if (running) AppLog.e("fw", "TunFirewallBridge downThread 중단", t)
            }
        }
    }

    private fun writeTunWithRetry(tunRawFd: FileDescriptor, buf: ByteArray, len: Int) {
        traceDnsIfMatch("DOWN", buf, len, false)
        var tries = 0
        while (running) {
            try {
                synchronized(tunWriteLock) {
                    Os.write(tunRawFd, buf, 0, len)
                }
                downPackets.incrementAndGet()
                lastDownAt = System.currentTimeMillis()
                return
            } catch (t: Throwable) {
                if (isTransientErrno(t) && ++tries <= 5) {
                    Thread.sleep(1)
                    continue
                }
                if (isTransientErrno(t)) {
                    writeDrops.incrementAndGet()
                    return
                }
                throw t
            }
        }
    }

    private fun tryHandleLocalDns(tunRawFd: FileDescriptor, buf: ByteArray, len: Int): Boolean {
        if (len < 40) return false
        val ver = (buf[0].toInt() ushr 4) and 0xF
        if (ver != 4) return false
        val ihl = (buf[0].toInt() and 0xF) * 4
        if (ihl < 20 || len < ihl + 8 + 12) return false
        if ((buf[9].toInt() and 0xFF) != OsConstants.IPPROTO_UDP) return false
        val dport = ((buf[ihl + 2].toInt() and 0xFF) shl 8) or (buf[ihl + 3].toInt() and 0xFF)
        if (dport != 53) return false

        val udpLen = ((buf[ihl + 4].toInt() and 0xFF) shl 8) or (buf[ihl + 5].toInt() and 0xFF)
        val dnsOff = ihl + 8
        if (udpLen < 20 || dnsOff + (udpLen - 8) > len) return false
        val dnsEnd = dnsOff + (udpLen - 8)
        val flags = ((buf[dnsOff + 2].toInt() and 0xFF) shl 8) or (buf[dnsOff + 3].toInt() and 0xFF)
        if ((flags and 0x8000) != 0 || ((flags ushr 11) and 0xF) != 0) return false
        val qdCount = ((buf[dnsOff + 4].toInt() and 0xFF) shl 8) or (buf[dnsOff + 5].toInt() and 0xFF)
        if (qdCount < 1) return false

        var pos = dnsOff + 12
        val qname = StringBuilder()
        while (pos < dnsEnd) {
            val l = buf[pos++].toInt() and 0xFF
            if (l == 0) break
            if ((l and 0xC0) != 0 || pos + l > dnsEnd) return false
            if (qname.isNotEmpty()) qname.append('.')
            for (k in 0 until l) {
                qname.append((buf[pos + k].toInt() and 0xFF).toChar())
            }
            pos += l
        }
        if (pos + 4 > dnsEnd) return false
        val qtype = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        val qclass = ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
        val questionLen = (pos + 4) - (dnsOff + 12)
        val domain = qname.toString().trim().lowercase()
        val mappedIp = if (qtype == 1 && qclass == 1 && domain.isNotEmpty()) {
            LocalDnsMap.getOrAllocIp(domain)
        } else null

        val ansLen = if (mappedIp != null) 16 else 0
        val outUdpLen = 8 + 12 + questionLen + ansLen
        val totalLen = 20 + outUdpLen
        val resp = ByteArray(totalLen)

        resp[0] = 0x45.toByte()
        resp[1] = 0
        resp[2] = (totalLen ushr 8).toByte()
        resp[3] = (totalLen and 0xFF).toByte()
        resp[4] = 0; resp[5] = 0
        resp[6] = 0x40.toByte(); resp[7] = 0
        resp[8] = 64.toByte()
        resp[9] = OsConstants.IPPROTO_UDP.toByte()
        System.arraycopy(buf, 16, resp, 12, 4)
        System.arraycopy(buf, 12, resp, 16, 4)
        val ipSum = ipChecksum(resp, 0, 20)
        resp[10] = (ipSum ushr 8).toByte()
        resp[11] = (ipSum and 0xFF).toByte()

        resp[20] = buf[ihl + 2]; resp[21] = buf[ihl + 3]
        resp[22] = buf[ihl]; resp[23] = buf[ihl + 1]
        resp[24] = (outUdpLen ushr 8).toByte()
        resp[25] = (outUdpLen and 0xFF).toByte()

        resp[28] = buf[dnsOff]; resp[29] = buf[dnsOff + 1]
        resp[30] = (0x80 or (buf[dnsOff + 2].toInt() and 0x01)).toByte()
        resp[31] = 0x80.toByte()
        resp[32] = 0; resp[33] = 1
        resp[34] = 0; resp[35] = (if (mappedIp != null) 1 else 0).toByte()
        resp[36] = 0; resp[37] = 0
        resp[38] = 0; resp[39] = 0
        System.arraycopy(buf, dnsOff + 12, resp, 40, questionLen)
        if (mappedIp != null) {
            val aOff = 40 + questionLen
            resp[aOff] = 0xC0.toByte(); resp[aOff + 1] = 0x0C.toByte()
            resp[aOff + 2] = 0; resp[aOff + 3] = 1
            resp[aOff + 4] = 0; resp[aOff + 5] = 1
            resp[aOff + 6] = 0; resp[aOff + 7] = 0; resp[aOff + 8] = 0; resp[aOff + 9] = 30
            resp[aOff + 10] = 0; resp[aOff + 11] = 4
            System.arraycopy(mappedIp, 0, resp, aOff + 12, 4)
        }
        val uSum = udpChecksum(resp, 20, outUdpLen)
        resp[26] = (uSum ushr 8).toByte()
        resp[27] = (uSum and 0xFF).toByte()

        writeTunWithRetry(tunRawFd, resp, totalLen)
        return true
    }

    private fun ipChecksum(buf: ByteArray, off: Int, len: Int): Int {
        var sum = 0
        var i = 0
        while (i + 1 < len) {
            sum += ((buf[off + i].toInt() and 0xFF) shl 8) or (buf[off + i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < len) sum += (buf[off + i].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    private fun udpChecksum(pkt: ByteArray, ihl: Int, udpLen: Int): Int {
        var sum = 0
        for (i in 12 until 20 step 2) {
            sum += ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
        }
        sum += 17 + udpLen
        var i = 0
        while (i + 1 < udpLen) {
            sum += ((pkt[ihl + i].toInt() and 0xFF) shl 8) or (pkt[ihl + i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < udpLen) sum += (pkt[ihl + i].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        val res = sum.inv() and 0xFFFF
        return if (res == 0) 0xFFFF else res
    }

    private fun writeBridgeWithRetry(fd: FileDescriptor, buf: ByteArray, len: Int) {
        var tries = 0
        while (running) {
            try {
                Os.write(fd, buf, 0, len)
                return
            } catch (t: Throwable) {
                if (isTransientErrno(t)) {
                    if (++tries <= 5) {
                        Thread.sleep(1)
                        continue
                    }
                    writeDrops.incrementAndGet()
                    return
                }
                throw t
            }
        }
    }

    fun stop() {
        running = false
        ForegroundAppTracker.stop(ctx)
        try { pfdBridge.close() } catch (_: Throwable) {}
        try { pfdHev.close() } catch (_: Throwable) {}
        try { upThread?.interrupt() } catch (_: Throwable) {}
        try { downThread?.interrupt() } catch (_: Throwable) {}
        upThread = null
        downThread = null
        flowUidCache.clear()
    }

    private fun shouldDropPacket(buf: ByteArray, len: Int): Boolean {
        if (!FirewallManager.isEnabled(ctx)) return false
        val ver = (buf[0].toInt() ushr 4) and 0xF
        if (ver != 4 || len < 20) return false
        val ihl = (buf[0].toInt() and 0xF) * 4
        if (ihl < 20 || len < ihl + 4) return false

        val proto = buf[9].toInt() and 0xFF
        if (proto != OsConstants.IPPROTO_TCP && proto != OsConstants.IPPROTO_UDP) return false

        val srcPort = ((buf[ihl].toInt() and 0xFF) shl 8) or (buf[ihl + 1].toInt() and 0xFF)
        val dstPort = ((buf[ihl + 2].toInt() and 0xFF) shl 8) or (buf[ihl + 3].toInt() and 0xFF)
        val dstIpInt = ((buf[16].toInt() and 0xFF) shl 24) or
            ((buf[17].toInt() and 0xFF) shl 16) or
            ((buf[18].toInt() and 0xFF) shl 8) or
            (buf[19].toInt() and 0xFF)

        val now = System.currentTimeMillis()
        val key = FlowKey(proto, srcPort, dstIpInt, dstPort)
        val cached = if (proto == OsConstants.IPPROTO_UDP && dstPort == 53) null else flowUidCache[key]
        val uid = if (cached != null && now - cached.resolvedAt < 15_000L) {
            cached.uid
        } else {
            val srcBytes = buf.copyOfRange(12, 16)
            val dstBytes = buf.copyOfRange(16, 20)
            val found = resolveUid(proto, srcBytes, srcPort, dstBytes, dstPort)
            if (found > 0) {
                if (flowUidCache.size > 2048) flowUidCache.clear()
                flowUidCache[key] = FlowEntry(found, now)
            }
            found
        }
        if (uid <= 0) return false

        return FirewallManager.isUidBlockedDynamic(ctx, uid)
    }

    private fun resolveUid(
        proto: Int,
        srcBytes: ByteArray,
        srcPort: Int,
        dstBytes: ByteArray,
        dstPort: Int
    ): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val local = InetSocketAddress(InetAddress.getByAddress(srcBytes), srcPort)
                val remote = InetSocketAddress(InetAddress.getByAddress(dstBytes), dstPort)
                val uid = cm.getConnectionOwnerUid(proto, local, remote)
                if (uid > 0) return uid
            } catch (_: Throwable) {}
        }
        return findUidFromProc(proto, srcPort)
    }

    private fun findUidFromProc(proto: Int, localPort: Int): Int {
        val paths = if (proto == OsConstants.IPPROTO_TCP) {
            arrayOf("/proc/net/tcp", "/proc/net/tcp6")
        } else {
            arrayOf("/proc/net/udp", "/proc/net/udp6")
        }
        val targetHex = String.format(Locale.US, "%04X", localPort)
        for (path in paths) {
            try {
                File(path).bufferedReader().useLines { lines ->
                    var first = true
                    for (line in lines) {
                        if (first) {
                            first = false
                            continue
                        }
                        val cols = line.trim().split(Regex("\\s+"))
                        if (cols.size < 8) continue
                        val portHex = cols[1].substringAfter(':', "")
                        if (portHex.equals(targetHex, ignoreCase = true)) {
                            return cols[7].toIntOrNull() ?: Process.INVALID_UID
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        return Process.INVALID_UID
    }
}
EOF_MYINTERNET_FILE_5
echo "Updated: app/src/main/java/com/myinternet/share/TunFirewallBridge.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/FirewallActivity.kt")"
cat <<'EOF_MYINTERNET_FILE_6' > "app/src/main/java/com/myinternet/share/FirewallActivity.kt"
package com.myinternet.share

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class FirewallActivity : Activity() {

    private data class AppEntry(
        val packageName: String,
        val label: String,
        val isSystem: Boolean
    )

    private enum class FilterTab { ALL, USER, SYSTEM, SELECTED }

    private class Holder(
        val icon: ImageView,
        val title: TextView,
        val sub: TextView,
        val stateLabel: TextView,
        val sw: Switch
    )

    private lateinit var swEnable: Switch
    private lateinit var swWg: Switch
    private lateinit var btnModeForeground: Button
    private lateinit var btnModeBlacklist: Button
    private lateinit var btnModeWhitelist: Button
    private lateinit var btnUsageAccess: Button
    private lateinit var tvSummary: TextView
    private lateinit var etSearch: EditText
    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView
    private lateinit var tabButtons: Map<FilterTab, Button>

    private var allApps: List<AppEntry> = emptyList()
    private var filteredApps: List<AppEntry> = emptyList()
    private var currentTab = FilterTab.USER
    private var searchQuery = ""
    private var hasChanges = false

    private val iconCache = ConcurrentHashMap<String, Drawable>()
    private lateinit var adapter: AppListAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUI()
        loadInstalledApps()
    }

    override fun onResume() {
        super.onResume()
        updateControlsState()
    }

    private fun buildUI() {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1565C0"))
            setPadding(pad, (12 * d).toInt(), pad, (12 * d).toInt())
        }
        val btnBack = Button(this).apply {
            text = "← 뒤로"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finishWithResult() }
        }
        val titleTv = TextView(this).apply {
            text = "🛡️ 앱별 방화벽 설정"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val btnClear = Button(this).apply {
            text = "초기화"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                FirewallManager.clearCurrentModeApps(this@FirewallActivity)
                hasChanges = true
                updateControlsState()
                applyFilter()
                Toast.makeText(this@FirewallActivity, "현재 모드 목록을 초기화했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        header.addView(btnBack, LinearLayout.LayoutParams(-2, -2))
        header.addView(titleTv, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(btnClear, LinearLayout.LayoutParams(-2, -2))
        root.addView(header)

        val controlCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(pad, (10 * d).toInt(), pad, (10 * d).toInt())
            elevation = 4f
        }

        swEnable = Switch(this).apply {
            text = "방화벽 활성화"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            isChecked = FirewallManager.isEnabled(this@FirewallActivity)
            setOnCheckedChangeListener { _, checked ->
                FirewallManager.setEnabled(this@FirewallActivity, checked)
                hasChanges = true
                updateControlsState()
                adapter.notifyDataSetChanged()
            }
        }

        swWg = Switch(this).apply {
            text = "WireGuard에도 정적 규칙(항상 차단/허용) 적용"
            textSize = 12f
            isChecked = FirewallManager.isApplyToWireGuard(this@FirewallActivity)
            setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
            setOnCheckedChangeListener { _, checked ->
                FirewallManager.setApplyToWireGuard(this@FirewallActivity, checked)
                hasChanges = true
            }
        }

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
        }
        btnModeForeground = Button(this).apply {
            text = "백그라운드 차단\n(실행 중만 허용)"
            textSize = 11f
            setOnClickListener {
                FirewallManager.setMode(this@FirewallActivity, FirewallManager.Mode.FOREGROUND_ONLY)
                hasChanges = true
                updateControlsState()
                applyFilter()
            }
        }
        btnModeBlacklist = Button(this).apply {
            text = "항상 차단\n(선택 앱)"
            textSize = 11f
            setOnClickListener {
                FirewallManager.setMode(this@FirewallActivity, FirewallManager.Mode.BLACKLIST)
                hasChanges = true
                updateControlsState()
                applyFilter()
            }
        }
        btnModeWhitelist = Button(this).apply {
            text = "항상 허용\n(선택 앱만)"
            textSize = 11f
            setOnClickListener {
                FirewallManager.setMode(this@FirewallActivity, FirewallManager.Mode.WHITELIST)
                hasChanges = true
                updateControlsState()
                applyFilter()
            }
        }
        modeRow.addView(btnModeForeground, LinearLayout.LayoutParams(0, (50 * d).toInt(), 1.2f).apply {
            setMargins(0, 0, (3 * d).toInt(), 0)
        })
        modeRow.addView(btnModeBlacklist, LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
            setMargins((3 * d).toInt(), 0, (3 * d).toInt(), 0)
        })
        modeRow.addView(btnModeWhitelist, LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
            setMargins((3 * d).toInt(), 0, 0, 0)
        })

        btnUsageAccess = Button(this).apply {
            text = "⚠️ 사용 정보 접근 권한 허용하기 (백그라운드 앱 판별에 필요)"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#FFF3E0"))
            setTextColor(Color.parseColor("#E65100"))
            setOnClickListener {
                ForegroundAppTracker.openUsageAccessSettings(this@FirewallActivity)
            }
        }

        tvSummary = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#1565C0"))
            setPadding(0, (6 * d).toInt(), 0, 0)
        }

        controlCard.addView(swEnable)
        controlCard.addView(swWg)
        controlCard.addView(modeRow)
        controlCard.addView(btnUsageAccess, LinearLayout.LayoutParams(-1, (42 * d).toInt()).apply {
            setMargins(0, (6 * d).toInt(), 0, 0)
        })
        controlCard.addView(tvSummary)
        root.addView(controlCard, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, (10 * d).toInt(), pad, (8 * d).toInt())
        })

        etSearch = EditText(this).apply {
            hint = "앱 이름 또는 패키지명 검색..."
            textSize = 14f
            setSingleLine(true)
            setBackgroundColor(Color.WHITE)
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                    applyFilter()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(etSearch, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, 0, pad, (6 * d).toInt())
        })

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val map = LinkedHashMap<FilterTab, Button>()
        fun addTab(tab: FilterTab, label: String) {
            val b = Button(this).apply {
                text = label
                textSize = 11f
                setPadding(2, 4, 2, 4)
                setOnClickListener {
                    currentTab = tab
                    updateTabButtons()
                    applyFilter()
                }
            }
            map[tab] = b
            tabRow.addView(b, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply {
                setMargins(2, 0, 2, 0)
            })
        }
        addTab(FilterTab.USER, "사용자 앱")
        addTab(FilterTab.SYSTEM, "시스템 앱")
        addTab(FilterTab.ALL, "전체")
        addTab(FilterTab.SELECTED, "선택됨")
        tabButtons = map
        root.addView(tabRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, 0, pad, (6 * d).toInt())
        })

        val bulkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSelectAll = Button(this).apply {
            text = "현재 목록 모두 선택"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#E3F2FD"))
            setTextColor(Color.parseColor("#1565C0"))
            setOnClickListener {
                FirewallManager.setAppsSelected(this@FirewallActivity, filteredApps.map { it.packageName }, true)
                hasChanges = true
                updateControlsState()
                adapter.notifyDataSetChanged()
            }
        }
        val btnUnselectAll = Button(this).apply {
            text = "현재 목록 선택 해제"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#ECEFF1"))
            setTextColor(Color.parseColor("#37474F"))
            setOnClickListener {
                FirewallManager.setAppsSelected(this@FirewallActivity, filteredApps.map { it.packageName }, false)
                hasChanges = true
                updateControlsState()
                adapter.notifyDataSetChanged()
            }
        }
        bulkRow.addView(btnSelectAll, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply {
            setMargins(0, 0, (4 * d).toInt(), 0)
        })
        bulkRow.addView(btnUnselectAll, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply {
            setMargins((4 * d).toInt(), 0, 0, 0)
        })
        root.addView(bulkRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, 0, pad, (6 * d).toInt())
        })

        tvEmpty = TextView(this).apply {
            text = "앱 목록을 불러오는 중..."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#666666"))
            setPadding(pad, (32 * d).toInt(), pad, pad)
        }
        root.addView(tvEmpty)

        adapter = AppListAdapter()
        listView = ListView(this).apply {
            this.adapter = this@FirewallActivity.adapter
            dividerHeight = 1
        }
        root.addView(listView, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
        updateControlsState()
        updateTabButtons()
    }

    private fun updateControlsState() {
        val enabled = FirewallManager.isEnabled(this)
        val mode = FirewallManager.getMode(this)
        swWg.isEnabled = enabled && mode != FirewallManager.Mode.FOREGROUND_ONLY

        fun styleBtn(b: Button, active: Boolean, activeColor: String) {
            if (active) {
                b.setBackgroundColor(Color.parseColor(activeColor))
                b.setTextColor(Color.WHITE)
            } else {
                b.setBackgroundColor(Color.parseColor("#E0E0E0"))
                b.setTextColor(Color.parseColor("#424242"))
            }
        }

        styleBtn(btnModeForeground, mode == FirewallManager.Mode.FOREGROUND_ONLY, "#00695C")
        styleBtn(btnModeBlacklist, mode == FirewallManager.Mode.BLACKLIST, "#C62828")
        styleBtn(btnModeWhitelist, mode == FirewallManager.Mode.WHITELIST, "#2E7D32")

        val needUsage = mode == FirewallManager.Mode.FOREGROUND_ONLY && !ForegroundAppTracker.hasUsageAccess(this)
        btnUsageAccess.visibility = if (needUsage) View.VISIBLE else View.GONE

        tvSummary.text = if (mode == FirewallManager.Mode.FOREGROUND_ONLY && enabled) {
            FirewallManager.summaryText(this) + "\n· 스위치 ON 앱은 화면이 꺼져도 백그라운드 허용"
        } else {
            FirewallManager.summaryText(this)
        }
    }

    private fun updateTabButtons() {
        for ((tab, btn) in tabButtons) {
            if (tab == currentTab) {
                btn.setBackgroundColor(Color.parseColor("#1565C0"))
                btn.setTextColor(Color.WHITE)
            } else {
                btn.setBackgroundColor(Color.WHITE)
                btn.setTextColor(Color.parseColor("#333333"))
            }
        }
    }

    private fun loadInstalledApps() {
        thread(isDaemon = true) {
            val pm = packageManager
            val apps = try {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
            } catch (_: Throwable) {
                emptyList()
            }
            val list = apps
                .filter { it.packageName != packageName }
                .map { info ->
                    val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                    val label = try {
                        pm.getApplicationLabel(info).toString()
                    } catch (_: Throwable) {
                        info.packageName
                    }
                    AppEntry(info.packageName, label, isSys)
                }
                .sortedWith(compareBy<AppEntry> { it.isSystem }.thenBy { it.label.lowercase() })

            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    allApps = list
                    applyFilter()
                }
            }
        }
    }

    private fun applyFilter() {
        val selectedSet = FirewallManager.getSelectedApps(this)
        filteredApps = allApps.filter { app ->
            val tabOk = when (currentTab) {
                FilterTab.ALL -> true
                FilterTab.USER -> !app.isSystem
                FilterTab.SYSTEM -> app.isSystem
                FilterTab.SELECTED -> selectedSet.contains(app.packageName)
            }
            if (!tabOk) return@filter false
            if (searchQuery.isEmpty()) return@filter true
            app.label.lowercase().contains(searchQuery) ||
                app.packageName.lowercase().contains(searchQuery)
        }
        tvEmpty.visibility = if (filteredApps.isEmpty()) View.VISIBLE else View.GONE
        tvEmpty.text = if (allApps.isEmpty()) "앱 목록을 불러오는 중..." else "조건에 맞는 앱이 없습니다."
        adapter.notifyDataSetChanged()
    }

    private fun finishWithResult() {
        setResult(if (hasChanges) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishWithResult()
    }

    private inner class AppListAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredApps.size
        override fun getItem(position: Int): AppEntry = filteredApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val d = resources.displayMetrics.density
            val view: View
            val holder: Holder

            if (convertView == null) {
                val row = LinearLayout(this@FirewallActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(Color.WHITE)
                    setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
                }
                val icon = ImageView(this@FirewallActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val textCol = LinearLayout(this@FirewallActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((12 * d).toInt(), 0, (8 * d).toInt(), 0)
                }
                val title = TextView(this@FirewallActivity).apply {
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#212121"))
                }
                val sub = TextView(this@FirewallActivity).apply {
                    textSize = 11f
                    setTextColor(Color.parseColor("#757575"))
                }
                textCol.addView(title)
                textCol.addView(sub)

                val stateLabel = TextView(this@FirewallActivity).apply {
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 0, (6 * d).toInt(), 0)
                }
                val sw = Switch(this@FirewallActivity).apply {
                    isClickable = false
                    isFocusable = false
                }

                row.addView(icon, LinearLayout.LayoutParams((38 * d).toInt(), (38 * d).toInt()))
                row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(stateLabel, LinearLayout.LayoutParams(-2, -2))
                row.addView(sw, LinearLayout.LayoutParams(-2, -2))

                holder = Holder(icon, title, sub, stateLabel, sw)
                row.tag = holder
                view = row
            } else {
                view = convertView
                holder = view.tag as Holder
            }

            val item = getItem(position)
            val fwEnabled = FirewallManager.isEnabled(this@FirewallActivity)
            val mode = FirewallManager.getMode(this@FirewallActivity)
            val selected = FirewallManager.getSelectedApps(this@FirewallActivity).contains(item.packageName)

            holder.title.text = item.label
            holder.sub.text = "${item.packageName} · ${if (item.isSystem) "시스템" else "사용자"}"
            holder.sw.isChecked = selected
            holder.sw.isEnabled = fwEnabled

            if (!fwEnabled) {
                holder.stateLabel.text = "허용"
                holder.stateLabel.setTextColor(Color.parseColor("#9E9E9E"))
            } else if (mode == FirewallManager.Mode.FOREGROUND_ONLY) {
                if (selected) {
                    holder.stateLabel.text = "백그라운드 허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#2E7D32"))
                } else {
                    holder.stateLabel.text = "실행 중만 허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#00695C"))
                }
            } else if (mode == FirewallManager.Mode.BLACKLIST) {
                if (selected) {
                    holder.stateLabel.text = "항상 차단"
                    holder.stateLabel.setTextColor(Color.parseColor("#C62828"))
                } else {
                    holder.stateLabel.text = "허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#2E7D32"))
                }
            } else {
                if (selected) {
                    holder.stateLabel.text = "항상 허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#2E7D32"))
                } else {
                    holder.stateLabel.text = "차단"
                    holder.stateLabel.setTextColor(Color.parseColor("#C62828"))
                }
            }

            val cached = iconCache[item.packageName]
            if (cached != null) {
                holder.icon.setImageDrawable(cached)
            } else {
                holder.icon.setImageResource(android.R.drawable.sym_def_app_icon)
                holder.icon.tag = item.packageName
                thread(isDaemon = true) {
                    val dr = try {
                        packageManager.getApplicationIcon(item.packageName)
                    } catch (_: Throwable) {
                        null
                    }
                    if (dr != null) {
                        iconCache[item.packageName] = dr
                        runOnUiThread {
                            if (holder.icon.tag == item.packageName && !isFinishing && !isDestroyed) {
                                holder.icon.setImageDrawable(dr)
                            }
                        }
                    }
                }
            }

            view.setOnClickListener {
                if (!FirewallManager.isEnabled(this@FirewallActivity)) {
                    Toast.makeText(this@FirewallActivity, "먼저 상단에서 방화벽을 활성화하세요.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val nowSelected = !FirewallManager.getSelectedApps(this@FirewallActivity).contains(item.packageName)
                FirewallManager.setAppSelected(this@FirewallActivity, item.packageName, nowSelected)
                hasChanges = true
                updateControlsState()
                notifyDataSetChanged()
            }

            return view
        }
    }
}
EOF_MYINTERNET_FILE_6
echo "Updated: app/src/main/java/com/myinternet/share/FirewallActivity.kt"

mkdir -p "$(dirname "app/src/main/AndroidManifest.xml")"
cat <<'EOF_MYINTERNET_FILE_7' > "app/src/main/AndroidManifest.xml"
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
    <uses-permission android:name="android.permission.CHANGE_NETWORK_STATE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
        android:usesPermissionFlags="neverForLocation" />
    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.QUERY_ALL_PACKAGES"
        tools:ignore="QueryAllPackagesPermission" />
    <uses-permission android:name="android.permission.PACKAGE_USAGE_STATS"
        tools:ignore="ProtectedPermissions" />
    <uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />

    <uses-feature
        android:name="android.hardware.camera"
        android:required="false" />

    <application
        android:name=".App"
        android:label="MyInternet"
        android:icon="@drawable/app_icon"
        android:roundIcon="@drawable/app_icon"
        android:theme="@style/Theme.MyInternet"
        android:usesCleartextTraffic="true">

        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <activity
            android:name=".LogActivity"
            android:exported="false" />

        <activity
            android:name=".FirewallActivity"
            android:exported="false" />

        <service
            android:name=".ServerService"
            android:exported="false"
            android:foregroundServiceType="connectedDevice" />

        <service
            android:name=".WireGuardService"
            android:exported="false"
            android:foregroundServiceType="connectedDevice" />

        <service
            android:name=".XrayService"
            android:exported="false"
            android:foregroundServiceType="connectedDevice" />

        <service
            android:name="com.wireguard.android.backend.GoBackend$VpnService"
            android:permission="android.permission.BIND_VPN_SERVICE"
            android:exported="false" />

        <service
            android:name=".BraveVPNService"
            android:exported="false"
            android:foregroundServiceType="connectedDevice"
            android:permission="android.permission.BIND_VPN_SERVICE">
            <intent-filter>
                <action android:name="android.net.VpnService" />
            </intent-filter>
        </service>
    </application>
</manifest>
EOF_MYINTERNET_FILE_7
echo "Updated: app/src/main/AndroidManifest.xml"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/BraveVPNService.kt")"
cat <<'EOF_MYINTERNET_FILE_8' > "app/src/main/java/com/myinternet/share/BraveVPNService.kt"
package com.myinternet.share

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import hev.htproxy.TProxyService
import java.io.File
import java.net.Inet4Address
import kotlin.concurrent.thread

class BraveVPNService : VpnService() {
    private var pfd: ParcelFileDescriptor? = null
    private var localSocks: Socks5Server? = null
    private var tunBridge: TunFirewallBridge? = null
    private var started = false
    private var statsThread: Thread? = null
    private val PREFS_NAME = "vpn_prefs"
    private val KEY_HOST = "last_host"
    private val KEY_MODE = "last_mode"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            stopTunnel()
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == "update_notif") {
            if (running) {
                promoteForeground(currentActiveMode.ifEmpty { "udp" })
            }
            return START_STICKY
        }

        lastError = ""

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = intent?.getStringExtra("mode") ?: prefs.getString(KEY_MODE, "udp") ?: "udp"
        promoteForeground(mode)

        var host = intent?.getStringExtra("host")
        if (mode == "local") {
            host = "127.0.0.1"
            prefs.edit().putString(KEY_MODE, "local").apply()
        } else {
            if (host.isNullOrBlank()) host = prefs.getString(KEY_HOST, null)
            if (host.isNullOrBlank()) {
                host = detectGatewayHost()
                if (host.isNullOrBlank()) {
                    lastError = "서버 호스트 IP를 찾을 수 없습니다."
                    stopTunnel()
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            prefs.edit().putString(KEY_HOST, host).putString(KEY_MODE, mode).apply()
        }

        if (FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)) {
            thread(isDaemon = true) { AdBlockFilterManager.load(this) }
        }

        startTunnel(host, mode)
        return START_STICKY
    }

    private fun promoteForeground(mode: String = currentActiveMode) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("vpn", "VPN 상태", NotificationManager.IMPORTANCE_LOW)
        )
        val flags = StringBuilder()
        if (FeatureFlags.isEnabled(this, FeatureFlags.DNS_ENABLED)) flags.append("DNS(DoH) ")
        if (FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)) flags.append("광고차단 ")
        if (FirewallManager.isEnabled(this)) flags.append("방화벽 ")
        if (UpstreamProxyManager.isEnabled(this)) {
            flags.append(if (XrayService.running) "내장우회 " else "외부프록시 ")
        }

        val title = if (mode == "local") "MyInternet 이 폰 보호 VPN" else "MyInternet VPN"
        val n = Notification.Builder(this, "vpn")
            .setContentTitle(title)
            .setContentText("활성: ${flags.toString().trim().ifEmpty { "기본" }}")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(2, n)
        }
    }

    private fun detectGatewayHost(): String? {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (r in lp.routes) {
                    val g = r.gateway
                    if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun startTunnel(host: String, mode: String) {
        stopTunnel()
        LocalDnsMap.reset()
        try {
            System.setProperty("java.io.tmpdir", filesDir.absolutePath)
            Class.forName("hev.htproxy.TProxyService")

            val builder = Builder()
                .setSession(if (mode == "local") "MyInternet-Guard" else "MyInternet")
                .setMtu(1280)
                .addAddress("198.18.0.1", 32)
                .addDnsServer("198.18.0.2")

            val useBridge = (mode == "local") || (FirewallManager.isEnabled(this) &&
                FirewallManager.getMode(this) == FirewallManager.Mode.FOREGROUND_ONLY)

            if (useBridge) {
                // 로컬 보호/동적 백그라운드 차단 모드에서는 본 앱만 제외하고 모든 앱을 TunFirewallBridge로 필터링
                builder.addDisallowedApplication(packageName)
            } else {
                // 핫스팟 클라이언트 정적 모드(항상 차단/허용)에서는 VpnService.Builder로 적용
                FirewallManager.applyToVpnBuilder(this, builder)
            }

            if (UpstreamProxyManager.isEnabled(this) &&
                (useBridge || !FirewallManager.isEnabled(this) || FirewallManager.getMode(this) != FirewallManager.Mode.WHITELIST)
            ) {
                val bypassPkgs = UpstreamProxyManager.getBypassPackages(this)
                for (pkg in bypassPkgs) {
                    if (pkg == packageName) continue
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (_: Throwable) {}
                }
                AppLog.i("vpn", "외부 프록시 루프 방지 예외 ${bypassPkgs.size}개 앱 적용 (${UpstreamProxyManager.summaryText(this)})")
            }

            // 사설 IP(10/172.16-31/192.168) 제외한 공인 IP만 VPN 라우팅
            for (i in 1..223) {
                if (i == 10 || i == 127) continue
                if (i == 172) {
                    for (j in 0..255) {
                        if (j in 16..31) continue
                        builder.addRoute("172.$j.0.0", 16)
                    }
                } else if (i == 192) {
                    for (j in 0..255) {
                        if (j == 168) continue
                        builder.addRoute("192.$j.0.0", 16)
                    }
                } else {
                    builder.addRoute("$i.0.0.0", 8)
                }
            }

            val fd = builder.establish() ?: run {
                lastError = "VPN 인터페이스 생성 실패 (권한 확인 필요)"
                AppLog.e("vpn", "establish 실패")
                stopSelf()
                return
            }
            pfd = fd

            var targetHost = host
            var targetPort = ServerService.PORT
            if (mode == "local") {
                val ls = Socks5Server(0, "127.0.0.1")
                ls.start()
                localSocks = ls
                localSocksInstance = ls
                targetHost = "127.0.0.1"
                targetPort = ls.boundPort
            }

            val hevTunFd = if (useBridge) {
                val bridge = TunFirewallBridge(applicationContext, fd, useLocalDnsMap = (mode == "local"))
                bridge.start()
                tunBridge = bridge
                activeBridge = bridge
                bridge.hevFd
            } else {
                activeBridge = null
                fd.fd
            }

            val logFile = File(filesDir, "hev.log")
            val cfg = File(filesDir, "hev.yml")
            val udpMode = if (mode == "tcp") "tcp" else "udp"

            // mapdns는 원격 클라이언트 모드에서 ATYP=3 도메인 전달용으로 유지 (로컬 모드는 TunFirewallBridge LocalDnsMap이 직접 응답)
            val dnsLine = "    address: 198.18.0.2\n    port: 53\n    network: 100.64.0.0\n    netmask: 255.192.0.0\n    cache-size: 20000"

            cfg.writeText(
                """
                tunnel:
                  mtu: 1280
                  ipv4: 198.18.0.1
                socks5:
                  address: $targetHost
                  port: $targetPort
                  udp: '$udpMode'
                  pipeline: true
                mapdns:
                $dnsLine
                misc:
                  log-file: ${logFile.absolutePath}
                  log-level: warn
                  read-write-timeout: 60000
                """.trimIndent() + "\n"
            )

            val ok = synchronized(jniLock) {
                TProxyService.TProxyStartService(cfg.absolutePath, hevTunFd)
            }
            if (!ok) {
                lastError = "hev 터널 시작 실패"
                AppLog.e("vpn", "TProxyStartService 실패")
                stopTunnel()
                stopSelf()
                return
            }
            started = true
            running = true
            currentActiveMode = mode
            lastError = ""
            AppLog.i("vpn", "터널 시작: host=$targetHost:$targetPort mode=$mode fw=${FirewallManager.summaryText(this)}")
            startStats(host, mode)
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            AppLog.e("vpn", "터널 시작 실패", t)
            stopTunnel()
            stopSelf()
        }
    }

    private fun startStats(host: String, mode: String) {
        statsThread = thread(isDaemon = true) {
            var recoverCount = 0
            try {
                while (!Thread.currentThread().isInterrupted && running) {
                    Thread.sleep(3000)
                    if (!running) break
                    val bridgeDead = tunBridge?.let { !it.isAlive() } ?: false
                    val socksDead = mode == "local" && (localSocks?.isHealthy() == false)
                    if (bridgeDead || socksDead) {
                        AppLog.e("vpn", "터널 이상 감지 (bridgeDead=$bridgeDead socksDead=$socksDead) → 자동 복구 시도")
                        if (recoverCount < 3) {
                            recoverCount++
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                if (running) startTunnel(host, mode)
                            }
                        } else {
                            lastError = "로컬 터널이 중단되어 자동 중지됨"
                            stopTunnel()
                            stopSelf()
                        }
                        break
                    }
                    val s = getStatsSafe() ?: continue
                    if (s.size >= 4) AppLog.i("hev", "통계 tx=${s[1]}B rx=${s[3]}B")
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {}
        }
    }

    private fun stopTunnel() {
        statsThread?.interrupt()
        statsThread = null
        running = false
        currentActiveMode = ""
        if (started) {
            started = false
            synchronized(jniLock) {
                try { TProxyService.TProxyStopService() } catch (_: Throwable) {}
            }
            try { Thread.sleep(200) } catch (_: Exception) {}
        }
        try { tunBridge?.stop() } catch (_: Throwable) {}
        tunBridge = null
        activeBridge = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        try { localSocks?.stop() } catch (_: Throwable) {}
        localSocks = null
        localSocksInstance = null
        LocalDnsMap.reset()
    }

    override fun onRevoke() {
        stopTunnel()
        stopSelf()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    companion object {
        private val jniLock = Any()
        @Volatile var running = false
        @Volatile var currentActiveMode = ""
        @Volatile var lastError = ""
        @Volatile var localSocksInstance: Socks5Server? = null
        @Volatile var activeBridge: TunFirewallBridge? = null

        fun getStatsSafe(): LongArray? {
            if (!running) return null
            return synchronized(jniLock) {
                if (!running) return@synchronized null
                try {
                    TProxyService.TProxyGetStats()
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }
}
EOF_MYINTERNET_FILE_8
echo "Updated: app/src/main/java/com/myinternet/share/BraveVPNService.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/WireGuardService.kt")"
cat <<'EOF_MYINTERNET_FILE_9' > "app/src/main/java/com/myinternet/share/WireGuardService.kt"
package com.myinternet.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Executors

class WireGuardService : Service() {
    private var backend: Backend? = null
    private var tunnel: Tunnel? = null
    @Volatile private var started = false
    @Volatile private var starting = false
    @Volatile private var stopping = false
    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "start" -> {
                lastError = ""
                val confPath = intent.getStringExtra("confPath")
                if (confPath.isNullOrEmpty() || VpnService.prepare(this) != null) {
                    lastError = "VPN 권한 또는 설정 파일이 없습니다."
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                promoteForeground()
                startWg(confPath, startId)
            }
            "stop" -> stopWg(startId)
            else -> {
                if (!running) stopSelf(startId)
            }
        }
        return START_STICKY
    }

    private fun promoteForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel("wg_channel", "WireGuard 상태", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val fwHint = if (FirewallManager.isEnabled(this) && FirewallManager.isApplyToWireGuard(this))
                " · 방화벽 활성" else ""
            val n = Notification.Builder(this, "wg_channel")
                .setContentTitle("MyInternet WireGuard 실행 중")
                .setContentText("외부 IP 우회 터널 유지 중$fwHint")
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(3, n)
            }
            AppLog.i("wg", "promoteForeground 완료")
        } catch (t: Throwable) {
            AppLog.e("wg", "promoteForeground 실패", t)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (running) {
            val f = File(filesDir, "wg.conf")
            if (f.exists()) {
                val restartIntent = Intent(applicationContext, WireGuardService::class.java).apply {
                    action = "start"
                    putExtra("confPath", f.absolutePath)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(restartIntent)
                else startService(restartIntent)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun startWg(confPath: String, startId: Int) {
        if (started || starting || stopping) return
        starting = true
        try {
            executor.execute {
                try {
                    val f = File(confPath)
                    if (!f.exists()) {
                        lastError = "wg.conf 파일을 찾을 수 없습니다."
                        starting = false
                        stopSelf(startId)
                        return@execute
                    }
                    val rawConf = f.readText()
                    val finalConf = FirewallManager.applyToWireGuardConfig(this, rawConf)
                    val cfg = ByteArrayInputStream(finalConf.toByteArray(Charsets.UTF_8)).use {
                        Config.parse(it)
                    }
                    val newBackend = GoBackend(this)
                    val newTunnel = object : Tunnel {
                        override fun getName() = "myinternet-wg"
                        override fun onStateChange(newState: Tunnel.State) {
                            running = newState == Tunnel.State.UP
                            started = running
                        }
                    }
                    backend = newBackend
                    tunnel = newTunnel
                    newBackend.setState(newTunnel, Tunnel.State.UP, cfg)
                    running = true
                    started = true
                    starting = false
                    lastError = ""
                    AppLog.i("wg", "WireGuard 시작 완료")
                } catch (t: Throwable) {
                    lastError = t.message ?: t.javaClass.simpleName
                    AppLog.e("wg", "WireGuard 시작 실패", t)
                    running = false
                    started = false
                    starting = false
                    backend = null
                    tunnel = null
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                    else @Suppress("DEPRECATION") stopForeground(true)
                    stopSelf(startId)
                }
            }
        } catch (t: Throwable) {
            starting = false
            AppLog.e("wg", "executor 실행 실패", t)
            stopSelf(startId)
        }
    }

    private fun stopWg(startId: Int) {
        if (stopping) return
        stopping = true
        try {
            executor.execute {
                try {
                    val b = backend
                    val t = tunnel
                    if (b != null && t != null) b.setState(t, Tunnel.State.DOWN, null)
                } catch (t: Throwable) {
                    AppLog.e("wg", "WireGuard 중지 중 오류", t)
                } finally {
                    running = false
                    started = false
                    starting = false
                    stopping = false
                    backend = null
                    tunnel = null
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                    else @Suppress("DEPRECATION") stopForeground(true)
                    stopSelf(startId)
                }
            }
        } catch (_: Throwable) {
            running = false
            started = false
            stopping = false
            stopSelf(startId)
        }
    }

    override fun onDestroy() {
        val b = backend
        val t = tunnel
        if (b != null && t != null && (started || running)) {
            try {
                b.setState(t, Tunnel.State.DOWN, null)
            } catch (_: Throwable) {}
        }
        backend = null
        tunnel = null
        running = false
        started = false
        starting = false
        stopping = false
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        @Volatile var lastError = ""
    }
}
EOF_MYINTERNET_FILE_9
echo "Updated: app/src/main/java/com/myinternet/share/WireGuardService.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/Socks5Server.kt")"
cat <<'EOF_MYINTERNET_FILE_10' > "app/src/main/java/com/myinternet/share/Socks5Server.kt"
package com.myinternet.share

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

class Socks5Server(private val port: Int, private val bindHost: String? = null) {
    private data class DnsEntry(val addrs: List<InetAddress>, val expiresAt: Long)

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val connectionLimit = java.util.concurrent.Semaphore(1024)
    private val dohLimit = java.util.concurrent.Semaphore(10)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeDatagrams = ConcurrentHashMap.newKeySet<DatagramSocket>()
    private val dnsStripes = Array(64) { Any() }
    private val negDnsCache = ConcurrentHashMap<String, Long>()
    private val errLogThrottle = ConcurrentHashMap<String, Long>()
    @Volatile private var running = false
    @Volatile private var dohFailCount = 0
    @Volatile private var dohCooldownUntil = 0L
    @Volatile var boundPort: Int = port
        private set
    val activeConnections = AtomicInteger(0)
    val activeTcp = AtomicInteger(0)
    val activeUdp = AtomicInteger(0)
    private val recentEvents = ArrayDeque<String>()

    private val dnsCache = object : LinkedHashMap<String, DnsEntry>(200, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DnsEntry>?): Boolean {
            return size > 1500
        }
    }

    fun isHealthy(): Boolean = running && server?.isClosed == false

    private fun recordEvent(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        synchronized(recentEvents) {
            if (recentEvents.size >= 15) recentEvents.removeFirst()
            recentEvents.addLast("$ts $msg")
        }
    }

    fun recentEventsSummary(): String {
        synchronized(recentEvents) {
            return if (recentEvents.isEmpty()) "(이벤트 없음)" else recentEvents.joinToString("\n")
        }
    }

    fun diagSummary(): String {
        val rem = (dohCooldownUntil - System.currentTimeMillis()).coerceAtLeast(0L)
        return "healthy=${isHealthy()} port=$boundPort active=${activeConnections.get()}(tcp=${activeTcp.get()},udp=${activeUdp.get()}) dohFail=$dohFailCount dohCooldownMs=$rem"
    }

    fun clearDnsCache() {
        synchronized(dnsCache) {
            dnsCache.clear()
        }
        negDnsCache.clear()
        errLogThrottle.clear()
        dohFailCount = 0
        dohCooldownUntil = 0L
    }

    fun start() {
        running = true
        val ss = ServerSocket()
        ss.reuseAddress = true
        val addr = if (bindHost.isNullOrBlank()) InetSocketAddress(port) else InetSocketAddress(bindHost, port)
        ss.bind(addr)
        server = ss
        boundPort = ss.localPort
        AppLog.i("srv", "SOCKS5 서버 시작 ${bindHost ?: "*"}:$boundPort")
        try {
            if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED)) {
                thread(isDaemon = true) { AdBlockFilterManager.load(App.instance) }
            }
        } catch (_: Throwable) {}
        pool.execute {
            while (running) {
                try {
                    val c = ss.accept()
                    pool.execute { handle(c) }
                } catch (e: Exception) {
                    if (!running) break
                    AppLog.e("srv", "accept 오류", e)
                }
            }
        }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        server = null
        try {
            for (s in activeSockets) {
                try { s.close() } catch (_: Exception) {}
            }
            activeSockets.clear()
        } catch (_: Exception) {}
        try {
            for (ds in activeDatagrams) {
                try { ds.close() } catch (_: Exception) {}
            }
            activeDatagrams.clear()
        } catch (_: Exception) {}
        try { pool.shutdownNow() } catch (_: Exception) {}
    }

    private fun handle(c: Socket) {
        if (!connectionLimit.tryAcquire()) {
            recordEvent("연결 거부 (1024 초과)")
            AppLog.e("srv", "연결 거부: 최대 접속자 수 초과 (1024)")
            try { c.close() } catch (_: Exception) {}
            return
        }
        activeConnections.incrementAndGet()
        activeSockets.add(c)
        try {
            c.tcpNoDelay = true
            c.keepAlive = true
            c.soTimeout = 10000

            val i = DataInputStream(c.getInputStream())
            val o = c.getOutputStream()

            if (i.readUnsignedByte() != 5) return
            val n = i.readUnsignedByte()
            i.readFully(ByteArray(n))
            o.write(byteArrayOf(5, 0))
            o.flush()

            i.readUnsignedByte()
            val cmd = i.readUnsignedByte()
            i.readUnsignedByte()
            val atyp = i.readUnsignedByte()
            val host: String = when (atyp) {
                1 -> InetAddress.getByAddress(ByteArray(4).also { i.readFully(it) }).hostAddress!!
                3 -> String(ByteArray(i.readUnsignedByte()).also { i.readFully(it) })
                4 -> InetAddress.getByAddress(ByteArray(16).also { i.readFully(it) }).hostAddress!!
                else -> return
            }
            val dport = i.readUnsignedShort()

            when (cmd) {
                1 -> tcpConnect(c, i, o, host, dport)
                3 -> udpAssociate(c, i, o)
                else -> reply(o, 7)
            }
        } catch (e: Exception) {
            if (e !is java.io.EOFException && e !is SocketException) {
                recordEvent("세션 예외 ${e.javaClass.simpleName}: ${e.message}")
                AppLog.e("srv", "세션 예외 ${e.javaClass.simpleName} ${e.message}")
            }
        } finally {
            activeConnections.decrementAndGet()
            activeSockets.remove(c)
            try { c.close() } catch (_: Exception) {}
            connectionLimit.release()
        }
    }

    private fun reply(o: OutputStream, code: Int) {
        o.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        o.flush()
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.isEmpty()) return false
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' } && (p.toIntOrNull() ?: 256) <= 255
        }
    }

    private fun isVirtualTunnelBytes(a: ByteArray): Boolean {
        if (a.size != 4) return false
        val b0 = a[0].toInt() and 255
        val b1 = a[1].toInt() and 255
        return (b0 == 100 && b1 in 64..127) || (b0 == 198 && b1 in 18..19)
    }

    private fun isVirtualTunnelIp(host: String): Boolean {
        if (host.isEmpty() || host.contains(':')) return false
        val parts = host.split('.')
        if (parts.size != 4) return false
        val b0 = parts[0].toIntOrNull() ?: return false
        val b1 = parts[1].toIntOrNull() ?: return false
        val b2 = parts[2].toIntOrNull() ?: return false
        val b3 = parts[3].toIntOrNull() ?: return false
        if (b0 !in 0..255 || b1 !in 0..255 || b2 !in 0..255 || b3 !in 0..255) return false
        return (b0 == 100 && b1 in 64..127) || (b0 == 198 && b1 in 18..19)
    }

    private fun resolveViaDoh(host: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        if (now < dohCooldownUntil) return emptyList()
        if (!dohLimit.tryAcquire(600, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            return emptyList()
        }
        var conn: HttpsURLConnection? = null
        return try {
            val q = URLEncoder.encode(host, "UTF-8")
            val url = URL("https://1.1.1.1/dns-query?name=$q&type=A")
            val c = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/dns-json")
                connectTimeout = 1000
                readTimeout = 1200
                useCaches = false
            }
            conn = c
            if (c.responseCode != 200) {
                if (++dohFailCount >= 3) dohCooldownUntil = System.currentTimeMillis() + 15_000L
                return emptyList()
            }
            val body = c.inputStream.bufferedReader().use { it.readText() }
            val json = org.json.JSONObject(body)
            val answers = json.optJSONArray("Answer") ?: return emptyList()
            val out = ArrayList<InetAddress>()
            for (idx in 0 until answers.length()) {
                val obj = answers.optJSONObject(idx) ?: continue
                if (obj.optInt("type", -1) != 1) continue
                val ip = obj.optString("data", "").trim()
                if (ip.isNotEmpty() && isIpLiteral(ip)) {
                    try {
                        out.add(InetAddress.getByName(ip))
                    } catch (_: Exception) {}
                }
            }
            if (out.isNotEmpty()) {
                dohFailCount = 0
                dohCooldownUntil = 0L
            }
            out
        } catch (_: Throwable) {
            if (++dohFailCount >= 3) dohCooldownUntil = System.currentTimeMillis() + 15_000L
            emptyList()
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
            dohLimit.release()
        }
    }

    private fun resolve(host: String): List<InetAddress> {
        if (isIpLiteral(host)) {
            return listOf(InetAddress.getByName(host))
        }
        val useDoh = try {
            FeatureFlags.isEnabled(App.instance, FeatureFlags.DNS_ENABLED)
        } catch (_: Throwable) {
            false
        }
        val cacheKey = "${if (useDoh) "doh" else "sys"}:$host"
        val now = System.currentTimeMillis()
        synchronized(dnsCache) {
            val cached = dnsCache[cacheKey]
            if (cached != null && cached.expiresAt > now) {
                return cached.addrs
            }
        }
        val negUntil = negDnsCache[cacheKey]
        if (negUntil != null && negUntil > now) {
            throw UnknownHostException(host)
        }

        val lock = dnsStripes[(cacheKey.hashCode() and 0x7FFFFFFF) % dnsStripes.size]
        synchronized(lock) {
            val now2 = System.currentTimeMillis()
            synchronized(dnsCache) {
                val cached = dnsCache[cacheKey]
                if (cached != null && cached.expiresAt > now2) {
                    return cached.addrs
                }
            }
            val neg2 = negDnsCache[cacheKey]
            if (neg2 != null && neg2 > now2) {
                throw UnknownHostException(host)
            }

            val dohAddrs = if (useDoh) resolveViaDoh(host) else emptyList()
            val list = try {
                if (dohAddrs.isNotEmpty()) {
                    dohAddrs
                } else {
                    InetAddress.getAllByName(host).sortedBy { if (it is Inet4Address) 0 else 1 }
                }
            } catch (e: UnknownHostException) {
                negDnsCache[cacheKey] = System.currentTimeMillis() + 10_000L
                if (negDnsCache.size > 1000) negDnsCache.clear()
                throw e
            }
            if (list.isNotEmpty()) {
                negDnsCache.remove(cacheKey)
                synchronized(dnsCache) {
                    dnsCache[cacheKey] = DnsEntry(list, System.currentTimeMillis() + 300_000L)
                }
            }
            return list
        }
    }

    private fun connectViaUpstream(upHost: String, upPort: Int, targetHost: String, dport: Int): Socket {
        if ((upHost == "127.0.0.1" || upHost == "localhost" || upHost == "0.0.0.0") && upPort == boundPort) {
            throw IllegalStateException("업스트림 포트($upPort)가 자기 자신과 충돌합니다")
        }
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(upHost, upPort), 5000)
            s.soTimeout = 10_000
            val ui = DataInputStream(s.getInputStream())
            val uo = s.getOutputStream()

            uo.write(byteArrayOf(5, 1, 0))
            uo.flush()
            val ver = ui.readUnsignedByte()
            val method = ui.readUnsignedByte()
            if (ver != 5 || method != 0) {
                throw Exception("업스트림 인증 실패($ver,$method)")
            }

            val req = ByteArrayOutputStream()
            req.write(5)
            req.write(1)
            req.write(0)
            if (isIpLiteral(targetHost)) {
                val ab = InetAddress.getByName(targetHost).address
                req.write(if (ab.size == 4) 1 else 4)
                req.write(ab)
            } else {
                val hb = targetHost.toByteArray(Charsets.UTF_8)
                if (hb.isEmpty() || hb.size > 255) throw Exception("호스트 길이 초과")
                req.write(3)
                req.write(hb.size)
                req.write(hb)
            }
            req.write(dport ushr 8)
            req.write(dport and 255)
            uo.write(req.toByteArray())
            uo.flush()

            val rv = ui.readUnsignedByte()
            val rr = ui.readUnsignedByte()
            ui.readUnsignedByte()
            val ratyp = ui.readUnsignedByte()
            when (ratyp) {
                1 -> ui.readFully(ByteArray(4))
                4 -> ui.readFully(ByteArray(16))
                3 -> ui.readFully(ByteArray(ui.readUnsignedByte()))
                else -> throw Exception("잘못된 업스트림 ATYP=$ratyp")
            }
            ui.readUnsignedShort()
            if (rv != 5 || rr != 0) {
                throw Exception("업스트림 CONNECT 거부($rr)")
            }
            s.soTimeout = 90_000
            return s
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun tcpConnect(c: Socket, i: InputStream, o: OutputStream, host: String, dport: Int) {
        var targetHost = host
        if (isVirtualTunnelIp(targetHost)) {
            val mapped = LocalDnsMap.resolveDomain(targetHost)
            if (mapped != null) {
                targetHost = mapped
            } else {
                reply(o, 5)
                return
            }
        }

        try {
            if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED)) {
                if (AdBlockFilterManager.isBlocked(targetHost)) {
                    AppLog.i("srv", "광고 TCP 차단: $targetHost:$dport")
                    reply(o, 2)
                    return
                }
            }
        } catch (_: Throwable) {}

        val useUpstream = try {
            UpstreamProxyManager.isEnabled(App.instance)
        } catch (_: Throwable) {
            false
        }

        var r: Socket? = null
        var err: Exception? = null
        val startTime = System.currentTimeMillis()
        if (useUpstream) {
            val upHost = UpstreamProxyManager.getHost(App.instance)
            val upPort = UpstreamProxyManager.getPort(App.instance)
            try {
                r = connectViaUpstream(upHost, upPort, targetHost, dport)
            } catch (e: Exception) {
                err = e
            }
        } else {
            try {
                val addrs = resolve(targetHost)
                val v4Only = addrs.filterIsInstance<Inet4Address>()
                val targets = if (v4Only.isNotEmpty()) v4Only.take(3) else addrs.take(3)

                for (a in targets) {
                    if (!running || System.currentTimeMillis() - startTime > 10000) {
                        err = Exception("전체 타임아웃 10초 초과")
                        break
                    }
                    val s = Socket()
                    try {
                        s.tcpNoDelay = true
                        s.keepAlive = true
                        s.connect(InetSocketAddress(a, dport), 4000)
                        s.soTimeout = 90_000
                        r = s
                        break
                    } catch (e: Exception) {
                        err = e
                        try { s.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) { err = e }
        }

        val rs = r
        if (rs == null) {
            val errKey = "$useUpstream:$targetHost:$dport:${err?.javaClass?.simpleName}"
            val nowErr = System.currentTimeMillis()
            val lastErrLog = errLogThrottle[errKey] ?: 0L
            if (nowErr - lastErrLog > 15_000L) {
                errLogThrottle[errKey] = nowErr
                if (errLogThrottle.size > 500) errLogThrottle.clear()
                val tagPrefix = if (useUpstream) "업스트림 CONNECT 실패" else "CONNECT 실패"
                recordEvent("$tagPrefix $targetHost:$dport ${err?.message ?: err?.javaClass?.simpleName}")
                AppLog.e("srv", "$tagPrefix $targetHost:$dport ${err?.message ?: err?.javaClass?.simpleName}")
            }
            reply(o, 5)
            return
        }
        activeTcp.incrementAndGet()
        activeSockets.add(rs)
        try {
            c.soTimeout = 90_000
            reply(o, 0)
            val remoteEndedCleanly = AtomicBoolean(false)
            val remoteErrored = AtomicBoolean(false)
            val t = thread(isDaemon = true) {
                try {
                    rs.getInputStream().copyTo(o, 65536)
                    remoteEndedCleanly.set(true)
                } catch (_: Exception) {
                    remoteErrored.set(true)
                } finally {
                    try { c.shutdownOutput() } catch (_: Exception) {}
                    if (remoteErrored.get()) {
                        try { c.close() } catch (_: Exception) {}
                    }
                }
            }
            var clientErrored = false
            try {
                i.copyTo(rs.getOutputStream(), 65536)
            } catch (_: Exception) {
                clientErrored = true
            }
            if (clientErrored || remoteErrored.get() || remoteEndedCleanly.get()) {
                try { rs.close() } catch (_: Exception) {}
                t.join(1500)
            } else {
                try { rs.shutdownOutput() } catch (_: Exception) {}
                t.join(10000)
            }
        } finally {
            activeTcp.decrementAndGet()
            activeSockets.remove(rs)
            try { rs.close() } catch (_: Exception) {}
        }
    }

    private fun sameAddress(a: InetAddress, b: InetAddress): Boolean {
        fun norm(addr: InetAddress): ByteArray {
            val bytes = addr.address
            if (bytes.size == 16 &&
                bytes.sliceArray(0..9).all { it.toInt() == 0 } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            ) {
                return bytes.sliceArray(12..15)
            }
            return bytes
        }
        return norm(a).contentEquals(norm(b))
    }

    private fun udpAssociate(c: Socket, i: InputStream, o: OutputStream) {
        val useUpstream = try {
            UpstreamProxyManager.isEnabled(App.instance)
        } catch (_: Throwable) {
            false
        }
        if (useUpstream) {
            val upHost = UpstreamProxyManager.getHost(App.instance)
            val upPort = UpstreamProxyManager.getPort(App.instance)
            udpAssociateViaUpstream(c, i, o, upHost, upPort)
            return
        }
        val us = DatagramSocket(0)
        activeUdp.incrementAndGet()
        activeDatagrams.add(us)
        try { us.soTimeout = 15000 } catch (_: Exception) {}
        try { c.soTimeout = 15000 } catch (_: Exception) {}

        val rawLocal = c.localAddress.address
        val bnd = if (rawLocal.size == 16 &&
            rawLocal.sliceArray(0..9).all { it.toInt() == 0 } &&
            rawLocal[10] == 0xFF.toByte() && rawLocal[11] == 0xFF.toByte()
        ) rawLocal.sliceArray(12..15) else rawLocal
        val rep = ByteArrayOutputStream()
        rep.write(byteArrayOf(5, 0, 0, if (bnd.size == 4) 1 else 4))
        rep.write(bnd)
        rep.write(us.localPort ushr 8)
        rep.write(us.localPort and 255)
        o.write(rep.toByteArray())
        o.flush()

        val clientAddr: InetAddress = c.inetAddress
        val lastActive = AtomicLong(System.currentTimeMillis())
        thread(isDaemon = true) {
            val hdr = 22
            val buf = ByteArray(65535 + hdr)
            val p = DatagramPacket(buf, hdr, buf.size - hdr)
            val sp = DatagramPacket(buf, 0)
            var clientPort = -1
            try {
                while (running && !us.isClosed) {
                    p.setData(buf, hdr, buf.size - hdr)
                    try {
                        us.receive(p)
                        lastActive.set(System.currentTimeMillis())
                    } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastActive.get() > 25000) break
                        continue
                    }

                    val len = p.length
                    val end = hdr + len
                    if (sameAddress(p.address, clientAddr) && (clientPort == -1 || p.port == clientPort)) {
                        clientPort = p.port
                        if (len < 10 || buf[hdr + 2].toInt() != 0) continue
                        var idx = hdr + 3
                        if (idx >= end) continue
                        val at = buf[idx++].toInt() and 255
                        val dst: InetAddress = when (at) {
                            1 -> {
                                if (idx + 6 > end) continue
                                val a = buf.copyOfRange(idx, idx + 4)
                                idx += 4
                                if (isVirtualTunnelBytes(a)) {
                                    val mapped = LocalDnsMap.resolveDomainBytes(a) ?: continue
                                    try {
                                        if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED) &&
                                            AdBlockFilterManager.isBlocked(mapped)) {
                                            AppLog.i("srv", "광고 UDP 차단: $mapped")
                                            continue
                                        }
                                    } catch (_: Throwable) {}
                                    try { resolve(mapped).first() } catch (_: Exception) { continue }
                                } else {
                                    InetAddress.getByAddress(a)
                                }
                            }
                            4 -> {
                                if (idx + 18 > end) continue
                                val a = buf.copyOfRange(idx, idx + 16)
                                idx += 16
                                InetAddress.getByAddress(a)
                            }
                            3 -> {
                                if (idx + 1 > end) continue
                                val l = buf[idx++].toInt() and 255
                                if (idx + l + 2 > end) continue
                                val h = String(buf, idx, l)
                                idx += l
                                try {
                                    if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED)) {
                                        if (AdBlockFilterManager.isBlocked(h)) {
                                            AppLog.i("srv", "광고 UDP 차단: $h")
                                            continue
                                        }
                                    }
                                } catch (_: Throwable) {}
                                try { resolve(h).first() } catch (_: Exception) { continue }
                            }
                            else -> continue
                        }
                        if (idx + 2 > end) continue
                        val dp = ((buf[idx].toInt() and 255) shl 8) or (buf[idx + 1].toInt() and 255)
                        idx += 2
                        sp.setData(buf, idx, end - idx)
                        sp.address = dst
                        sp.port = dp
                        us.send(sp)
                    } else if (clientPort != -1) {
                        val a = p.address.address
                        val hl = 4 + a.size + 2
                        if (hl > hdr || len > buf.size - hdr) continue
                        val st = hdr - hl
                        buf[st] = 0; buf[st + 1] = 0; buf[st + 2] = 0
                        buf[st + 3] = (if (a.size == 4) 1 else 4).toByte()
                        System.arraycopy(a, 0, buf, st + 4, a.size)
                        buf[st + 4 + a.size] = (p.port ushr 8).toByte()
                        buf[st + 5 + a.size] = (p.port and 255).toByte()
                        sp.setData(buf, st, hl + len)
                        sp.address = clientAddr
                        sp.port = clientPort
                        us.send(sp)
                    }
                }
            } catch (_: Exception) {
            } finally {
                activeDatagrams.remove(us)
                try { us.close() } catch (_: Exception) {}
                // UDP 릴레이 종료 시 TCP 제어 소켓도 즉시 닫아 세마포어/스레드 누수 방지
                try { c.close() } catch (_: Exception) {}
            }
        }
        try {
            while (running && !us.isClosed) {
                try {
                    if (i.read() < 0) break
                } catch (_: SocketTimeoutException) {
                    if (us.isClosed || System.currentTimeMillis() - lastActive.get() > 30000) break
                }
            }
        } catch (_: Exception) {
        } finally {
            activeUdp.decrementAndGet()
            activeDatagrams.remove(us)
            try { us.close() } catch (_: Exception) {}
        }
    }

    private fun udpAssociateViaUpstream(
        c: Socket,
        i: InputStream,
        o: OutputStream,
        upHost: String,
        upPort: Int
    ) {
        if ((upHost == "127.0.0.1" || upHost == "localhost" || upHost == "0.0.0.0") && upPort == boundPort) {
            recordEvent("업스트림 UDP 자기참조 차단: $upHost:$upPort")
            reply(o, 5)
            return
        }
        var uc: Socket? = null
        try {
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.keepAlive = true
            sock.connect(InetSocketAddress(upHost, upPort), 4000)
            sock.soTimeout = 15_000
            uc = sock

            val ui = DataInputStream(sock.getInputStream())
            val uo = sock.getOutputStream()
            uo.write(byteArrayOf(5, 1, 0))
            uo.flush()
            val ver = ui.readUnsignedByte()
            val method = ui.readUnsignedByte()
            if (ver != 5 || method != 0) {
                throw Exception("업스트림 인증 실패($ver,$method)")
            }

            uo.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            uo.flush()
            val rv = ui.readUnsignedByte()
            val rr = ui.readUnsignedByte()
            ui.readUnsignedByte()
            val ratyp = ui.readUnsignedByte()
            val rbndBytes = when (ratyp) {
                1 -> ByteArray(4).also { ui.readFully(it) }
                4 -> ByteArray(16).also { ui.readFully(it) }
                3 -> ByteArray(ui.readUnsignedByte()).also { ui.readFully(it) }
                else -> throw Exception("잘못된 업스트림 BND ATYP=$ratyp")
            }
            val rbndPort = ui.readUnsignedShort()
            if (rv != 5 || rr != 0 || rbndPort <= 0) {
                throw Exception("업스트림 UDP_ASSOCIATE 거부($rr)")
            }
            val upRelayAddr = if (ratyp == 3) {
                InetAddress.getByName(String(rbndBytes, Charsets.UTF_8))
            } else {
                val rawAddr = InetAddress.getByAddress(rbndBytes)
                if (rawAddr.isAnyLocalAddress) InetAddress.getByName(upHost) else rawAddr
            }

            val us = DatagramSocket(0)
            val upUs = DatagramSocket(0)
            activeUdp.incrementAndGet()
            activeDatagrams.add(us)
            activeDatagrams.add(upUs)
            try { us.soTimeout = 15_000 } catch (_: Exception) {}
            try { upUs.soTimeout = 15_000 } catch (_: Exception) {}
            try { c.soTimeout = 15_000 } catch (_: Exception) {}

            val rawLocal = c.localAddress.address
            val bnd = if (rawLocal.size == 16 &&
                rawLocal.sliceArray(0..9).all { it.toInt() == 0 } &&
                rawLocal[10] == 0xFF.toByte() && rawLocal[11] == 0xFF.toByte()
            ) rawLocal.sliceArray(12..15) else rawLocal
            val rep = ByteArrayOutputStream()
            rep.write(byteArrayOf(5, 0, 0, if (bnd.size == 4) 1 else 4))
            rep.write(bnd)
            rep.write(us.localPort ushr 8)
            rep.write(us.localPort and 255)
            o.write(rep.toByteArray())
            o.flush()

            val clientAddr: InetAddress = c.inetAddress
            val clientPort = AtomicInteger(-1)
            val lastActive = AtomicLong(System.currentTimeMillis())

            // 클라이언트 -> 업스트림 SOCKS5 UDP 릴레이
            thread(isDaemon = true) {
                val buf = ByteArray(65535 + 260)
                val p = DatagramPacket(buf, buf.size)
                val sp = DatagramPacket(buf, 0)
                try {
                    while (running && !us.isClosed && !upUs.isClosed) {
                        p.setData(buf, 0, buf.size)
                        try {
                            us.receive(p)
                            lastActive.set(System.currentTimeMillis())
                        } catch (_: SocketTimeoutException) {
                            if (System.currentTimeMillis() - lastActive.get() > 25_000) break
                            continue
                        }
                        val prevPort = clientPort.get()
                        if (!sameAddress(p.address, clientAddr) || (prevPort != -1 && p.port != prevPort)) continue
                        if (prevPort == -1) clientPort.set(p.port)

                        val len = p.length
                        if (len < 10 || buf[2].toInt() != 0) continue

                        var idx = 3
                        val at = buf[idx++].toInt() and 255
                        var forwardBuf = buf
                        var forwardLen = len
                        when (at) {
                            1 -> {
                                if (idx + 6 > len) continue
                                val a = buf.copyOfRange(idx, idx + 4)
                                idx += 4
                                if (isVirtualTunnelBytes(a)) {
                                    val mapped = LocalDnsMap.resolveDomainBytes(a) ?: continue
                                    try {
                                        if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED) &&
                                            AdBlockFilterManager.isBlocked(mapped)) {
                                            AppLog.i("srv", "광고 UDP 차단: $mapped")
                                            continue
                                        }
                                    } catch (_: Throwable) {}
                                    val hb = mapped.toByteArray(Charsets.UTF_8)
                                    if (hb.isEmpty() || hb.size > 255) continue
                                    val portHi = buf[idx]
                                    val portLo = buf[idx + 1]
                                    val payloadOff = idx + 2
                                    val payloadLen = len - payloadOff
                                    val out = ByteArray(4 + 1 + hb.size + 2 + payloadLen)
                                    out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 3
                                    out[4] = hb.size.toByte()
                                    System.arraycopy(hb, 0, out, 5, hb.size)
                                    out[5 + hb.size] = portHi
                                    out[6 + hb.size] = portLo
                                    System.arraycopy(buf, payloadOff, out, 7 + hb.size, payloadLen)
                                    forwardBuf = out
                                    forwardLen = out.size
                                }
                            }
                            3 -> {
                                if (idx + 1 > len) continue
                                val l = buf[idx++].toInt() and 255
                                if (idx + l + 2 > len) continue
                                val h = String(buf, idx, l)
                                try {
                                    if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED) &&
                                        AdBlockFilterManager.isBlocked(h)) {
                                        AppLog.i("srv", "광고 UDP 차단: $h")
                                        continue
                                    }
                                } catch (_: Throwable) {}
                            }
                            4 -> {
                                if (idx + 18 > len) continue
                            }
                            else -> continue
                        }
                        sp.setData(forwardBuf, 0, forwardLen)
                        sp.address = upRelayAddr
                        sp.port = rbndPort
                        upUs.send(sp)
                    }
                } catch (_: Exception) {
                } finally {
                    try { us.close() } catch (_: Exception) {}
                    try { upUs.close() } catch (_: Exception) {}
                    try { sock.close() } catch (_: Exception) {}
                    try { c.close() } catch (_: Exception) {}
                }
            }

            // 업스트림 -> 클라이언트 SOCKS5 UDP 릴레이
            thread(isDaemon = true) {
                val buf = ByteArray(65535 + 260)
                val p = DatagramPacket(buf, buf.size)
                val sp = DatagramPacket(buf, 0)
                try {
                    while (running && !us.isClosed && !upUs.isClosed) {
                        p.setData(buf, 0, buf.size)
                        try {
                            upUs.receive(p)
                            lastActive.set(System.currentTimeMillis())
                        } catch (_: SocketTimeoutException) {
                            if (System.currentTimeMillis() - lastActive.get() > 25_000) break
                            continue
                        }
                        val cPort = clientPort.get()
                        if (cPort == -1) continue
                        val len = p.length
                        if (len < 10 || buf[2].toInt() != 0) continue

                        var outBuf = buf
                        var outLen = len
                        val at = buf[3].toInt() and 255
                        if (at == 3 && len > 6) {
                            val l = buf[4].toInt() and 255
                            if (5 + l + 2 <= len) {
                                val domain = String(buf, 5, l, Charsets.UTF_8)
                                val vIp = LocalDnsMap.findIpBytes(domain)
                                if (vIp != null) {
                                    val payloadOff = 5 + l + 2
                                    val payloadLen = len - payloadOff
                                    val out = ByteArray(4 + 4 + 2 + payloadLen)
                                    out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1
                                    System.arraycopy(vIp, 0, out, 4, 4)
                                    out[8] = buf[5 + l]
                                    out[9] = buf[6 + l]
                                    System.arraycopy(buf, payloadOff, out, 10, payloadLen)
                                    outBuf = out
                                    outLen = out.size
                                }
                            }
                        }
                        sp.setData(outBuf, 0, outLen)
                        sp.address = clientAddr
                        sp.port = cPort
                        us.send(sp)
                    }
                } catch (_: Exception) {
                } finally {
                    try { us.close() } catch (_: Exception) {}
                    try { upUs.close() } catch (_: Exception) {}
                    try { sock.close() } catch (_: Exception) {}
                    try { c.close() } catch (_: Exception) {}
                }
            }

            try {
                while (running && !us.isClosed && !upUs.isClosed) {
                    try {
                        if (i.read() < 0) break
                    } catch (_: SocketTimeoutException) {
                        if (us.isClosed || upUs.isClosed || System.currentTimeMillis() - lastActive.get() > 30_000) break
                    }
                }
            } catch (_: Exception) {
            } finally {
                activeUdp.decrementAndGet()
                activeDatagrams.remove(us)
                activeDatagrams.remove(upUs)
                try { us.close() } catch (_: Exception) {}
                try { upUs.close() } catch (_: Exception) {}
                try { sock.close() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            val errKey = "up-udp:$upHost:$upPort:${e.javaClass.simpleName}"
            val nowErr = System.currentTimeMillis()
            val lastErrLog = errLogThrottle[errKey] ?: 0L
            if (nowErr - lastErrLog > 15_000L) {
                errLogThrottle[errKey] = nowErr
                if (errLogThrottle.size > 500) errLogThrottle.clear()
                recordEvent("업스트림 UDP 실패 $upHost:$upPort ${e.message ?: e.javaClass.simpleName}")
                AppLog.e("srv", "업스트림 UDP 실패 $upHost:$upPort", e)
            }
            try { uc?.close() } catch (_: Exception) {}
            try { reply(o, 5) } catch (_: Exception) {}
        }
    }
}
EOF_MYINTERNET_FILE_10
echo "Updated: app/src/main/java/com/myinternet/share/Socks5Server.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/AdBlockFilterManager.kt")"
cat <<'EOF_MYINTERNET_FILE_11' > "app/src/main/java/com/myinternet/share/AdBlockFilterManager.kt"
package com.myinternet.share

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

object AdBlockFilterManager {
    private val blockedDomains = ConcurrentHashMap.newKeySet<String>()
    private val whitelist = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loaded = false

    // ★ 게임사 키워드 (자동 화이트리스트)
    private val gameKeywords = listOf(
        "netmarble", "nexon", "ncsoft", "nhn", "kakao", "smilegate",
        "gamewith", "unity3d", "pubg", "supercell",
        "roblox", "mihoyo", "hoyoverse", "krafton", "gravity", "linecorp",
        "plaync", "pearlabyss", "wemade", "neowiz", "com2us",
        "gamevil", "devsisters", "riot", "epicgames",
        "tencent", "netease", "bandai", "sega", "square-enix", "capcom",
        "steam", "playstation", "nintendo", "xboxlive", "battle.net"
    )

    fun load(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                context.assets.open("adguard_dns_filter.txt").bufferedReader().useLines { lines ->
                    lines.forEach { rawLine ->
                        val trimmed = rawLine.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("!") || trimmed.startsWith("#") || trimmed.startsWith("@@")) {
                            return@forEach
                        }
                        val noComment = trimmed.substringBefore('#').trim()
                        val parts = noComment.split(Regex("\\s+"))
                        val domain = when {
                            parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1") -> parts[1]
                            noComment.startsWith("||") -> {
                                val body = noComment.removePrefix("||")
                                    .substringBefore('^')
                                    .substringBefore('$')
                                    .trim()
                                if (body.contains('/') || body.contains('*')) null else body
                            }
                            else -> null
                        }
                        if (!domain.isNullOrBlank() && domain != "localhost" && domain.contains('.')) {
                            blockedDomains.add(domain.lowercase())
                        }
                    }
                }
                context.getSharedPreferences("adblock_whitelist", Context.MODE_PRIVATE)
                    .getStringSet("domains", emptySet())
                    ?.forEach { whitelist.add(it.lowercase()) }
                loaded = true
                AppLog.i("adblock", "AdGuard: ${blockedDomains.size}개 차단 / ${whitelist.size}개 허용")
            } catch (t: Throwable) {
                AppLog.e("adblock", "필터 로드 실패", t)
            }
        }
    }

    fun isBlocked(domain: String): Boolean {
        val d = domain.lowercase()
        if (isWhitelisted(d)) return false
        if (gameKeywords.any { d.contains(it) }) {
            addToWhitelist(d)
            AppLog.i("adblock", "게임 자동 허용: $d")
            return false
        }
        if (blockedDomains.contains(d)) return true
        var idx = d.indexOf('.')
        while (idx > 0) {
            if (blockedDomains.contains(d.substring(idx + 1))) return true
            idx = d.indexOf('.', idx + 1)
        }
        return false
    }

    private fun isWhitelisted(domain: String): Boolean {
        if (whitelist.contains(domain)) return true
        var idx = domain.indexOf('.')
        while (idx > 0) {
            if (whitelist.contains(domain.substring(idx + 1))) return true
            idx = domain.indexOf('.', idx + 1)
        }
        return false
    }

    fun addToWhitelist(domain: String) {
        val d = domain.lowercase()
        if (whitelist.add(d)) {
            try {
                App.instance.getSharedPreferences("adblock_whitelist", Context.MODE_PRIVATE)
                    .edit().putStringSet("domains", HashSet(whitelist)).apply()
            } catch (_: Throwable) {}
        }
    }

    fun whitelistSize(): Int = whitelist.size
    fun size(): Int = blockedDomains.size
}
EOF_MYINTERNET_FILE_11
echo "Updated: app/src/main/java/com/myinternet/share/AdBlockFilterManager.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/NetUtil.kt")"
cat <<'EOF_MYINTERNET_FILE_12' > "app/src/main/java/com/myinternet/share/NetUtil.kt"
package com.myinternet.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.File
import java.net.Inet4Address

object NetUtil {
    const val FALLBACK = "192.168.43.1"

    fun serverHostFromNetwork(ctx: Context, network: Network): String {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val lp = cm.getLinkProperties(network) ?: return serverHost(ctx)
            for (r in lp.routes) {
                val g = r.gateway
                if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress!!
            }
            for (la in lp.linkAddresses) {
                val a = la.address
                if (a is Inet4Address && !a.isLoopbackAddress) {
                    val b = a.address
                    return "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.1"
                }
            }
        } catch (_: Throwable) {}
        return serverHost(ctx)
    }

    fun serverHost(ctx: Context): String {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (r in lp.routes) {
                    val g = r.gateway
                    if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress!!
                }
                for (la in lp.linkAddresses) {
                    val a = la.address
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val b = a.address
                        return "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.1"
                    }
                }
            }
        } catch (_: Throwable) {}
        return FALLBACK
    }

    fun saveWgConf(ctx: Context, conf: String) {
        File(ctx.filesDir, "wg.conf").writeText(conf)
    }

    fun loadWgConf(ctx: Context): String {
        val f = File(ctx.filesDir, "wg.conf")
        return if (f.exists()) f.readText() else ""
    }
}
EOF_MYINTERNET_FILE_12
echo "Updated: app/src/main/java/com/myinternet/share/NetUtil.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/Socks5Test.kt")"
cat <<'EOF_MYINTERNET_FILE_13' > "app/src/main/java/com/myinternet/share/Socks5Test.kt"
package com.myinternet.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStreamReader
import java.net.*
import javax.net.SocketFactory

object Socks5Test {
    private fun getWifiSocketFactory(ctx: Context): SocketFactory? {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return n.socketFactory
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    fun tcp(ctx: Context?, host: String, port: Int): String {
        var s: Socket? = null
        return try {
            val factory = ctx?.let { getWifiSocketFactory(it) }
            val sock: Socket = factory?.createSocket() ?: Socket()
            s = sock
            sock.connect(InetSocketAddress(host, port), 5000)
            sock.soTimeout = 5000
            val o = sock.getOutputStream()
            val i = DataInputStream(sock.getInputStream())
            o.write(byteArrayOf(5, 1, 0))
            o.flush()
            val r = ByteArray(2)
            i.readFully(r)
            if (r[0].toInt() != 5 || r[1].toInt() != 0) return "핸드셰이크 실패"
            o.write(byteArrayOf(5, 1, 0, 1, 1, 1, 1, 1, 0, 80))
            o.flush()
            val rep = ByteArray(10)
            i.readFully(rep)
            if (rep[1].toInt() != 0) return "CONNECT 실패 코드 ${rep[1]}"
            o.write("HEAD / HTTP/1.0\r\nHost: 1.1.1.1\r\n\r\n".toByteArray())
            o.flush()
            val line = BufferedReader(InputStreamReader(i)).readLine()
            "OK ($line)"
        } catch (e: Exception) {
            "실패: ${e.javaClass.simpleName} ${e.message}"
        } finally {
            try { s?.close() } catch (_: Exception) {}
        }
    }

    fun udp(ctx: Context?, host: String, port: Int): String {
        var s: Socket? = null
        var ds: DatagramSocket? = null
        return try {
            val factory = ctx?.let { getWifiSocketFactory(it) }
            val sock: Socket = factory?.createSocket() ?: Socket()
            s = sock
            sock.connect(InetSocketAddress(host, port), 5000)
            sock.soTimeout = 5000
            val o = sock.getOutputStream()
            val i = DataInputStream(sock.getInputStream())
            o.write(byteArrayOf(5, 1, 0))
            o.flush()
            val r = ByteArray(2)
            i.readFully(r)
            o.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            o.flush()
            val rep = ByteArray(10)
            i.readFully(rep)
            if (rep[1].toInt() != 0) return "ASSOCIATE 실패 코드 ${rep[1]}"
            val up = ((rep[8].toInt() and 255) shl 8) or (rep[9].toInt() and 255)
            val dns = byteArrayOf(
                0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0,
                7, 101, 120, 97, 109, 112, 108, 101, 3, 99, 111, 109, 0, 0, 1, 0, 1
            )
            val hdr = byteArrayOf(0, 0, 0, 1, 8, 8, 8, 8, 0, 53)
            val pkt = hdr + dns
            ds = DatagramSocket()
            try {
                if (ctx != null) {
                    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                    for (n in cm.allNetworks) {
                        val caps = cm.getNetworkCapabilities(n) ?: continue
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            n.bindSocket(ds)
                            break
                        }
                    }
                }
            } catch (_: Throwable) {}
            ds.soTimeout = 4000
            ds.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(host), up))
            val buf = ByteArray(2048)
            val rp = DatagramPacket(buf, buf.size)
            ds.receive(rp)
            "OK (응답 ${rp.length}바이트)"
        } catch (e: Exception) {
            "실패: ${e.javaClass.simpleName} ${e.message}"
        } finally {
            try { s?.close() } catch (_: Exception) {}
            try { ds?.close() } catch (_: Exception) {}
        }
    }
}
EOF_MYINTERNET_FILE_13
echo "Updated: app/src/main/java/com/myinternet/share/Socks5Test.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/LocalHotspot.kt")"
cat <<'EOF_MYINTERNET_FILE_14' > "app/src/main/java/com/myinternet/share/LocalHotspot.kt"
package com.myinternet.share

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper

object LocalHotspot {
    @Volatile var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile var ssid = ""
    @Volatile var pass = ""
    @Volatile var sec = "WPA"
    @Volatile var state = "중지"
    @Volatile private var isStarting = false
    @Volatile private var stopRequested = false
    @Volatile private var onStoppedCallback: (() -> Unit)? = null

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun start(context: Context, onStoppedUi: (() -> Unit)? = null, onDone: (Boolean) -> Unit) {
        onStoppedCallback = onStoppedUi
        val ctx = context.applicationContext
        if (reservation != null) {
            onDone(true)
            return
        }
        if (isStarting) {
            onDone(false)
            return
        }
        isStarting = true
        stopRequested = false
        val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        state = "시작 중"
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    isStarting = false
                    if (stopRequested) {
                        try { r.close() } catch (_: Throwable) {}
                        state = "중지"
                        Handler(Looper.getMainLooper()).post { onDone(false) }
                        return
                    }
                    reservation = r
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            val c = r.softApConfiguration
                            ssid = c.ssid ?: ""
                            pass = c.passphrase ?: ""
                            sec = if (c.securityType == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE) "SAE" else "WPA"
                        } else {
                            val c = r.wifiConfiguration
                            ssid = c?.SSID ?: ""
                            pass = c?.preSharedKey ?: ""
                        }
                    } catch (t: Throwable) {
                        AppLog.e("hotspot", "설정 읽기 실패", t)
                    }
                    state = "실행 중"
                    AppLog.i("hotspot", "로컬 핫스팟 시작 ssid=$ssid")
                    Handler(Looper.getMainLooper()).post { onDone(true) }
                }

                override fun onStopped() {
                    isStarting = false
                    reservation = null
                    state = "중지"
                    ssid = ""
                    pass = ""
                    AppLog.i("hotspot", "로컬 핫스팟 중지됨")
                    Handler(Looper.getMainLooper()).post { onStoppedCallback?.invoke() }
                }

                override fun onFailed(reason: Int) {
                    isStarting = false
                    reservation = null
                    state = "실패(코드 $reason)"
                    AppLog.e("hotspot", "로컬 핫스팟 실패 reason=$reason")
                    Handler(Looper.getMainLooper()).post { onDone(false) }
                }
            }, Handler(Looper.getMainLooper()))
        } catch (t: Throwable) {
            isStarting = false
            state = "예외: ${t.javaClass.simpleName}"
            AppLog.e("hotspot", "startLocalOnlyHotspot 예외", t)
            Handler(Looper.getMainLooper()).post { onDone(false) }
        }
    }

    fun stop() {
        stopRequested = true
        isStarting = false
        onStoppedCallback = null
        try { reservation?.close() } catch (_: Throwable) {}
        reservation = null
        ssid = ""
        pass = ""
        state = "중지"
        AppLog.i("hotspot", "로컬 핫스팟 중지 요청")
    }
}
EOF_MYINTERNET_FILE_14
echo "Updated: app/src/main/java/com/myinternet/share/LocalHotspot.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/AppLog.kt")"
cat <<'EOF_MYINTERNET_FILE_15' > "app/src/main/java/com/myinternet/share/AppLog.kt"
package com.myinternet.share

import android.content.Context
import android.os.Build
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AppLog {
    private var file: File? = null
    private var appCtx: Context? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private const val MAX = 400_000L
    const val DIAG_PORT = 19819

    private val fileLock = Any()
    @Volatile private var diagStarted = false
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AppLog-IO").apply { isDaemon = true }
    }

    fun init(ctx: Context) {
        synchronized(this) {
            appCtx = ctx.applicationContext
            if (file == null) file = File(ctx.applicationContext.filesDir, "app.log")
            if (!diagStarted) {
                diagStarted = true
                startDiagServer()
            }
        }
    }

    private fun startDiagServer() {
        val t = Thread({
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), DIAG_PORT))
                }
                while (!Thread.currentThread().isInterrupted) {
                    val sock = try { ss.accept() } catch (_: Throwable) { break }
                    Thread({
                        try {
                            sock.soTimeout = 1500
                            val r = sock.getInputStream().bufferedReader()
                            while (true) {
                                val line = r.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val body = buildDiagReport().toByteArray(Charsets.UTF_8)
                            val hdr = ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/plain; charset=utf-8\r\n" +
                                "Content-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                            val os = sock.getOutputStream()
                            os.write(hdr)
                            os.write(body)
                            os.flush()
                        } catch (_: Throwable) {
                        } finally {
                            try { sock.close() } catch (_: Throwable) {}
                        }
                    }, "AppLog-DiagClient").apply { isDaemon = true }.start()
                }
            } catch (_: Throwable) {
            } finally {
                try { ss?.close() } catch (_: Throwable) {}
            }
        }, "AppLog-Diag")
        t.isDaemon = true
        t.start()
    }

    fun buildDiagReport(): String {
        val sb = StringBuilder()
        sb.append("pid=").append(android.os.Process.myPid())
            .append(" sdk=").append(Build.VERSION.SDK_INT).append('\n')
        sb.append("vpn: running=").append(BraveVPNService.running)
            .append(" mode=").append(BraveVPNService.currentActiveMode.ifEmpty { "-" })
            .append(" lastError=").append(BraveVPNService.lastError.ifEmpty { "-" }).append('\n')
        val stats = BraveVPNService.getStatsSafe()
        if (stats != null && stats.size >= 4) {
            sb.append("hev.stats: tx=").append(stats[1]).append("B rx=").append(stats[3]).append("B\n")
        } else {
            sb.append("hev.stats: -\n")
        }
        sb.append("localSocks: ").append(BraveVPNService.localSocksInstance?.diagSummary() ?: "-").append('\n')
        sb.append("bridge: ").append(BraveVPNService.activeBridge?.diagSummary() ?: "-")
            .append(" localDnsMap=").append(LocalDnsMap.size()).append('\n')
        sb.append("server: running=").append(ServerService.running)
            .append(" port=").append(ServerService.PORT)
            .append(" clients=").append(ServerService.activeClientCount).append('\n')
        sb.append("wireguard: running=").append(WireGuardService.running)
            .append(" lastError=").append(WireGuardService.lastError.ifEmpty { "-" }).append('\n')
        sb.append("xray: running=").append(XrayService.running)
            .append(" profile=").append(XrayService.activeProfileName.ifEmpty { "-" })
            .append(" lastError=").append(XrayService.lastError.ifEmpty { "-" }).append('\n')

        val ctx = appCtx
        if (ctx != null) {
            sb.append("firewall: ").append(FirewallManager.summaryText(ctx)).append('\n')
            sb.append("tracker: screenActive=").append(ForegroundAppTracker.isScreenActive)
                .append(" usageAccess=").append(ForegroundAppTracker.hasUsageAccess(ctx))
                .append(" batteryOptIgnored=").append(ForegroundAppTracker.isBatteryOptimizationIgnored(ctx))
                .append(" fgPkg=").append(ForegroundAppTracker.currentForegroundPkg ?: "-")
                .append(" fgUid=").append(ForegroundAppTracker.currentForegroundUid).append('\n')
            sb.append("adblock: blocked=").append(AdBlockFilterManager.size())
                .append(" whitelist=").append(AdBlockFilterManager.whitelistSize()).append('\n')
            sb.append("upstream: ").append(UpstreamProxyManager.summaryText(ctx)).append('\n')
        }

        val hevTail = if (ctx != null) {
            try {
                val hf = File(ctx.filesDir, "hev.log")
                if (hf.exists()) {
                    synchronized(fileLock) { hf.readText() }.lineSequence().toList().takeLast(15).joinToString("\n")
                } else "(hev.log 없음)"
            } catch (t: Throwable) { "(hev.log 오류: ${t.message})" }
        } else "-"

        val tail = try {
            val f = file
            if (f != null && f.exists()) {
                synchronized(fileLock) { f.readText() }.lineSequence().toList().takeLast(20).joinToString("\n")
            } else "(app.log 없음)"
        } catch (t: Throwable) { "(app.log 오류: ${t.message})" }

        sb.append("\n--- recent dns (up/down) ---\n")
            .append(BraveVPNService.activeBridge?.recentDnsTrace() ?: "(bridge 없음)")
        sb.append("\n\n--- socks5 events ---\n")
            .append(BraveVPNService.localSocksInstance?.recentEventsSummary() ?: "-")
        sb.append("\n\n--- hev.log tail (15) ---\n").append(hevTail)
        sb.append("\n\n--- recent errors ---\n").append(extractErrorSummary(tail, hevTail))
        sb.append("\n\n--- app.log tail (20) ---\n").append(tail).append('\n')
        return sb.toString()
    }

    fun log(level: String, tag: String, msg: String, t: Throwable? = null) {
        android.util.Log.println(if (level == "E") android.util.Log.ERROR else android.util.Log.INFO, "MI-$tag", msg)
        val f = file ?: return
        val timestamp = fmt.format(Date())
        val trace = if (t != null) android.util.Log.getStackTraceString(t) else null

        ioExecutor.execute {
            synchronized(fileLock) {
                try {
                    if (f.length() > MAX) {
                        val txt = f.readText()
                        f.writeText(txt.takeLast((MAX / 2).toInt()))
                    }
                    val sb = StringBuilder()
                    sb.append(timestamp).append(' ').append(level).append('/').append(tag).append(": ").append(msg).append('\n')
                    if (trace != null) sb.append(trace).append('\n')
                    f.appendText(sb.toString())
                } catch (_: Exception) {}
            }
        }
    }

    fun i(tag: String, msg: String) = log("I", tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) = log("E", tag, msg, t)

    fun readFile(ctx: Context, name: String): String = synchronized(fileLock) {
        try {
            val f = File(ctx.filesDir, name)
            if (f.exists()) f.readText() else "(없음)"
        } catch (e: Exception) { "(읽기 실패: ${e.message})" }
    }

    private fun runCmdWithTimeout(cmd: Array<String>): String {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(cmd)
            Thread { try { p.errorStream.bufferedReader().readText() } catch (_: Exception) {} }.start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(3, TimeUnit.SECONDS)
            out
        } catch (e: Exception) {
            "(실행 실패: ${e.message})"
        } finally {
            try { p?.destroy() } catch (_: Exception) {}
        }
    }

    private val noiseMarkers = arrayOf(
        "VRI[", "BLASTBufferQueue", "HWUI", "TDesigner", "LiveIconUtils",
        "AppIconSolution", "Kumiho", "AbsListView", "InputTransport",
        "InputMethod", "Insets", "ImeFocusController", "ImeTracker",
        "Choreographer", "BBA2", "vendor.perf.ems.egg", "GSC",
        "ScrollView", "Surface (", "ViewRootImpl", "CompatibilityInfo",
        "NativeTurbo", "DecorView", "WindowOnBackDispatcher", "ResourcesManager",
        "OpenGLRenderer", "Adreno", "Mali", "BufferQueue", "Toast"
    )

    private fun isNoiseLine(line: String): Boolean {
        for (m in noiseMarkers) {
            if (line.contains(m)) return true
        }
        return false
    }

    fun readLogcat(): String = runCmdWithTimeout(arrayOf("logcat", "-d", "-v", "time", "-t", "800"))

    fun readLogcatFiltered(): String {
        val raw = runCmdWithTimeout(arrayOf("logcat", "-d", "-v", "time", "-t", "1500"))
        if (raw.startsWith("(실행 실패")) return raw
        val filtered = raw.lineSequence()
            .filter { line ->
                line.isNotBlank() && !isNoiseLine(line) && (
                    line.contains("MI-") ||
                    line.contains(" E/") ||
                    line.startsWith("E/") ||
                    line.contains(" F/") ||
                    line.startsWith("F/") ||
                    line.contains("AndroidRuntime") ||
                    line.contains("FATAL EXCEPTION") ||
                    line.contains("Caused by:")
                )
            }
            .toList()
        return if (filtered.isEmpty()) "(핵심 로그 또는 에러 없음)" else filtered.takeLast(400).joinToString("\n")
    }

    fun extractErrorSummary(vararg sources: String): String {
        val errKeywords = arrayOf(
            " E/", " F/", "실패", "오류", "중단", "거부", "세션 예외", "예외:",
            "비정상", "초과", "Exception", "Error", "FATAL",
            "Caused by:", "ECONN", "ETIMEDOUT", "ENOBUFS"
        )
        val out = LinkedHashMap<String, String>()
        for (src in sources) {
            for (line in src.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty() || isNoiseLine(t)) continue
                if (t == "(없음)" || t == "(핵심 로그 또는 에러 없음)") continue
                val isErr = t.startsWith("E/") || errKeywords.any { t.contains(it) }
                if (isErr) {
                    val sig = t.substringAfter(": ", t)
                    out[sig] = t
                }
            }
        }
        val values = out.values.toList()
        return if (values.isEmpty()) "(최근 오류 없음)" else values.takeLast(80).joinToString("\n")
    }

    fun readCrashBuffer(): String = runCmdWithTimeout(arrayOf("logcat", "-d", "-b", "crash", "-v", "time", "-t", "200"))

    fun clear(ctx: Context, onDone: (() -> Unit)? = null) {
        ioExecutor.execute {
            synchronized(fileLock) {
                try { File(ctx.filesDir, "app.log").delete() } catch (_: Exception) {}
                try { File(ctx.filesDir, "hev.log").delete() } catch (_: Exception) {}
                try {
                    val p = Runtime.getRuntime().exec(arrayOf("logcat", "-c"))
                    p.waitFor(2, TimeUnit.SECONDS)
                    p.destroy()
                } catch (_: Exception) {}
            }
            onDone?.invoke()
        }
    }
}
EOF_MYINTERNET_FILE_15
echo "Updated: app/src/main/java/com/myinternet/share/AppLog.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/LogActivity.kt")"
cat <<'EOF_MYINTERNET_FILE_16' > "app/src/main/java/com/myinternet/share/LogActivity.kt"
package com.myinternet.share

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class LogActivity : Activity() {
    private lateinit var tv: TextView
    private lateinit var scroll: ScrollView
    private lateinit var modeBtn: Button
    private var text = ""
    @Volatile private var isLoading = false
    @Volatile private var showRawLogcat = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (8 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(t: String, f: () -> Unit): Button {
            val b = Button(this).apply {
                this.text = t
                textSize = 11f
                setPadding(4, 8, 4, 8)
                setOnClickListener { f() }
            }
            row.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            return b
        }
        btn("새로고침") { load() }
        btn("복사") { copy() }
        btn("공유") { share() }
        btn("지우기") {
            AppLog.clear(this) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) load()
                }
            }
        }
        modeBtn = btn("핵심만") {
            showRawLogcat = !showRawLogcat
            modeBtn.text = if (showRawLogcat) "전체중" else "핵심만"
            load()
        }
        root.addView(row)

        tv = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        scroll = ScrollView(this).apply { addView(tv) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        load()
    }

    private fun load() {
        if (isLoading) return
        isLoading = true
        tv.text = "불러오는 중..."
        val rawMode = showRawLogcat
        Thread {
            try {
                val appLog = AppLog.readFile(this, "app.log")
                val hevLog = AppLog.readFile(this, "hev.log")
                val crashLog = AppLog.readCrashBuffer()
                val logcatText = if (rawMode) AppLog.readLogcat() else AppLog.readLogcatFiltered()
                val errorSummary = AppLog.extractErrorSummary(appLog, hevLog, crashLog, logcatText)

                val sb = StringBuilder()
                sb.append("=== crash 버퍼 ===\n").append(crashLog)
                sb.append("\n=== hev.log ===\n").append(hevLog.takeLast(30_000))
                sb.append(if (rawMode) "\n=== logcat (전체 원본) ===\n" else "\n=== logcat (MyInternet · 에러) ===\n").append(logcatText)
                sb.append("\n=== app.log ===\n").append(appLog.takeLast(80_000))
                sb.append("\n\n=== 최근 오류 요약 ===\n").append(errorSummary)
                text = sb.toString().takeLast(200_000)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        tv.text = text
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        tv.text = "로그 불러오기 실패: ${t.message}"
                    }
                }
            } finally {
                isLoading = false
            }
        }.start()
    }

    private fun copy() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("myinternet log", text))
        Toast.makeText(this, "로그를 복사했습니다", Toast.LENGTH_SHORT).show()
    }

    private fun share() {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(i, "로그 공유"))
    }
}
EOF_MYINTERNET_FILE_16
echo "Updated: app/src/main/java/com/myinternet/share/LogActivity.kt"

mkdir -p "$(dirname "app/src/main/java/com/myinternet/share/MainActivity.kt")"
cat <<'EOF_MYINTERNET_FILE_17' > "app/src/main/java/com/myinternet/share/MainActivity.kt"
package com.myinternet.share

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.integration.android.IntentResult
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var hostEt: EditText
    private lateinit var statusTitle: TextView
    private lateinit var statusDesc: TextView
    private lateinit var btnServer: Button
    private lateinit var btnClientUdp: Button
    private lateinit var btnClientTcp: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnScan: Button
    private lateinit var btnExitApp: Button
    private lateinit var btnLocalGuard: Button
    private lateinit var qrView: ImageView
    private lateinit var statsText: TextView
    private var firewallStatusTv: TextView? = null
    private var swFirewallMain: Switch? = null
    private var btnUsageAccessMain: Button? = null
    private var btnBatteryOptMain: Button? = null
    private var suppressFwSwitch = false
    private var promptedBattery = false
    private var promptedUsage = false
    private var resumeCheckPending = false
    private var adblockStatusTv: TextView? = null
    private var dnsStatusTv: TextView? = null
    private var swUpstreamMain: Switch? = null
    private var upstreamStatusTv: TextView? = null
    private var upstreamHostEt: EditText? = null
    private var suppressUpstreamSwitch = false
    private var xrayStatusTv: TextView? = null
    private var xrayProfileTv: TextView? = null
    private var btnXrayToggle: Button? = null

    private var lastQr = ""
    private var isConnecting = false
    private var selectedMode = "udp"
    private var btnWg: Button? = null
    private var wgConfEt: EditText? = null
    private var btnWgStop: Button? = null
    private var pendingHost = ""
    private var pendingNetwork: android.net.Network? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    private var lastTx = 0L
    private var lastRx = 0L
    private val uiHandler = Handler(Looper.getMainLooper())

    private val timeoutRunnable = Runnable {
        if (isConnecting) {
            isConnecting = false
            updateStatus("연결 시간 초과", "다시 시도해 주세요", Color.RED)
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNecessaryPermissions()
        buildPremiumUI()
        startStatsUpdater()
    }

    override fun onResume() {
        super.onResume()

        if (!BraveVPNService.running) {
            val detected = NetUtil.serverHost(this)
            if (hostEt.text.toString().isBlank() ||
                hostEt.text.toString() == NetUtil.FALLBACK
            ) {
                hostEt.setText(detected)
            }
        }
        syncFirewallCard()
        refresh()
        if (resumeCheckPending) {
            resumeCheckPending = false
            uiHandler.postDelayed({ checkAndPromptSystemPermissions() }, 300)
        }
    }

    private fun requestNecessaryPermissions() {
        val perms = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= 33) {
            perms += Manifest.permission.POST_NOTIFICATIONS
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }

        perms += Manifest.permission.CAMERA
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
        } else {
            uiHandler.postDelayed({ checkAndPromptSystemPermissions() }, 350)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            uiHandler.postDelayed({ checkAndPromptSystemPermissions() }, 350)
        }
    }

    private fun checkAndPromptSystemPermissions() {
        if (isFinishing || isDestroyed) return
        val needBattery = !ForegroundAppTracker.isBatteryOptimizationIgnored(this) && !promptedBattery
        val needUsage = !ForegroundAppTracker.hasUsageAccess(this) && !promptedUsage
        if (!needBattery && !needUsage) return

        val lines = mutableListOf<String>()
        if (needBattery) {
            lines += "• 배터리 최적화 제외(제한 없음): 화면이 꺼지거나 대기 중에도 VPN·핫스팟·DNS가 끊기지 않습니다."
        }
        if (needUsage) {
            lines += "• 사용 정보 접근 권한: 백그라운드 차단(실행 중만 허용) 방화벽이 현재 앱을 판별하는 데 필요합니다."
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("필수 시스템 설정 안내")
            .setMessage(lines.joinToString("\n\n"))

        when {
            needBattery && needUsage -> {
                builder.setPositiveButton("배터리 최적화 설정") { _, _ ->
                    promptedBattery = true
                    resumeCheckPending = true
                    ForegroundAppTracker.openBatteryOptimizationSettings(this)
                }
                builder.setNeutralButton("사용 정보 권한 설정") { _, _ ->
                    promptedUsage = true
                    resumeCheckPending = true
                    ForegroundAppTracker.openUsageAccessSettings(this)
                }
                builder.setNegativeButton("나중에") { _, _ ->
                    promptedBattery = true
                    promptedUsage = true
                }
            }
            needBattery -> {
                builder.setPositiveButton("배터리 최적화 제외 설정") { _, _ ->
                    promptedBattery = true
                    ForegroundAppTracker.openBatteryOptimizationSettings(this)
                }
                builder.setNegativeButton("나중에") { _, _ ->
                    promptedBattery = true
                }
            }
            else -> {
                builder.setPositiveButton("사용 정보 권한 설정") { _, _ ->
                    promptedUsage = true
                    ForegroundAppTracker.openUsageAccessSettings(this)
                }
                builder.setNegativeButton("나중에") { _, _ ->
                    promptedUsage = true
                }
            }
        }
        builder.setOnCancelListener {
            promptedBattery = true
            promptedUsage = true
        }
        builder.show()
    }

    private fun buildPremiumUI() {
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        root.addView(TextView(this).apply {
            text = "MyInternet"
            textSize = 26f
            setTextColor(Color.parseColor("#0D47A1"))
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        })

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(pad, pad, pad, pad)
            elevation = 8f
        }

        statusTitle = TextView(this).apply {
            text = "대기 중"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#333333"))
            gravity = Gravity.CENTER
        }

        statusDesc = TextView(this).apply {
            text = "아래 버튼을 눌러 시작하세요"
            textSize = 13f
            setTextColor(Color.parseColor("#666666"))
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 0)
        }

        statsText = TextView(this).apply {
            text = "속도: - | 데이터: -"
            textSize = 13f
            setTextColor(Color.parseColor("#1565C0"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
            setTypeface(Typeface.MONOSPACE)
        }

        statusCard.addView(statusTitle)
        statusCard.addView(statusDesc)
        statusCard.addView(statsText)

        root.addView(
            statusCard,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, (16 * d).toInt(), 0, (16 * d).toInt())
            }
        )

        btnServer = Button(this).apply {
            text = "서버 시작 (데이터 폰 / S24+)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
            setOnClickListener { startServerMode() }
        }

        root.addView(
            btnServer,
            LinearLayout.LayoutParams(-1, (56 * d).toInt()).apply {
                setMargins(4, 0, 4, (12 * d).toInt())
            }
        )

        hostEt = EditText(this).apply {
            hint = "서버 IP 주소 (예: 192.168.43.1)"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(NetUtil.serverHost(this@MainActivity))
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(16, (12 * d).toInt(), 16, (12 * d).toInt())
        }

        root.addView(
            hostEt,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(4, 0, 4, (10 * d).toInt())
            }
        )

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnClientUdp = Button(this).apply {
            text = "🎮 UDP 연결\n(게임용)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setTextColor(Color.WHITE)
            setOnClickListener { connectClientMode("udp") }
        }

        btnClientTcp = Button(this).apply {
            text = "🛒 TCP 연결\n(롯데·H몰·웹용)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#00838F"))
            setTextColor(Color.WHITE)
            setOnClickListener { connectClientMode("tcp") }
        }

        modeRow.addView(
            btnClientUdp,
            LinearLayout.LayoutParams(0, (68 * d).toInt(), 1f).apply {
                setMargins(4, 0, 6, 0)
            }
        )

        modeRow.addView(
            btnClientTcp,
            LinearLayout.LayoutParams(0, (68 * d).toInt(), 1f).apply {
                setMargins(6, 0, 4, 0)
            }
        )

        root.addView(modeRow)

        btnDisconnect = Button(this).apply {
            text = "클라이언트 연결 해제 (OFF)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#D32F2F"))
            setTextColor(Color.WHITE)

            setOnClickListener {
                if (BraveVPNService.running || isConnecting) {
                    stopClientSafely()
                } else {
                    Toast.makeText(
                        context,
                        "현재 연결된 VPN이 없습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        root.addView(
            btnDisconnect,
            LinearLayout.LayoutParams(-1, (54 * d).toInt()).apply {
                setMargins(4, (10 * d).toInt(), 4, 0)
            }
        )

        btnScan = Button(this).apply {
            text = "QR 코드 스캔하여 Wi-Fi 연결"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#F57C00"))
            setTextColor(Color.WHITE)
            setOnClickListener { startQrScanLegacy() }
        }

        root.addView(
            btnScan,
            LinearLayout.LayoutParams(-1, (48 * d).toInt()).apply {
                setMargins(4, (10 * d).toInt(), 4, 0)
            }
        )

        qrView = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        root.addView(
            qrView,
            LinearLayout.LayoutParams(
                (190 * d).toInt(),
                (190 * d).toInt()
            ).apply {
                gravity = Gravity.CENTER
                setMargins(0, 16, 0, 16)
            }
        )

        val wgLabel = TextView(this).apply {
            text = "WireGuard (S24+ IP 변경용 client.conf)"
            textSize = 13f
            setTextColor(Color.parseColor("#4A148C"))
            setPadding(4, (18 * d).toInt(), 0, 4)
        }

        wgConfEt = EditText(this).apply {
            hint = "[Interface]\nPrivateKey = ...\nAddress = ...\n\n[Peer]\nPublicKey = ...\nEndpoint = ...\nAllowedIPs = ..."
            textSize = 11f
            gravity = Gravity.START or Gravity.TOP
            setSingleLine(false)
            setLines(5)
            setText(NetUtil.loadWgConf(this@MainActivity))
            setBackgroundColor(Color.WHITE)
            setPadding(16, 16, 16, 16)
        }

        val wgFileBtn = Button(this).apply {
            text = "client.conf 파일 불러오기"
            textSize = 13f
            setBackgroundColor(Color.parseColor("#455A64"))
            setTextColor(Color.WHITE)

            setOnClickListener {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }

                    @Suppress("DEPRECATION")
                    startActivityForResult(i, 102)
                } catch (t: Throwable) {
                    Toast.makeText(
                        this@MainActivity,
                        "파일 선택기 오류: " + t.message,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        val wgRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnWg = Button(this).apply {
            text = "WireGuard ON"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#6A1B9A"))
            setTextColor(Color.WHITE)
            setOnClickListener { startWireGuard() }
        }

        btnWgStop = Button(this).apply {
            text = "WireGuard OFF"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#4A148C"))
            setTextColor(Color.WHITE)
            setOnClickListener { stopWireGuard() }
        }

        wgRow.addView(
            btnWg,
            LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
                setMargins(4, 0, 4, 0)
            }
        )

        wgRow.addView(
            btnWgStop,
            LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
                setMargins(4, 0, 4, 0)
            }
        )

        root.addView(wgLabel)

        root.addView(
            wgFileBtn,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(4, 0, 4, 6)
            }
        )

        root.addView(
            wgConfEt,
            LinearLayout.LayoutParams(-1, (120 * d).toInt()).apply {
                setMargins(4, 0, 4, 8)
            }
        )

        root.addView(wgRow)

        btnExitApp = Button(this).apply {
            text = "✕ 완전 종료 (모든 서버·VPN 끄고 앱 닫기)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#263238"))
            setTextColor(Color.WHITE)
            setOnClickListener { exitApplicationCompletely() }
        }

        root.addView(
            btnExitApp,
            LinearLayout.LayoutParams(-1, (52 * d).toInt()).apply {
                setMargins(4, (18 * d).toInt(), 4, 4)
            }
        )

        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        fun utilBtn(t: String, f: () -> Unit) =
            Button(this).apply {
                text = t
                textSize = 12f
                setBackgroundColor(Color.TRANSPARENT)
                setTextColor(Color.parseColor("#1565C0"))
                setOnClickListener { f() }
            }

        utilRow.addView(utilBtn("로그") { startActivity(Intent(this, LogActivity::class.java)) })
        utilRow.addView(utilBtn("VPN 설정") { fallbackToSystemVpnSettings() })
        utilRow.addView(utilBtn("와이파이") { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        utilRow.addView(utilBtn("연결 테스트") { runTest(hostEt.text.toString().trim()) })

        root.addView(
            utilRow,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, 8, 0, 0)
            }
        )

        addFeatureToggleUI(root, d)

        setContentView(ScrollView(this).apply {
            addView(root)
        })

        refresh()
    }

    private fun exitApplicationCompletely() {
        Toast.makeText(
            this,
            "모든 연결을 종료하고 앱을 닫습니다...",
            Toast.LENGTH_SHORT
        ).show()

        try {
            LocalHotspot.stop()
            stopService(Intent(this, ServerService::class.java))
            stopClientSafely(silent = true)
            if (XrayService.running || XrayService.starting) {
                startService(Intent(this, XrayService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, XrayService::class.java))
            }
            if (WireGuardService.running) {
                startService(Intent(this, WireGuardService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, WireGuardService::class.java))
            }
        } catch (_: Throwable) {}

        var tries = 0
        fun checkAndKill() {
            val busy = BraveVPNService.running || WireGuardService.running || ServerService.running || XrayService.running
            if (!busy || tries >= 6) {
                try {
                    finishAndRemoveTask()
                } catch (_: Throwable) {
                    finish()
                }
                android.os.Process.killProcess(android.os.Process.myPid())
            } else {
                tries++
                uiHandler.postDelayed({ checkAndKill() }, 250)
            }
        }
        uiHandler.postDelayed({ checkAndKill() }, 300)
    }

    private fun startStatsUpdater() {
        uiHandler.postDelayed(object : Runnable {
            override fun run() {
                try {
                    refresh()

                    if (BraveVPNService.running) {
                        val stats = BraveVPNService.getStatsSafe()
                        if (stats != null && stats.size >= 4) {
                            val tx = stats[1]
                            val rx = stats[3]

                            val dTx = (tx - lastTx).coerceAtLeast(0L)
                            val dRx = (rx - lastRx).coerceAtLeast(0L)

                            fun formatBytes(b: Long): String {
                                if (b < 1024) return "${b}B"
                                if (b < 1024 * 1024) return String.format("%.1fKB", b / 1024.0)
                                return String.format("%.1fMB", b / (1024.0 * 1024.0))
                            }

                            val srvSuffix = if (ServerService.running) " | 서버 세션: ${ServerService.activeClientCount}개" else ""
                            val xraySuffix = if (XrayService.running) " | 내장우회" else ""
                            statsText.text =
                                "▼ ${formatBytes(dRx)}/s ▲ ${formatBytes(dTx)}/s | 누적: ${formatBytes(tx + rx)}$srvSuffix$xraySuffix"

                            lastTx = tx
                            lastRx = rx
                        }
                    } else {
                        if (BraveVPNService.lastError.isNotEmpty() && !isConnecting) {
                            updateStatus("VPN 연결 실패", BraveVPNService.lastError, Color.RED)
                        }
                        if (ServerService.running) {
                            val adblockInfo = if (FeatureFlags.isEnabled(this@MainActivity, FeatureFlags.ADBLOCK_ENABLED))
                                " | 광고차단:${AdBlockFilterManager.size()}" else ""
                            val wgInfo = if (WireGuardService.running) " | WG 활성" else ""
                            val xrayInfo = if (XrayService.running) " | 내장우회" else ""
                            statsText.text = "접속 세션: ${ServerService.activeClientCount}개$adblockInfo$wgInfo$xrayInfo"
                        } else if (WireGuardService.running) {
                            statsText.text = "WireGuard VPN 작동 중"
                        } else if (XrayService.running) {
                            statsText.text = "내장 우회 SOCKS5 작동 중 (127.0.0.1:${XrayService.socksPort})"
                        } else {
                            statsText.text = "속도: - | 데이터: -"
                        }
                    }
                } catch (_: Throwable) {}

                uiHandler.postDelayed(this, 1000)
            }
        }, 1000)
    }

    private fun toggleLocalGuard() {
        if (WireGuardService.running) {
            Toast.makeText(this, "WireGuard가 실행 중입니다. 먼저 끄세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (BraveVPNService.running) {
            if (BraveVPNService.currentActiveMode == "local") {
                stopClientSafely()
                return
            }
            updateStatus("모드 전환 중...", "이 폰 보호 VPN으로 전환하는 중", Color.parseColor("#F57C00"))
            stopClientSafely(silent = true)
            uiHandler.postDelayed({
                selectedMode = "local"
                pendingNetwork = null
                requestVpnPermissionAndStart("127.0.0.1")
            }, 700)
            return
        }
        selectedMode = "local"
        pendingNetwork = null
        requestVpnPermissionAndStart("127.0.0.1")
    }

    private fun connectClientMode(mode: String) {
        if (WireGuardService.running) {
            Toast.makeText(this, "WireGuard를 먼저 끄세요.", Toast.LENGTH_SHORT).show()
            return
        }

        val host = hostEt.text.toString().trim().ifEmpty {
            NetUtil.serverHost(this).also { hostEt.setText(it) }
        }

        if (host.isEmpty()) {
            Toast.makeText(this, "서버 IP를 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }

        if (BraveVPNService.running) {
            updateStatus("모드 전환 중...", "기존 연결을 안전하게 해제하는 중", Color.parseColor("#F57C00"))
            stopClientSafely(silent = true)
            uiHandler.postDelayed({
                selectedMode = mode
                pendingNetwork = null
                requestVpnPermissionAndStart(host)
            }, 700)
            return
        }

        selectedMode = mode
        pendingNetwork = null
        requestVpnPermissionAndStart(host)
    }

    private fun startQrScanLegacy() {
        if (BraveVPNService.running) {
            Toast.makeText(this, "VPN 연결 중에는 QR 스캔 불가. 먼저 연결 해제하세요.", Toast.LENGTH_SHORT).show()
            return
        }

        val integrator = IntentIntegrator(this)
        integrator.setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
        integrator.setPrompt("서버 폰의 Wi-Fi QR 코드를 스캔하세요")
        integrator.setBeepEnabled(false)
        integrator.setOrientationLocked(false)
        integrator.initiateScan()
    }

    private fun handleWifiQr(qrText: String) {
        try {
            if (!qrText.startsWith("WIFI:")) {
                val host = qrText.trim()
                if (host.matches(Regex("^[0-9.]+(:[0-9]+)?$"))) {
                    hostEt.setText(host.substringBefore(":"))
                    connectClientMode("udp")
                    return
                }
                updateStatus("QR 오류", "Wi-Fi QR이 아닙니다.", Color.RED)
                return
            }

            val ssid = Regex("S:([^;]+)")
                .find(qrText)
                ?.groupValues
                ?.get(1)
                ?.replace("\\\\", "\\")
                ?: return

            val pass = Regex("P:([^;]+)")
                .find(qrText)
                ?.groupValues
                ?.get(1)
                ?.replace("\\\\", "\\")
                ?: ""

            updateStatus(
                "와이파이 수동 연결 필요",
                "설정에서 '$ssid' 연결 후 돌아와 UDP 또는 TCP를 누르세요.",
                Color.parseColor("#F57C00")
            )

            Toast.makeText(this, "비밀번호가 클립보드에 복사되었습니다.", Toast.LENGTH_LONG).show()
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("wifi", pass))
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (t: Throwable) {
            updateStatus("QR 오류", t.message ?: "해석 실패", Color.RED)
        }
    }

    private fun startServerMode() {
        if (ServerService.running) {
            LocalHotspot.stop()
            stopService(Intent(this, ServerService::class.java))
            qrView.visibility = View.GONE
            if (BraveVPNService.running) {
                syncStatusSummary()
            } else {
                updateStatus("대기 중", "서버 중지됨", Color.parseColor("#333333"))
            }
        } else {
            updateStatus("서버 시작 중...", "핫스팟 활성화 중", Color.parseColor("#F57C00"))
            LocalHotspot.start(
                this,
                onStoppedUi = {
                    runOnUiThread {
                        qrView.visibility = View.GONE
                        if (ServerService.running) {
                            stopService(Intent(this, ServerService::class.java))
                        }
                        if (BraveVPNService.running) {
                            syncStatusSummary()
                        } else {
                            updateStatus("대기 중", "핫스팟이 종료되어 서버를 중지했습니다.", Color.parseColor("#666666"))
                        }
                        refresh()
                    }
                }
            ) { ok ->
                if (ok) {
                    try {
                        val srvIntent = Intent(this, ServerService::class.java)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(srvIntent)
                        } else {
                            startService(srvIntent)
                        }
                        syncStatusSummary()
                        showQr()
                    } catch (t: Throwable) {
                        updateStatus("오류", t.message ?: "실패", Color.RED)
                    }
                } else {
                    updateStatus(
                        "실패",
                        "핫스팟 불가 (기존 핫스팟이 켜져 있다면 끄고 시도)",
                        Color.RED
                    )
                }
                refresh()
            }
        }
        refresh()
    }

    private fun startWireGuard() {
        val conf = wgConfEt?.text?.toString()?.trim() ?: ""

        if (conf.isEmpty() || !conf.contains("[Interface]") || !conf.contains("[Peer]")) {
            Toast.makeText(this, "client.conf 전체를 붙여넣으세요", Toast.LENGTH_SHORT).show()
            return
        }

        if (BraveVPNService.running) {
            Toast.makeText(this, "클라이언트 VPN을 먼저 끄세요", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            NetUtil.saveWgConf(this, conf)
            val f = java.io.File(filesDir, "wg.conf")
            val prep = VpnService.prepare(this)
            if (prep != null) {
                pendingHost = "WG"
                @Suppress("DEPRECATION")
                startActivityForResult(prep, 101)
            } else {
                reallyStartWg(f.absolutePath)
            }
        } catch (t: Throwable) {
            AppLog.e("ui", "WireGuard 시작 준비 실패", t)
            Toast.makeText(this, "오류: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun reallyStartWg(confPath: String) {
        try {
            val f = java.io.File(confPath)
            if (!f.exists() || f.length() < 50) {
                Toast.makeText(this, "conf 파일이 비어있습니다", Toast.LENGTH_LONG).show()
                return
            }

            if (XrayService.running || XrayService.starting) {
                startService(Intent(this, XrayService::class.java).setAction("stop"))
            }
            if (UpstreamProxyManager.isEnabled(this) &&
                UpstreamProxyManager.getHost(this) == EmbeddedXrayManager.DEFAULT_SOCKS_HOST &&
                UpstreamProxyManager.getPort(this) == EmbeddedXrayManager.DEFAULT_SOCKS_PORT
            ) {
                UpstreamProxyManager.setEnabled(this, false)
            }

            val wgIntent = Intent(this, WireGuardService::class.java)
                .setAction("start")
                .putExtra("confPath", confPath)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(wgIntent)
            } else {
                startService(wgIntent)
            }

            updateStatus("WireGuard 연결 중...", "핸드셰이크 대기", Color.parseColor("#F57C00"))
            refresh()

            uiHandler.postDelayed({
                if (WireGuardService.running) {
                    updateStatus("WireGuard 연결됨", "S24+ 외부 IP 변경 적용됨", Color.parseColor("#6A1B9A"))
                } else {
                    val err = WireGuardService.lastError.ifEmpty { "로그 확인 필요" }
                    updateStatus("WireGuard 실패", err, Color.RED)
                }
                refresh()
            }, 3000)
        } catch (t: Throwable) {
            AppLog.e("ui", "WireGuard 서비스 시작 실패", t)
            Toast.makeText(this, "서비스 시작 실패: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopWireGuard() {
        try {
            if (WireGuardService.running) {
                startService(Intent(this, WireGuardService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, WireGuardService::class.java))
            }
        } catch (_: Throwable) {}

        updateStatus("대기 중", "WireGuard 해제됨", Color.parseColor("#333333"))
        uiHandler.postDelayed({ refresh() }, 500)
    }

    private fun stopClientSafely(silent: Boolean = false) {
        try {
            isConnecting = false
            uiHandler.removeCallbacks(timeoutRunnable)

            stopService(Intent(this, BraveVPNService::class.java))

            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            try { cm.bindProcessToNetwork(null) } catch (_: Throwable) {}
            wifiCallback?.let {
                try { cm.unregisterNetworkCallback(it) } catch (_: Throwable) {}
            }
            wifiCallback = null
            pendingNetwork = null

            getSharedPreferences("ui_state", MODE_PRIVATE)
                .edit()
                .putBoolean("is_client", false)
                .apply()

            lastTx = 0L
            lastRx = 0L

            if (!silent) {
                if (ServerService.running) {
                    syncStatusSummary()
                } else {
                    updateStatus("대기 중", "VPN 연결이 완전히 해제되었습니다.", Color.parseColor("#455A64"))
                }
                Toast.makeText(this, "연결 해제 완료", Toast.LENGTH_SHORT).show()
            }

            uiHandler.postDelayed({ refresh() }, 350)
        } catch (t: Throwable) {
            AppLog.e("ui", "종료 중 오류", t)
        }
    }

    private fun requestVpnPermissionAndStart(host: String) {
        if (isConnecting) return
        isConnecting = true

        val label = if (selectedMode == "local") "이 폰 보호 VPN" else "${selectedMode.uppercase()} 모드"
        updateStatus(
            "연결 준비 중...",
            "$label 로 연결 시도",
            Color.parseColor("#F57C00")
        )
        refresh()

        uiHandler.removeCallbacks(timeoutRunnable)
        uiHandler.postDelayed(timeoutRunnable, 15000)

        val prep = VpnService.prepare(this)
        if (prep != null) {
            pendingHost = host
            @Suppress("DEPRECATION")
            startActivityForResult(prep, 100)
        } else {
            startVpn(host)
        }
    }

    private fun startVpn(host: String) {
        try {
            isConnecting = false
            uiHandler.removeCallbacks(timeoutRunnable)

            val intent = Intent(this, BraveVPNService::class.java)
                .putExtra("host", host)
                .putExtra("mode", selectedMode)

            pendingNetwork?.let { intent.putExtra("network", it) }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }

            getSharedPreferences("ui_state", MODE_PRIVATE)
                .edit()
                .putBoolean("is_client", true)
                .apply()

            lastTx = 0L
            lastRx = 0L

            val modeText = when (selectedMode) {
                "local" -> "이 폰 보호 VPN (방화벽·광고차단·DNS)"
                "tcp" -> "TCP 모드 (쇼핑/웹용)"
                else -> "UDP 모드 (게임용)"
            }
            val descText = if (selectedMode == "local") modeText else "서버 $host | $modeText"
            updateStatus("VPN 연결 중...", descText, Color.parseColor("#F57C00"))

            uiHandler.postDelayed({
                if (BraveVPNService.running) {
                    syncStatusSummary()
                } else if (BraveVPNService.lastError.isNotEmpty()) {
                    updateStatus("VPN 연결 실패", BraveVPNService.lastError, Color.RED)
                }
                refresh()
            }, 500)
        } catch (t: Throwable) {
            isConnecting = false
            AppLog.e("ui", "startVpn 실패", t)
            updateStatus("연결 오류", t.message ?: "VPN 시작 실패", Color.RED)
            refresh()
        }
    }

    private fun updateStatus(title: String, desc: String, color: Int) {
        val icon = when {
            title.contains("연결됨") || title.contains("실행 중") -> "●"
            title.contains("중") -> "◐"
            title.contains("실패") || title.contains("오류") || title.contains("거부") || title.contains("초과") -> "✕"
            else -> "○"
        }
        statusTitle.text = "$icon $title"
        statusTitle.setTextColor(color)
        statusDesc.text = desc
    }

    private fun showQr() {
        if (LocalHotspot.ssid.isEmpty()) {
            qrView.visibility = View.GONE
            return
        }
        val key = "${LocalHotspot.ssid}|${LocalHotspot.pass}|${LocalHotspot.sec}"
        if (key != lastQr) {
            try {
                qrView.setImageBitmap(QrHelper.wifi(LocalHotspot.ssid, LocalHotspot.pass, LocalHotspot.sec))
                lastQr = key
            } catch (_: Throwable) {}
        }
        qrView.visibility = View.VISIBLE
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result: IntentResult? = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)

        if (result != null) {
            if (result.contents == null) {
                updateStatus("스캔 취소", "QR 스캔이 취소되었습니다.", Color.GRAY)
            } else {
                handleWifiQr(result.contents)
            }
        } else if (requestCode == 103) {
            firewallStatusTv?.text = FirewallManager.summaryText(this)
            if (resultCode == Activity.RESULT_OK) {
                reapplyFirewallIfActive()
            }
        } else if (requestCode == 102) {
            if (resultCode == Activity.RESULT_OK && data?.data != null) {
                try {
                    val text = contentResolver.openInputStream(data.data!!)
                        ?.bufferedReader()
                        ?.use { it.readText() } ?: ""
                    if (text.isNotBlank()) {
                        wgConfEt?.setText(text)
                        NetUtil.saveWgConf(this, text)
                        Toast.makeText(this, "client.conf 로드 (" + text.length + "자)", Toast.LENGTH_SHORT).show()
                    }
                } catch (t: Throwable) {
                    Toast.makeText(this, "읽기 실패: " + t.message, Toast.LENGTH_LONG).show()
                }
            }
        } else if (requestCode == 101) {
            if (resultCode == Activity.RESULT_OK) {
                val f = java.io.File(filesDir, "wg.conf")
                reallyStartWg(f.absolutePath)
            } else {
                updateStatus("권한 거부", "WireGuard VPN 권한 필요", Color.RED)
            }
        } else if (requestCode == 100) {
            isConnecting = false
            uiHandler.removeCallbacks(timeoutRunnable)
            if (resultCode == Activity.RESULT_OK) {
                startVpn(pendingHost)
            } else {
                updateStatus("권한 거부", "VPN 권한 승인이 필요합니다", Color.RED)
                refresh()
            }
        } else {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun reapplyFirewallIfActive() {
        if (BraveVPNService.running) {
            Toast.makeText(this, "방화벽 변경 → VPN 재적용 중...", Toast.LENGTH_SHORT).show()
            val mode = BraveVPNService.currentActiveMode.ifEmpty { "udp" }
            val host = if (mode == "local") "127.0.0.1" else hostEt.text.toString().trim().ifEmpty { NetUtil.serverHost(this) }
            stopClientSafely(silent = true)
            uiHandler.postDelayed({
                if (host.isNotEmpty()) {
                    selectedMode = mode
                    pendingNetwork = null
                    requestVpnPermissionAndStart(host)
                }
            }, 800)
        } else if (WireGuardService.running && FirewallManager.isApplyToWireGuard(this)) {
            Toast.makeText(this, "방화벽 변경 → WireGuard 재적용 중...", Toast.LENGTH_SHORT).show()
            stopWireGuard()
            uiHandler.postDelayed({
                val f = java.io.File(filesDir, "wg.conf")
                if (f.exists()) reallyStartWg(f.absolutePath)
            }, 900)
        }
    }

    private fun runTest(host: String) {
        if (host.isEmpty()) {
            Toast.makeText(this, "IP를 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "테스트 중...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val tcpResult = Socks5Test.tcp(this, host, ServerService.PORT)
                val udpResult = Socks5Test.udp(this, host, ServerService.PORT)
                val msg = "대상: $host\nTCP: $tcpResult\nUDP: $udpResult"
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this)
                            .setTitle("결과")
                            .setMessage(msg)
                            .setPositiveButton("확인", null)
                            .show()
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this)
                            .setTitle("테스트 실패")
                            .setMessage("예외 발생: ${e.message}")
                            .setPositiveButton("확인", null)
                            .show()
                    }
                }
            }
        }.start()
    }

    private fun syncStatusSummary() {
        if (isConnecting) return
        val srvOn = ServerService.running
        val vpnOn = BraveVPNService.running
        val wgOn = WireGuardService.running
        val activeMode = BraveVPNService.currentActiveMode

        when {
            srvOn && vpnOn && activeMode == "local" -> updateStatus(
                "서버 + 이 폰 보호 실행 중",
                "SSID: ${LocalHotspot.ssid} | PW: ${LocalHotspot.pass}\n이 폰 방화벽·광고차단·DNS 독립 활성",
                Color.parseColor("#1565C0")
            )
            srvOn && vpnOn -> updateStatus(
                "서버 + 클라이언트 VPN 실행 중",
                "SSID: ${LocalHotspot.ssid} | 모드: ${activeMode.uppercase()}",
                Color.parseColor("#1565C0")
            )
            srvOn -> updateStatus(
                "서버 실행 중",
                "SSID: ${LocalHotspot.ssid}\nPW: ${LocalHotspot.pass}",
                Color.parseColor("#1565C0")
            )
            vpnOn && activeMode == "local" -> updateStatus(
                "이 폰 보호 VPN 실행 중",
                "서버 OFF 상태 · 토글 설정(방화벽·광고차단·DNS) 적용 중",
                Color.parseColor("#1B5E20")
            )
            vpnOn -> updateStatus(
                "클라이언트 연결됨",
                "모드: ${activeMode.uppercase()}",
                Color.parseColor("#2E7D32")
            )
            wgOn -> updateStatus(
                "WireGuard 연결됨",
                "S24+ 외부 IP 변경 적용됨",
                Color.parseColor("#6A1B9A")
            )
        }
    }

    private fun refresh() {
        val vpnOn = BraveVPNService.running
        val wgOn = WireGuardService.running
        val srvOn = ServerService.running
        val activeMode = BraveVPNService.currentActiveMode

        if (srvOn) {
            btnServer.text = "서버 중지 (실행 중)"
            btnServer.setBackgroundColor(Color.parseColor("#C62828"))
        } else {
            btnServer.text = "서버 시작 (데이터 폰 / S24+)"
            btnServer.setBackgroundColor(Color.parseColor("#1565C0"))
        }

        btnWg?.isEnabled = !vpnOn && !wgOn
        btnWgStop?.isEnabled = wgOn
        btnClientUdp.isEnabled = !wgOn && !isConnecting
        btnClientTcp.isEnabled = !wgOn && !isConnecting
        btnDisconnect.isEnabled = vpnOn || isConnecting
        btnLocalGuard.isEnabled = !wgOn && !isConnecting

        if (wgOn) {
            btnLocalGuard.text = "🛡️ 이 폰 보호 VPN (WireGuard 실행 중 불가)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#78909C"))
        } else if (vpnOn && activeMode == "local") {
            btnLocalGuard.text = "● 이 폰 보호 VPN 켜짐 (눌러서 끄기)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#1B5E20"))
        } else if (vpnOn) {
            btnLocalGuard.text = "🛡️ 이 폰 보호 VPN으로 전환 (서버 없이 사용)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#455A64"))
        } else {
            btnLocalGuard.text = "🛡️ 이 폰 보호 VPN 켜기 (서버 없이 사용)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#00695C"))
        }

        if (vpnOn) {
            if (activeMode == "tcp") {
                btnClientUdp.text = "🎮 UDP로 전환\n(게임용)"
                btnClientUdp.setBackgroundColor(Color.parseColor("#546E7A"))
                btnClientTcp.text = "● TCP 연결됨\n(쇼핑/웹)"
                btnClientTcp.setBackgroundColor(Color.parseColor("#00838F"))
            } else if (activeMode == "local") {
                btnClientUdp.text = "🎮 UDP 연결\n(게임용)"
                btnClientUdp.setBackgroundColor(Color.parseColor("#2E7D32"))
                btnClientTcp.text = "🛒 TCP 연결\n(롯데·H몰·웹용)"
                btnClientTcp.setBackgroundColor(Color.parseColor("#00838F"))
            } else {
                btnClientUdp.text = "● UDP 연결됨\n(게임)"
                btnClientUdp.setBackgroundColor(Color.parseColor("#2E7D32"))
                btnClientTcp.text = "🛒 TCP로 전환\n(롯데·H몰·웹)"
                btnClientTcp.setBackgroundColor(Color.parseColor("#546E7A"))
            }
        } else {
            btnClientUdp.text = "🎮 UDP 연결\n(게임용)"
            btnClientUdp.setBackgroundColor(Color.parseColor("#2E7D32"))
            btnClientTcp.text = "🛒 TCP 연결\n(롯데·H몰·웹용)"
            btnClientTcp.setBackgroundColor(Color.parseColor("#00838F"))
        }

        if (!isConnecting && BraveVPNService.lastError.isEmpty() && (srvOn || vpnOn || wgOn)) {
            syncStatusSummary()
        }

        adblockStatusTv?.text = getAdGuardStatus()
        dnsStatusTv?.text = getDnsStatus()
        syncFirewallCard()
    }

    private fun syncFirewallCard() {
        suppressFwSwitch = true
        swFirewallMain?.isChecked = FirewallManager.isEnabled(this)
        suppressFwSwitch = false
        firewallStatusTv?.text = FirewallManager.summaryText(this)
        val needUsage = FirewallManager.getMode(this) == FirewallManager.Mode.FOREGROUND_ONLY &&
            !ForegroundAppTracker.hasUsageAccess(this)
        btnUsageAccessMain?.visibility = if (needUsage) View.VISIBLE else View.GONE
        val needBattery = !ForegroundAppTracker.isBatteryOptimizationIgnored(this)
        btnBatteryOptMain?.visibility = if (needBattery) View.VISIBLE else View.GONE
        syncXrayCard()
        syncUpstreamCard()
    }

    private fun syncXrayCard() {
        val active = EmbeddedXrayManager.getActiveProfile(this)
        xrayProfileTv?.text = if (active != null) {
            "활성 프로필: ${active.name}\n${active.summary}"
        } else {
            "저장된 프로필 없음 — [📋 링크 붙여넣기]로 vless:// 또는 hysteria2:// 링크를 추가하세요"
        }

        val btn = btnXrayToggle
        when {
            XrayService.starting -> {
                xrayStatusTv?.text = "◐ 내장 코어 시작 중 (${XrayService.activeProfileName})..."
                xrayStatusTv?.setTextColor(Color.parseColor("#F57C00"))
                btn?.text = "내장 우회 시작 중..."
                btn?.setBackgroundColor(Color.parseColor("#F57C00"))
            }
            XrayService.running -> {
                xrayStatusTv?.text = "● 내장 우회 실행 중 (127.0.0.1:${XrayService.socksPort} · 자동 연결됨)"
                xrayStatusTv?.setTextColor(Color.parseColor("#1B5E20"))
                btn?.text = "⏹ 내장 우회 끄기 (실행 중)"
                btn?.setBackgroundColor(Color.parseColor("#C62828"))
            }
            XrayService.lastError.isNotEmpty() -> {
                xrayStatusTv?.text = "✕ 오류: ${XrayService.lastError}"
                xrayStatusTv?.setTextColor(Color.RED)
                btn?.text = "🚀 내장 우회만 켜기 (VLESS · Hysteria2)"
                btn?.setBackgroundColor(Color.parseColor("#1565C0"))
            }
            else -> {
                xrayStatusTv?.text = "○ 꺼짐 (외부 앱 없이 바로 실행 가능)"
                xrayStatusTv?.setTextColor(Color.parseColor("#546E7A"))
                btn?.text = "🚀 내장 우회만 켜기 (VLESS · Hysteria2)"
                btn?.setBackgroundColor(Color.parseColor("#1565C0"))
            }
        }
    }

    private fun syncUpstreamCard() {
        suppressUpstreamSwitch = true
        swUpstreamMain?.isChecked = UpstreamProxyManager.isEnabled(this)
        suppressUpstreamSwitch = false
        val on = UpstreamProxyManager.isEnabled(this)
        upstreamStatusTv?.text = when {
            on && XrayService.running ->
                "현재: ON · 내장 우회(127.0.0.1:${XrayService.socksPort}) 자동 연결됨"
            on ->
                "현재: ON · ${UpstreamProxyManager.getEndpointText(this)} 경유 (VPN 루프 자동 제외)"
            else ->
                "현재: OFF · 한국 일반/WireGuard 사용 시 꺼둠"
        }
        upstreamStatusTv?.setTextColor(
            Color.parseColor(if (on) "#00695C" else "#666666")
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
    }

    private fun fallbackToSystemVpnSettings() {
        Toast.makeText(this, "시스템 VPN 설정 화면으로 이동합니다.", Toast.LENGTH_SHORT).show()
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun addFeatureToggleUI(root: LinearLayout, d: Float) {
        val sectionLabel = TextView(this).apply {
            text = "⚙️ 중국 우회 · VPN 기능 · 방화벽"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4A148C"))
            setPadding((4 * d).toInt(), (20 * d).toInt(), 0, (8 * d).toInt())
        }
        root.addView(sectionLabel)

        root.addView(buildEmbeddedXrayCard(d), LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(4, 0, 4, (10 * d).toInt())
        })

        btnLocalGuard = Button(this).apply {
            text = "🛡️ 이 폰 보호 VPN 켜기 (서버 없이 사용)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#00695C"))
            setTextColor(Color.WHITE)
            setOnClickListener { toggleLocalGuard() }
        }
        root.addView(
            btnLocalGuard,
            LinearLayout.LayoutParams(-1, (50 * d).toInt()).apply {
                setMargins(4, 0, 4, (10 * d).toInt())
            }
        )

        // ★ 앱별 방화벽 카드
        val fwCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.WHITE)
        }
        val fwSwitch = Switch(this).apply {
            text = "🛡️ 방화벽 (실행 중만 허용 · 백그라운드 차단)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            isChecked = FirewallManager.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressFwSwitch) return@setOnCheckedChangeListener
                FirewallManager.setEnabled(this@MainActivity, isChecked)
                syncFirewallCard()
                reapplyFirewallIfActive()
            }
        }
        swFirewallMain = fwSwitch
        val fwStatus = TextView(this).apply {
            text = FirewallManager.summaryText(this@MainActivity)
            textSize = 12f
            setTextColor(Color.parseColor("#1565C0"))
            setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        }
        firewallStatusTv = fwStatus
        val usageBtn = Button(this).apply {
            text = "⚠️ 백그라운드 앱 정밀 차단 → 사용 정보 권한 허용"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#FFF3E0"))
            setTextColor(Color.parseColor("#E65100"))
            setOnClickListener { ForegroundAppTracker.openUsageAccessSettings(this@MainActivity) }
        }
        btnUsageAccessMain = usageBtn
        val batteryBtn = Button(this).apply {
            text = "🔋 배터리 최적화 제외 설정 (VPN 끊김 방지)"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#FFF3E0"))
            setTextColor(Color.parseColor("#E65100"))
            setOnClickListener { ForegroundAppTracker.openBatteryOptimizationSettings(this@MainActivity) }
        }
        btnBatteryOptMain = batteryBtn
        val btnFirewall = Button(this).apply {
            text = "앱별 방화벽 상세 설정 (예외·항상 차단/허용)"
            textSize = 13f
            setBackgroundColor(Color.parseColor("#283593"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this@MainActivity, FirewallActivity::class.java), 103)
            }
        }
        fwCard.addView(fwSwitch)
        fwCard.addView(fwStatus)
        fwCard.addView(usageBtn, LinearLayout.LayoutParams(-1, (42 * d).toInt()).apply {
            setMargins(0, 0, 0, (6 * d).toInt())
        })
        fwCard.addView(batteryBtn, LinearLayout.LayoutParams(-1, (42 * d).toInt()).apply {
            setMargins(0, 0, 0, (6 * d).toInt())
        })
        fwCard.addView(btnFirewall, LinearLayout.LayoutParams(-1, (44 * d).toInt()))
        root.addView(fwCard, LinearLayout.LayoutParams(-1, -2).apply { setMargins(4, 0, 4, (8 * d).toInt()) })
        syncFirewallCard()

        root.addView(buildToggleCard(d, "🛡️ DNS 보호 (DoH 1.1.1.1)",
            "토글 ON 시 암호화 DoH DNS 사용, OFF 시 일반 시스템 DNS (서버 무관 즉시 적용)", FeatureFlags.DNS_ENABLED))
        root.addView(buildToggleCard(d, "🚫 광고 차단 (AdGuard)",
            "광고/추적 도메인 차단 (서버 ON/OFF 무관 무중단 즉시 적용)", FeatureFlags.ADBLOCK_ENABLED))
        root.addView(buildUpstreamProxyCard(d), LinearLayout.LayoutParams(-1, -2)
            .apply { setMargins(4, (8 * d).toInt(), 4, 0) })

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.parseColor("#EEF2F7"))
        }
        val adblockStatus = TextView(this).apply {
            text = getAdGuardStatus()
            textSize = 12f
            setTextColor(Color.parseColor("#1565C0"))
            setTypeface(null, Typeface.BOLD)
        }
        val dnsStatus = TextView(this).apply {
            text = getDnsStatus()
            textSize = 11f
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, (4 * d).toInt(), 0, 0)
        }
        adblockStatusTv = adblockStatus
        dnsStatusTv = dnsStatus
        statusCard.addView(adblockStatus)
        statusCard.addView(dnsStatus)

        val refreshBtn = Button(this).apply {
            text = "🔄 상태 갱신"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                adblockStatus.text = getAdGuardStatus()
                dnsStatus.text = getDnsStatus()
                syncFirewallCard()
            }
        }
        statusCard.addView(refreshBtn, LinearLayout.LayoutParams(-1, (40 * d).toInt())
            .apply { setMargins(0, (8 * d).toInt(), 0, 0) })
        root.addView(statusCard, LinearLayout.LayoutParams(-1, -2)
            .apply { setMargins(4, (8 * d).toInt(), 4, 0) })

        val hint = TextView(this).apply {
            text = "✅ 국가/상황별 권장 사용법\n" +
                   "  · 한국 일반: [🇰🇷 한국 일반(우회 OFF)] 눌러 모두 꺼둠\n" +
                   "  · 한국 IP 변경: WireGuard만 ON (내장 우회 자동 꺼짐)\n" +
                   "  · 중국 사용: 링크 1회 붙여넣기 후 [🇨🇳 중국 전체 켜기] 1번만 터치"
            textSize = 10f
            setTextColor(Color.parseColor("#2E7D32"))
            setPadding(4, (8 * d).toInt(), 4, 0)
            setLineSpacing(0f, 1.3f)
        }
        root.addView(hint)
    }

    private fun startEmbeddedXrayService(alsoStartLocalVpn: Boolean) {
        val active = EmbeddedXrayManager.getActiveProfile(this)
        if (active == null) {
            showImportXrayDialog(autoStartAfter = true, alsoStartLocalVpn = alsoStartLocalVpn)
            return
        }
        if (WireGuardService.running) {
            stopWireGuard()
        }
        try {
            val intent = Intent(this, XrayService::class.java)
                .setAction("start")
                .putExtra("profileId", active.id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            if (alsoStartLocalVpn && !BraveVPNService.running) {
                uiHandler.postDelayed({
                    if (!isFinishing && !isDestroyed && !BraveVPNService.running && !WireGuardService.running) {
                        selectedMode = "local"
                        pendingNetwork = null
                        requestVpnPermissionAndStart("127.0.0.1")
                    }
                }, 450)
            }
            uiHandler.postDelayed({ refresh() }, 500)
        } catch (t: Throwable) {
            Toast.makeText(this, "내장 우회 시작 오류: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopEmbeddedXrayService() {
        try {
            if (XrayService.running || XrayService.starting) {
                startService(Intent(this, XrayService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, XrayService::class.java))
            }
        } catch (_: Throwable) {}
        uiHandler.postDelayed({ refresh() }, 400)
    }

    private fun activateKoreaNormalMode() {
        stopEmbeddedXrayService()
        UpstreamProxyManager.setEnabled(this, false)
        ServerService.serverInstance?.clearDnsCache()
        BraveVPNService.localSocksInstance?.clearDnsCache()
        if (WireGuardService.running) {
            stopWireGuard()
        }
        syncXrayCard()
        syncUpstreamCard()
        Toast.makeText(this, "한국 일반 모드: 내장 우회·외부 프록시·WireGuard 모두 OFF", Toast.LENGTH_SHORT).show()
    }

    private fun showImportXrayDialog(autoStartAfter: Boolean = false, alsoStartLocalVpn: Boolean = false) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clipText = try {
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        } catch (_: Throwable) { "" }

        val prefill = if (
            clipText.contains("vless://", ignoreCase = true) ||
            clipText.contains("hysteria2://", ignoreCase = true) ||
            clipText.contains("hy2://", ignoreCase = true) ||
            clipText.startsWith("{")
        ) clipText else ""

        val et = EditText(this).apply {
            hint = "vless://... 또는 hysteria2://... 링크(여러 줄 가능)를 붙여넣으세요"
            setSingleLine(false)
            minLines = 4
            maxLines = 8
            textSize = 12f
            setText(prefill)
            setPadding(24, 20, 24, 20)
        }

        AlertDialog.Builder(this)
            .setTitle("VLESS+Reality · Hysteria2 링크 붙여넣기")
            .setMessage("오라클 서버 설치 결과(vless://... 또는 hysteria2://...)를 통째로 붙여넣으면 자동 저장됩니다.")
            .setView(et)
            .setPositiveButton("저장") { _, _ ->
                val res = EmbeddedXrayManager.importLinks(this, et.text.toString())
                syncXrayCard()
                if (res.error.isNotEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("가져오기 실패")
                        .setMessage(res.error)
                        .setPositiveButton("확인", null)
                        .show()
                } else {
                    val activeName = res.activeProfile?.name ?: "프로필"
                    val msg = buildString {
                        append("${res.addedCount}개 프로필 저장 완료\n활성: $activeName")
                        if (res.warnings.isNotEmpty()) {
                            append("\n\n⚠️ 참고:\n").append(res.warnings.joinToString("\n"))
                        }
                    }
                    if (res.warnings.isNotEmpty()) {
                        AlertDialog.Builder(this)
                            .setTitle("프로필 저장됨")
                            .setMessage(msg)
                            .setPositiveButton("확인", null)
                            .show()
                    } else {
                        Toast.makeText(this, "${res.addedCount}개 저장됨 ($activeName)", Toast.LENGTH_SHORT).show()
                    }
                    if (autoStartAfter || XrayService.running) {
                        startEmbeddedXrayService(alsoStartLocalVpn = alsoStartLocalVpn)
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showProfilePickerDialog() {
        val list = EmbeddedXrayManager.getProfiles(this)
        if (list.isEmpty()) {
            showImportXrayDialog()
            return
        }
        val activeId = EmbeddedXrayManager.getActiveProfileId(this)
        val labels = list.map { p ->
            val mark = if (p.id == activeId) "● " else "○ "
            "$mark${p.name}\n   ${p.summary}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("저장된 우회 프로필 (${list.size}개)")
            .setItems(labels) { _, idx ->
                val chosen = list[idx]
                EmbeddedXrayManager.setActiveProfileId(this, chosen.id)
                syncXrayCard()
                Toast.makeText(this, "선택됨: ${chosen.name}", Toast.LENGTH_SHORT).show()
                if (XrayService.running) {
                    startEmbeddedXrayService(alsoStartLocalVpn = false)
                }
            }
            .setNeutralButton("선택 프로필 삭제") { _, _ ->
                val current = EmbeddedXrayManager.getActiveProfile(this)
                if (current != null) {
                    EmbeddedXrayManager.deleteProfile(this, current.id)
                    syncXrayCard()
                    Toast.makeText(this, "삭제됨: ${current.name}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun buildEmbeddedXrayCard(d: Float): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
            setBackgroundColor(Color.WHITE)
            elevation = 4f
        }
        val titleTv = TextView(this).apply {
            text = "🚀 내장 중국 우회 (VLESS+Reality · Hysteria2)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0D47A1"))
        }
        val statusTv = TextView(this).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
        }
        xrayStatusTv = statusTv

        val profileTv = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#455A64"))
            setBackgroundColor(Color.parseColor("#F5F7FA"))
            setPadding((8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
        }
        xrayProfileTv = profileTv

        val manageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnPaste = Button(this).apply {
            text = "📋 링크 붙여넣기"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#37474F"))
            setTextColor(Color.WHITE)
            setOnClickListener { showImportXrayDialog() }
        }
        val btnPick = Button(this).apply {
            text = "🔀 프로필 선택/삭제"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#EEF2F7"))
            setTextColor(Color.parseColor("#1565C0"))
            setOnClickListener { showProfilePickerDialog() }
        }
        manageRow.addView(btnPaste, LinearLayout.LayoutParams(0, (42 * d).toInt(), 1f).apply {
            setMargins(0, 0, (4 * d).toInt(), 0)
        })
        manageRow.addView(btnPick, LinearLayout.LayoutParams(0, (42 * d).toInt(), 1f).apply {
            setMargins((4 * d).toInt(), 0, 0, 0)
        })

        val toggleBtn = Button(this).apply {
            text = "🚀 내장 우회만 켜기 (VLESS · Hysteria2)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setOnClickListener {
                if (XrayService.running || XrayService.starting) {
                    stopEmbeddedXrayService()
                } else {
                    startEmbeddedXrayService(alsoStartLocalVpn = false)
                }
            }
        }
        btnXrayToggle = toggleBtn

        val oneTapRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnChinaAll = Button(this).apply {
            text = "🇨🇳 중국 전체 켜기\n(내장 우회+이 폰 보호)"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#B71C1C"))
            setTextColor(Color.WHITE)
            setOnClickListener { startEmbeddedXrayService(alsoStartLocalVpn = true) }
        }
        val btnKoreaNormal = Button(this).apply {
            text = "🇰🇷 한국 일반\n(우회 · WG 끄기)"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#546E7A"))
            setTextColor(Color.WHITE)
            setOnClickListener { activateKoreaNormalMode() }
        }
        oneTapRow.addView(btnChinaAll, LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f).apply {
            setMargins(0, 0, (4 * d).toInt(), 0)
        })
        oneTapRow.addView(btnKoreaNormal, LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f).apply {
            setMargins((4 * d).toInt(), 0, 0, 0)
        })

        card.addView(titleTv)
        card.addView(statusTv)
        card.addView(profileTv, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(0, 0, 0, (8 * d).toInt())
        })
        card.addView(manageRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(0, 0, 0, (6 * d).toInt())
        })
        card.addView(toggleBtn, LinearLayout.LayoutParams(-1, (44 * d).toInt()).apply {
            setMargins(0, 0, 0, (6 * d).toInt())
        })
        card.addView(oneTapRow)
        syncXrayCard()
        return card
    }

    private fun applyUpstreamState(endpoint: String?, enable: Boolean, label: String) {
        if (!endpoint.isNullOrBlank()) {
            UpstreamProxyManager.setEndpoint(this, endpoint)
            upstreamHostEt?.setText(UpstreamProxyManager.getEndpointText(this))
        }
        UpstreamProxyManager.setEnabled(this, enable)
        ServerService.serverInstance?.clearDnsCache()
        BraveVPNService.localSocksInstance?.clearDnsCache()
        syncUpstreamCard()
        if (BraveVPNService.running) {
            reapplyFirewallIfActive()
        } else {
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openInstalledProxyApp() {
        val apps = UpstreamProxyManager.findInstalledProxyApps(this)
        if (apps.isEmpty()) {
            Toast.makeText(
                this,
                "v2rayNG 또는 NekoBox가 설치되어 있지 않습니다.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (apps.size == 1) {
            val intent = packageManager.getLaunchIntentForPackage(apps[0].second)
            if (intent != null) startActivity(intent)
            return
        }
        val names = apps.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("실행할 프록시 앱 선택")
            .setItems(names) { _, idx ->
                val intent = packageManager.getLaunchIntentForPackage(apps[idx].second)
                if (intent != null) startActivity(intent)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun buildUpstreamProxyCard(d: Float): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.WHITE)
        }
        val sw = Switch(this).apply {
            text = "🔧 외부 프록시 수동 연동 (선택: v2rayNG / NekoBox)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            isChecked = UpstreamProxyManager.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressUpstreamSwitch) return@setOnCheckedChangeListener
                val raw = upstreamHostEt?.text?.toString()?.trim().orEmpty()
                applyUpstreamState(
                    raw.ifEmpty { null },
                    isChecked,
                    "외부 프록시 우회 ${if (isChecked) "ON" else "OFF"} 즉시 적용됨"
                )
            }
        }
        swUpstreamMain = sw

        val statusTv = TextView(this).apply {
            textSize = 12f
            setPadding(0, (4 * d).toInt(), 0, (6 * d).toInt())
        }
        upstreamStatusTv = statusTv

        // ★ 원터치 포트/모드 프리셋 버튼 줄
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnV2ray = Button(this).apply {
            text = "v2rayNG\n10808 ON"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                applyUpstreamState("127.0.0.1:10808", true, "v2rayNG (127.0.0.1:10808) ON 적용")
            }
        }
        val btnNeko = Button(this).apply {
            text = "NekoBox\n2080 ON"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#00838F"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                applyUpstreamState("127.0.0.1:2080", true, "NekoBox (127.0.0.1:2080) ON 적용")
            }
        }
        val btnKoreaOff = Button(this).apply {
            text = "한국 일반\n프록시 OFF"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#546E7A"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                applyUpstreamState(null, false, "외부 프록시 OFF (한국 일반 모드)")
            }
        }
        presetRow.addView(btnV2ray, LinearLayout.LayoutParams(0, (46 * d).toInt(), 1f).apply {
            setMargins(0, 0, (4 * d).toInt(), 0)
        })
        presetRow.addView(btnNeko, LinearLayout.LayoutParams(0, (46 * d).toInt(), 1f).apply {
            setMargins((2 * d).toInt(), 0, (2 * d).toInt(), 0)
        })
        presetRow.addView(btnKoreaOff, LinearLayout.LayoutParams(0, (46 * d).toInt(), 1f).apply {
            setMargins((4 * d).toInt(), 0, 0, 0)
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val et = EditText(this).apply {
            hint = "127.0.0.1:10808"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13f
            setText(UpstreamProxyManager.getEndpointText(this@MainActivity))
            setBackgroundColor(Color.parseColor("#F5F7FA"))
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
        }
        upstreamHostEt = et

        val testBtn = Button(this).apply {
            text = "저장/테스트"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#00695C"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                val raw = et.text.toString().trim()
                if (!UpstreamProxyManager.setEndpoint(this@MainActivity, raw)) {
                    Toast.makeText(this@MainActivity, "형식 오류 (예: 127.0.0.1:10808)", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                et.setText(UpstreamProxyManager.getEndpointText(this@MainActivity))
                syncUpstreamCard()
                val h = UpstreamProxyManager.getHost(this@MainActivity)
                val p = UpstreamProxyManager.getPort(this@MainActivity)
                Toast.makeText(this@MainActivity, "연결 테스트 중...", Toast.LENGTH_SHORT).show()
                thread(isDaemon = true) {
                    val res = UpstreamProxyManager.testConnection(h, p)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("외부 SOCKS5 연결 테스트")
                                .setMessage(res)
                                .setPositiveButton("확인", null)
                                .show()
                        }
                    }
                }
                if (UpstreamProxyManager.isEnabled(this@MainActivity) && BraveVPNService.running) {
                    reapplyFirewallIfActive()
                }
            }
        }

        val launchBtn = Button(this).apply {
            text = "프록시 앱 열기 (v2rayNG / NekoBox)"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#EEF2F7"))
            setTextColor(Color.parseColor("#1565C0"))
            setOnClickListener { openInstalledProxyApp() }
        }

        row.addView(et, LinearLayout.LayoutParams(0, -2, 1f).apply {
            setMargins(0, 0, (8 * d).toInt(), 0)
        })
        row.addView(testBtn, LinearLayout.LayoutParams(-2, (40 * d).toInt()))

        val descTv = TextView(this).apply {
            text = "v2rayNG/NekoBox를 '프록시 전용'으로 켜두면 MyInternet 방화벽·광고차단·핫스팟과 동시에 동작합니다."
            textSize = 11f
            setTextColor(Color.parseColor("#777777"))
            setPadding(0, (6 * d).toInt(), 0, 0)
        }

        card.addView(sw)
        card.addView(statusTv)
        card.addView(presetRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(0, 0, 0, (8 * d).toInt())
        })
        card.addView(row)
        card.addView(launchBtn, LinearLayout.LayoutParams(-1, (38 * d).toInt()).apply {
            setMargins(0, (6 * d).toInt(), 0, 0)
        })
        card.addView(descTv)
        syncUpstreamCard()
        return card
    }

    private fun buildToggleCard(d: Float, title: String, desc: String, key: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.WHITE)
        }
        val sw = Switch(this).apply {
            text = title
            textSize = 14f
            isChecked = FeatureFlags.isEnabled(context, key)
            setOnCheckedChangeListener { _, isChecked ->
                FeatureFlags.setEnabled(context, key, isChecked)
                applyFeatureChange(key, isChecked)
            }
        }
        val descTv = TextView(this).apply {
            text = desc
            textSize = 11f
            setTextColor(Color.parseColor("#888888"))
            setPadding(0, (4 * d).toInt(), 0, 0)
        }
        card.addView(sw)
        card.addView(descTv)
        return card
    }

    private fun getAdGuardStatus(): String {
        if (!FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)) return "🚫 광고 차단: OFF"
        val blocked = AdBlockFilterManager.size()
        val allowed = AdBlockFilterManager.whitelistSize()
        return if (blocked == 0) "🚫 광고 차단: 필터 로딩 대기 중..."
        else "🚫 광고 차단: 필터 ${blocked}개 / 게임 허용 ${allowed}개"
    }

    private fun getDnsStatus(): String {
        return if (FeatureFlags.isEnabled(this, FeatureFlags.DNS_ENABLED))
            "🛡️ DNS 보호: ON (DoH 1.1.1.1 암호화)" else "🛡️ DNS 보호: OFF (일반 시스템 DNS)"
    }

    private fun applyFeatureChange(key: String, enabled: Boolean) {
        when (key) {
            FeatureFlags.ADBLOCK_ENABLED -> {
                if (enabled && AdBlockFilterManager.size() == 0) {
                    thread(isDaemon = true) { AdBlockFilterManager.load(applicationContext) }
                }
                if (BraveVPNService.running) {
                    try {
                        startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                    } catch (_: Throwable) {}
                }
                adblockStatusTv?.text = getAdGuardStatus()
                Toast.makeText(
                    this,
                    "광고 차단 ${if (enabled) "ON" else "OFF"} (끊김 없이 즉시 적용됨)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            FeatureFlags.DNS_ENABLED -> {
                ServerService.serverInstance?.clearDnsCache()
                BraveVPNService.localSocksInstance?.clearDnsCache()
                if (BraveVPNService.running) {
                    try {
                        startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                    } catch (_: Throwable) {}
                }
                dnsStatusTv?.text = getDnsStatus()
                Toast.makeText(
                    this,
                    "DNS 보호 ${if (enabled) "ON (DoH)" else "OFF (일반 DNS)"} 즉시 적용됨",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}
EOF_MYINTERNET_FILE_17
echo "Updated: app/src/main/java/com/myinternet/share/MainActivity.kt"

# --- Embedded Xray Core (libv2ray.aar) setup ---
mkdir -p app/libs
AAR_FILE="app/libs/libv2ray.aar"
AAR_URL="https://github.com/2dust/AndroidLibXrayLite/releases/latest/download/libv2ray.aar"
AAR_SIZE=0
if [ -f "$AAR_FILE" ]; then
  AAR_SIZE=$(wc -c < "$AAR_FILE" 2>/dev/null || echo 0)
fi
if [ "$AAR_SIZE" -lt 1000000 ]; then
  echo "Downloading libv2ray.aar (AndroidLibXrayLite)..."
  if command -v curl >/dev/null 2>&1; then
    curl -fL --retry 3 --connect-timeout 15 -o "${AAR_FILE}.tmp" "$AAR_URL"
  elif command -v wget >/dev/null 2>&1; then
    wget -q --show-progress -O "${AAR_FILE}.tmp" "$AAR_URL"
  else
    echo "❌ curl 또는 wget이 필요합니다. pkg install curl 후 다시 실행하세요."
    exit 1
  fi
  NEW_SIZE=$(wc -c < "${AAR_FILE}.tmp" 2>/dev/null || echo 0)
  if [ "$NEW_SIZE" -lt 1000000 ]; then
    rm -f "${AAR_FILE}.tmp"
    echo "❌ libv2ray.aar 다운로드 실패 (파일 크기 비정상). 네트워크 확인 후 다시 실행하세요."
    exit 1
  fi
  mv "${AAR_FILE}.tmp" "$AAR_FILE"
  echo "✅ libv2ray.aar 준비 완료 ($(ls -lh "$AAR_FILE" | awk '{print $5}'))"
else
  echo "✅ 기존 libv2ray.aar 확인됨"
fi

GRADLE_FILE=""
DEP_LINE=""
if [ -f "app/build.gradle.kts" ]; then
  GRADLE_FILE="app/build.gradle.kts"
  DEP_LINE='    implementation(files("libs/libv2ray.aar"))'
elif [ -f "app/build.gradle" ]; then
  GRADLE_FILE="app/build.gradle"
  DEP_LINE="    implementation files('libs/libv2ray.aar')"
fi
if [ -n "$GRADLE_FILE" ]; then
  if grep -qE "libv2ray\.aar|\*\.aar" "$GRADLE_FILE"; then
    echo "✅ $GRADLE_FILE 에 libv2ray.aar 의존성이 이미 있습니다."
  elif grep -qE "dependencies[[:space:]]*\{" "$GRADLE_FILE"; then
    cp "$GRADLE_FILE" "${GRADLE_FILE}.bak_v14"
    awk -v dep="$DEP_LINE" '!done && /dependencies[[:space:]]*\{/ { print; print dep; done=1; next } { print }' "$GRADLE_FILE" > "${GRADLE_FILE}.tmp"
    mv "${GRADLE_FILE}.tmp" "$GRADLE_FILE"
    echo "✅ $GRADLE_FILE 업데이트 완료 (백업: ${GRADLE_FILE}.bak_v14)"
  else
    echo "⚠️ $GRADLE_FILE 에서 dependencies 블록을 찾지 못했습니다. 수동으로 추가하세요: $DEP_LINE"
  fi
fi

if [ -f "app/proguard-rules.pro" ] && ! grep -q "libv2ray" "app/proguard-rules.pro"; then
  printf "\n-keep class libv2ray.** { *; }\n-keep class go.** { *; }\n" >> "app/proguard-rules.pro"
  echo "✅ app/proguard-rules.pro R8 유지 규칙 추가 완료"
fi

echo "All 18 Android files updated successfully!"
echo "Run ./gradlew assembleRelease (or assembleDebug) to build."
