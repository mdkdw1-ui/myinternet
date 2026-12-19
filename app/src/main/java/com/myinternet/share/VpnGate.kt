package com.myinternet.share

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

/**
 * VPNGate 공식 API(https://www.vpngate.net/api/iphone/) 의 공개 OpenVPN 서버 목록.
 * 사용자의 표현("blockada 등으로 오픈 vpn 추출. 최근 50개")을 실제 표준인 VPNGate 목록으로 구현한다.
 */
data class VpnGateServer(
    val hostName: String,
    val ip: String,
    val score: Long,
    val pingMs: Int,
    val speedBps: Long,
    val countryLong: String,
    val countryShort: String,
    val sessions: Int,
    val uptimeSec: Long,
    val operator: String,
    val message: String,
    val configBase64: String,
    val ovpn: OvpnConfig
) {
    val id: String get() = "$ip:${ovpn.primaryRemote?.port ?: 0}/${ovpn.proto}"
    val country: String get() = countryLong.ifBlank { countryShort }.ifBlank { "?" }
    val speedMbps: Double get() = speedBps.coerceAtLeast(0L) / 1_000_000.0
}

data class VpnGateParseResult(
    val servers: List<VpnGateServer>,
    val totalRows: Int,
    val skippedRows: Int,
    val error: String = ""
)

data class VpnGateFetch(
    val result: VpnGateParseResult,
    val fromCache: Boolean,
    val sourceUrl: String,
    val warning: String = ""
)

object VpnGateCsvParser {

    /** 따옴표로 감싼 쉼표를 처리하는 최소 CSV 분리기. */
    fun splitCsvLine(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    cur.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        out += cur.toString()
                        cur.setLength(0)
                    }
                    else -> cur.append(c)
                }
            }
            i++
        }
        out += cur.toString()
        return out
    }

    fun decodeConfig(b64: String): String? {
        return try {
            val clean = b64.trim().replace("\r", "").replace("\n", "")
            if (clean.isEmpty()) return null
            val bytes = Base64.getMimeDecoder().decode(clean)
            val text = String(bytes, Charsets.UTF_8)
            text.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * VPNGate CSV 원문을 파싱한다.
     * 헤더(#HostName,IP,...,OpenVPN_ConfigData_Base64)의 열 이름을 기준으로 위치를 찾으므로
     * 열이 13개든 15개든(Operator/Message 추가 버전) 동작한다.
     */
    fun parse(csv: String): VpnGateParseResult {
        val text = csv.replace("\r\n", "\n").replace('\r', '\n')
        val lines = text.split('\n')
        val headerLine = lines.firstOrNull { it.trimStart().startsWith("#") && it.contains("OpenVPN_ConfigData_Base64", ignoreCase = true) }
            ?: return VpnGateParseResult(emptyList(), 0, 0, "VPNGate 헤더를 찾지 못했습니다")
        val header = splitCsvLine(headerLine.trimStart().removePrefix("#")).map { it.trim().lowercase() }
        fun col(vararg names: String): Int {
            for (n in names) {
                val i = header.indexOf(n.lowercase())
                if (i >= 0) return i
            }
            return -1
        }
        val iHost = col("hostname", "host")
        val iIp = col("ip")
        val iScore = col("score")
        val iPing = col("ping")
        val iSpeed = col("speed")
        val iCountryLong = col("countrylong")
        val iCountryShort = col("countryshort")
        val iSessions = col("numvpnsessions", "sessions")
        val iUptime = col("uptime")
        val iOperator = col("operator")
        val iMessage = col("message", "logtype")
        val iConfig = col("openvpn_configdata_base64", "openvpn_configdata")
        if (iConfig < 0 || iIp < 0) {
            return VpnGateParseResult(emptyList(), 0, 0, "VPNGate 헤더에 필요한 열이 없습니다")
        }

        val servers = ArrayList<VpnGateServer>()
        var rows = 0
        var skipped = 0
        for (line in lines) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            if (t.startsWith("*")) {
                if (rows > 0) break
                continue
            }
            rows++
            val f = splitCsvLine(line)
            if (f.size <= iConfig) {
                skipped++
                continue
            }
            val b64 = f[iConfig]
            val cfgText = decodeConfig(b64)
            if (cfgText == null) {
                skipped++
                continue
            }
            val ovpn = OvpnConfigParser.parse(cfgText)
            if (!ovpn.isValid || ovpn.primaryRemote == null) {
                skipped++
                continue
            }
            fun field(idx: Int): String = if (idx in f.indices) f[idx].trim() else ""
            val ip = field(iIp).ifEmpty { ovpn.primaryRemote!!.host }
            servers += VpnGateServer(
                hostName = field(iHost),
                ip = ip,
                score = field(iScore).toLongOrNull() ?: 0L,
                pingMs = field(iPing).toIntOrNull() ?: 0,
                speedBps = field(iSpeed).toLongOrNull() ?: 0L,
                countryLong = field(iCountryLong),
                countryShort = field(iCountryShort),
                sessions = field(iSessions).toIntOrNull() ?: 0,
                uptimeSec = field(iUptime).toLongOrNull() ?: 0L,
                operator = field(iOperator),
                message = field(iMessage),
                configBase64 = b64,
                ovpn = ovpn
            )
        }
        if (servers.isEmpty()) {
            return VpnGateParseResult(emptyList(), rows, skipped, "유효한 OpenVPN 설정이 없습니다")
        }
        return VpnGateParseResult(servers, rows, skipped)
    }
}

object VpnGateSelector {
    /** v1.28: 프로브 대상 상한 — 전체 VPNGate 목록에서 최대 150개까지 추린다. */
    const val DEFAULT_LIMIT = 150

    /** 같은 /16 대역에서 앞순위에 먼저 배치할 최대 개수 (v1.26). */
    const val MAX_PER_PREFIX16 = 2

    /**
     * v1.28: 일본(JP) 서버 중 잘 알려진 공용 대역(/16).
     * 219.100.37.* (츠쿠바대 공용 VPNGate 대역), 130.158.75.* (VPNGate 공식 서버 대역)처럼
     * 서버가 몰린 대역은 JP 후보 중에서도 맨 뒤로 배치한다.
     */
    val WELL_KNOWN_SHARED_JP_PREFIX16 = setOf("219.100", "130.158")

    /**
     * IPv4 주소의 /16 대역 키("a.b")를 돌려준다.
     * 예: 219.100.37.12 → "219.100". IPv4 리터럴이 아니면 정규화한 주소 문자열 자체를 키로 쓴다.
     */
    fun prefix16(ip: String): String {
        val clean = ip.trim()
        val b = Socks5Protocol.parseIpv4(clean) ?: return clean.lowercase()
        return "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}"
    }

    /**
     * 이미 선호 순서로 정렬된 목록을 /16 대역 다양성 기준으로 재배치한다 (v1.26).
     *
     *  1라운드: 각 /16 대역에서 1개씩 (선호 순서대로 → 서로 다른 대역이 먼저)
     *  2라운드: 각 /16 대역에서 두 번째 1개씩 (최대 [MAX_PER_PREFIX16]개)
     *  3라운드: 남은 자리는 원래 선호 순서대로 채운다.
     *
     * 이렇게 하면 일본 츠쿠바대 공용 대역(219.100.37.*)처럼 한 /16 에 몰린 서버가
     * 상위권을 독점하지 못하고, 여러 대역·국가 서버가 골고루 앞순위에 오른다.
     */
    fun <T> diversifyByPrefix16(
        ranked: List<T>,
        limit: Int = ranked.size,
        prefixOf: (T) -> String
    ): List<T> {
        if (limit <= 0 || ranked.isEmpty()) return emptyList()
        val out = ArrayList<T>(minOf(limit, ranked.size))
        val selected = BooleanArray(ranked.size)
        val used = HashMap<String, Int>()

        // 1라운드: 대역마다 첫 1개
        for (i in ranked.indices) {
            if (out.size >= limit) break
            val p = prefixOf(ranked[i])
            if (used.getOrDefault(p, 0) == 0) {
                selected[i] = true
                used[p] = 1
                out += ranked[i]
            }
        }
        // 2라운드 이후: 대역마다 두 번째까지
        for (round in 2..MAX_PER_PREFIX16) {
            if (out.size >= limit) break
            for (i in ranked.indices) {
                if (out.size >= limit) break
                if (selected[i]) continue
                val p = prefixOf(ranked[i])
                if (used.getOrDefault(p, 0) == round - 1) {
                    selected[i] = true
                    used[p] = round
                    out += ranked[i]
                }
            }
        }
        // 남은 자리는 원래 선호 순서대로
        for (i in ranked.indices) {
            if (out.size >= limit) break
            if (!selected[i]) {
                selected[i] = true
                out += ranked[i]
            }
        }
        return out
    }

    /**
     * 한국(KR) 서버인지 판별한다 (v1.27).
     * 국가 코드가 `KR` 이거나 국가명(countryLong)에 `korea` 가 포함되면(예: "Korea, Republic of")
     * 한국 서버로 본다.
     */
    fun isKorean(server: VpnGateServer): Boolean =
        server.countryShort.trim().equals("KR", ignoreCase = true) ||
            server.countryLong.contains("korea", ignoreCase = true)

    /** 목록에서 한국(KR) 서버를 모두 제외한다 (v1.27). */
    fun filterOutKorea(servers: List<VpnGateServer>): List<VpnGateServer> =
        servers.filterNot { isKorean(it) }

    /** 미국(US) 서버인지 판별한다 (v1.28). */
    fun isUs(server: VpnGateServer): Boolean =
        server.countryShort.trim().equals("US", ignoreCase = true) ||
            server.countryLong.contains("united states", ignoreCase = true)

    /** 일본(JP) 서버인지 판별한다 (v1.28). */
    fun isJapanese(server: VpnGateServer): Boolean =
        server.countryShort.trim().equals("JP", ignoreCase = true) ||
            server.countryLong.contains("japan", ignoreCase = true)

    /** 일본 서버 중 잘 알려진 공용 대역(219.100.*, 130.158.*)인지. */
    fun isWellKnownSharedJpPrefix(ip: String): Boolean =
        prefix16(ip) in WELL_KNOWN_SHARED_JP_PREFIX16

    /** 국가별 라운드로빈 키(가능하면 국가 코드, 없으면 국가명 소문자). */
    fun countryKey(server: VpnGateServer): String {
        val short = server.countryShort.trim().uppercase()
        if (short.isNotEmpty()) return short
        val long = server.countryLong.trim().lowercase()
        return if (long.isNotEmpty()) long else "?"
    }

    /**
     * v1.28: 국가별 라운드로빈. 이미 품질순으로 정렬된 목록을 받아
     * 국가가 처음 등장한 순서(＝국가의 최고 품질 서버 순)대로 한 나라에서 1개씩 번갈아 뽑는다.
     * 나라 안에서도 /16 대역 다양성을 적용해 같은 대역이 연달아 나오지 않게 한다.
     */
    fun <T> roundRobinByCountry(
        ranked: List<T>,
        limit: Int = ranked.size,
        serverOf: (T) -> VpnGateServer
    ): List<T> {
        if (limit <= 0 || ranked.isEmpty()) return emptyList()
        val byCountry = LinkedHashMap<String, MutableList<T>>()
        for (item in ranked) {
            val key = countryKey(serverOf(item))
            byCountry.getOrPut(key) { ArrayList() } += item
        }
        val queues = byCountry.values.map { list ->
            diversifyByPrefix16(list, list.size) { prefix16(serverOf(it).ip) }
        }
        val out = ArrayList<T>(minOf(limit, ranked.size))
        var round = 0
        while (out.size < limit) {
            var any = false
            for (q in queues) {
                if (round < q.size) {
                    out += q[round]
                    any = true
                    if (out.size >= limit) break
                }
            }
            if (!any) break
            round++
        }
        return out
    }

    /**
     * v1.28: 미국(US)·비주류 국가 우선 정렬. 이미 품질순으로 정렬된 목록을 받아
     *  1순위 US — 품질 순 + /16 대역 다양성
     *  2순위 그 외 국가(JP·KR 제외) — 국가별 라운드로빈 + /16 대역 다양성
     *  3순위 JP — 일반 대역 먼저, 219.100.* 같은 유명 공용 대역은 맨 뒤로
     * 순서로 재배치한다. (KR 제외는 [selectTop]·호출부에서 먼저 적용한다.)
     */
    fun <T> prioritizeUsFirst(
        ranked: List<T>,
        limit: Int = ranked.size,
        serverOf: (T) -> VpnGateServer
    ): List<T> {
        if (limit <= 0 || ranked.isEmpty()) return emptyList()
        val us = ArrayList<T>()
        val other = ArrayList<T>()
        val jpPlain = ArrayList<T>()
        val jpShared = ArrayList<T>()
        for (item in ranked) {
            val s = serverOf(item)
            when {
                isUs(s) -> us += item
                isJapanese(s) -> if (isWellKnownSharedJpPrefix(s.ip)) jpShared += item else jpPlain += item
                else -> other += item
            }
        }
        val out = ArrayList<T>(minOf(limit, ranked.size))
        out += diversifyByPrefix16(us, limit) { prefix16(serverOf(it).ip) }
        if (out.size < limit) out += roundRobinByCountry(other, limit - out.size, serverOf)
        if (out.size < limit) out += diversifyByPrefix16(jpPlain, limit - out.size) { prefix16(serverOf(it).ip) }
        if (out.size < limit) out += diversifyByPrefix16(jpShared, limit - out.size) { prefix16(serverOf(it).ip) }
        return out.take(limit)
    }

    /**
     * "최근 50개 추출" — 지금 받은 VPNGate 목록에서 유효한 설정만 골라
     * VPNGate 측정 속도(Speed) → 핑(Ping) → 점수(Score) 순으로 정렬한 뒤,
     * /16 대역 다양성([diversifyByPrefix16])을 적용해 상위 N개를 고른다 (v1.26).
     *
     * v1.28: 기본 상한을 150개로 늘리고, preferUs=true면
     * US → 비주류 국가(국가별 라운드로빈) → JP(공용 대역은 맨 뒤) 순으로 배치한다.
     * v1.29: 기본 정렬을 점수(Score) 우선에서 **측정 속도(Speed) 우선**으로 바꿔,
     * 150개 후보에 느린 서버가 앞을 차지하지 않게 한다. preferUs=true여도 그 안에서
     * 미국(US) 서버를 속도 빠른 순으로 먼저 담는다(체크 순서는 프로브 후 rankUsable의 속도순).
     *
     * @param excludeKr true면 한국(KR) 서버를 먼저 걸러낸 뒤 상위 N개를 고른다 (v1.27).
     * @param preferUs true면 미국(US) 서버를 최우선, 일본(JP)을 후순위로 배치한다 (v1.28).
     */
    fun selectTop(
        servers: List<VpnGateServer>,
        limit: Int = DEFAULT_LIMIT,
        excludeKr: Boolean = false,
        preferUs: Boolean = false
    ): List<VpnGateServer> {
        if (limit <= 0) return emptyList()
        val valid = servers.filter { it.ovpn.isValid && it.ovpn.primaryRemote != null }
        val eligible = if (excludeKr) filterOutKorea(valid) else valid
        val sorted = eligible.sortedWith(
            compareByDescending<VpnGateServer> { it.speedBps }
                .thenBy { if (it.pingMs > 0) it.pingMs else Int.MAX_VALUE }
                .thenByDescending { it.score }
                .thenBy { it.ip }
        )
        if (preferUs) return prioritizeUsFirst(sorted, limit) { it }
        return diversifyByPrefix16(sorted, limit) { prefix16(it.ip) }
    }
}

object VpnGateClient {
    const val PRIMARY_URL = "https://www.vpngate.net/api/iphone/"
    val FALLBACK_URLS = listOf(
        "http://www.vpngate.net/api/iphone/",
        "https://www.vpngate.net/api/iphone/?format=csv"
    )
    const val CACHE_FILE = "vpngate_last.csv"
    const val VPNGATE_HOST = "www.vpngate.net"

    /** DoH(JSON) A레코드 조회 순서 — Cloudflare → Google → AliDNS (v1.25). */
    val DOH_ENDPOINTS = listOf(
        "https://1.1.1.1/dns-query?name=www.vpngate.net&type=A",
        "https://dns.google/resolve?name=www.vpngate.net&type=A",
        "https://223.5.5.5/resolve?name=www.vpngate.net&type=A"
    )

    /**
     * 최후 IPv4 폴백 풀 — 공식 VPNGate(츠쿠바대) 서버 IPv4.
     * 시스템 DNS 가 `::`/`0.0.0.0` 을 주거나 DoH 까지 막힌 망에서도 붙도록 한다.
     */
    val FALLBACK_IPV4_POOL = listOf(
        "130.158.75.35", "130.158.75.36", "130.158.75.38", "130.158.75.40",
        "130.158.75.42", "130.158.75.44", "130.158.75.48"
    )

    /** 활성 로컬 SOCKS5 프록시 후보(내장 Xray SOCKS-in). */
    val LOCAL_SOCKS_CANDIDATES = listOf("127.0.0.1" to EmbeddedXrayManager.DEFAULT_SOCKS_PORT)

    private const val USER_AGENT = "MyInternet/1.30 (Android)"
    private const val MAX_BODY_BYTES = 32 * 1024 * 1024
    private const val MAX_REDIRECTS = 3
    private const val DOH_CONNECT_TIMEOUT_MS = 3500
    private const val DOH_READ_TIMEOUT_MS = 7000

    internal data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: String
    )

    // ── 주소·응답 파싱 헬퍼 (순수 로직 · JVM 단위 테스트 대상) ──────────────

    /**
     * DNS 결과에서 `::`(IPv6 미지정), `0.0.0.0`, 루프백, 멀티캐스트, 링크로컬을 걸러내고
     * IPv4 를 먼저, IPv6 를 뒤에 둔다. 같은 주소는 한 번만 남긴다.
     */
    internal fun filterValidAddresses(addresses: List<InetAddress>): List<InetAddress> {
        val seen = HashSet<String>()
        val usable = ArrayList<InetAddress>()
        for (a in addresses) {
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isMulticastAddress || a.isLinkLocalAddress) continue
            val host = a.hostAddress ?: continue
            if (!seen.add(host)) continue
            usable += a
        }
        return usable.sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    /** IPv4 리터럴인지 + 0.0.0.0/8·루프백·링크로컬·멀티캐스트·브로드캐스트가 아닌지. */
    internal fun isValidIpv4(text: String): Boolean {
        val b = Socks5Protocol.parseIpv4(text.trim()) ?: return false
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        if (first == 0 || first == 127 || first >= 224) return false
        if (first == 169 && second == 254) return false
        return true
    }

    /**
     * DoH JSON 응답에서 A 레코드(type=1)의 IPv4 주소만 꺼낸다.
     * Cloudflare(`Status`,`Answer`)·Google·AliDNS(`status`,`answers`) 표기를 모두 받는다.
     * CNAME(type=5) 등 다른 타입과 무효 주소(`0.0.0.0`, `127.*`, `::`)는 버린다.
     */
    internal fun parseDohIpv4(json: String): List<String> {
        val out = ArrayList<String>()
        try {
            val root = JSONObject(json)
            val status = root.optInt("Status", root.optInt("status", 0))
            if (status != 0) return emptyList()
            val answers = root.optJSONArray("Answer") ?: root.optJSONArray("answers") ?: return emptyList()
            for (i in 0 until answers.length()) {
                val ans = answers.optJSONObject(i) ?: continue
                val type = ans.optInt("type", ans.optInt("Type", -1))
                if (type != 1) continue
                val data = ans.optString("data", "").ifEmpty { ans.optString("Data", "") }.trim()
                if (isValidIpv4(data)) out += data
            }
        } catch (_: Throwable) {
        }
        return out.distinct()
    }

    internal fun isIpLiteral(text: String): Boolean {
        val clean = text.trim().removePrefix("[").removeSuffix("]")
        if (Socks5Protocol.parseIpv4(clean) != null) return true
        return Socks5Protocol.parseIpv6(clean) != null
    }

    internal fun resolveValidAddresses(host: String): List<InetAddress> {
        return try {
            filterValidAddresses(InetAddress.getAllByName(host).toList())
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun dohEndpointsFor(host: String): List<String> {
        val preferred = try {
            DohSettings.queryUrl(host, App.instance)
        } catch (_: Throwable) {
            null
        }
        val base = if (host.equals(VPNGATE_HOST, ignoreCase = true)) DOH_ENDPOINTS else listOf(
            "https://1.1.1.1/dns-query?name=$host&type=A",
            "https://dns.google/resolve?name=$host&type=A",
            "https://223.5.5.5/resolve?name=$host&type=A"
        )
        return (listOfNotNull(preferred) + base).distinct()
    }

    private fun isVpnGateHost(host: String): Boolean =
        host.equals(VPNGATE_HOST, ignoreCase = true) || host.endsWith(".vpngate.net", ignoreCase = true)

    private fun errText(t: Throwable): String {
        val m = t.message?.trim().orEmpty()
        return (if (m.isEmpty()) t.javaClass.simpleName else m).take(140)
    }

    // ── HTTP/1.1 원문 처리 (chunked · Content-Length · EOF) ──────────────────

    internal fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val sizeLine = readAsciiLine(input, 1024) ?: throw IOException("chunk 크기 줄이 없습니다")
            val sizeText = sizeLine.substringBefore(';').trim()
            val size = sizeText.toIntOrNull(16) ?: throw IOException("chunk 크기를 해석할 수 없습니다")
            if (size == 0) {
                // 트레일러 헤더(있다면)를 빈 줄까지 소비한다.
                while (true) {
                    val trailer = readAsciiLine(input, 4096) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (size < 0 || total + size > MAX_BODY_BYTES) throw IOException("chunk 크기가 너무 큽니다")
            val chunk = readFixed(input, size) ?: throw IOException("chunk 데이터가 짧습니다")
            out.write(chunk)
            total += size
            readAsciiLine(input, 16) // 각 chunk 뒤 CRLF 소비
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream, maxLen: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            if (sb.length >= maxLen) throw IOException("HTTP 줄이 너무 깁니다")
            sb.append(b.toChar())
        }
    }

    private fun readFixed(input: InputStream, size: Int): ByteArray? {
        if (size == 0) return ByteArray(0)
        val buf = ByteArray(size)
        var off = 0
        while (off < size) {
            val r = input.read(buf, off, size - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    private fun readAllCapped(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            total += r
            if (total > MAX_BODY_BYTES) throw IOException("HTTP 응답이 너무 큽니다")
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    private fun readHeaderBlock(input: InputStream): ByteArray {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            when (matched) {
                0 -> matched = if (b == '\r'.code) 1 else 0
                1 -> matched = when (b) { '\n'.code -> 2; '\r'.code -> 1; else -> 0 }
                2 -> matched = when (b) { '\r'.code -> 3; '\n'.code -> 2; else -> 0 }
                else -> {
                    if (b == '\n'.code) { matched = 4; break }
                    matched = if (b == '\r'.code) 1 else 0
                }
            }
            if (buf.size() > 64 * 1024) throw IOException("HTTP 헤더가 너무 큽니다")
        }
        if (matched < 4) throw IOException("HTTP 응답 헤더가 끝나지 않았습니다")
        return buf.toByteArray()
    }

    internal fun readHttpResponse(input: InputStream): RawHttpResponse {
        val headerText = String(readHeaderBlock(input), Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val statusLine = lines.firstOrNull()?.trim().orEmpty()
        val code = statusLine.split(' ').filter { it.isNotEmpty() }.getOrNull(1)?.toIntOrNull()
            ?: throw IOException("HTTP 상태 줄 해석 실패: $statusLine")
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            headers[name] = if (headers.containsKey(name)) headers[name] + ", " + value else value
        }
        val te = headers["transfer-encoding"]?.lowercase().orEmpty()
        val bodyBytes: ByteArray = when {
            te.contains("chunked") -> readChunkedBody(input)
            headers["content-length"]?.trim()?.toLongOrNull() != null -> {
                val len = headers["content-length"]!!.trim().toLong()
                if (len < 0 || len > MAX_BODY_BYTES) throw IOException("응답 크기 오류: $len")
                readFixed(input, len.toInt()) ?: throw IOException("HTTP 본문이 짧습니다")
            }
            else -> readAllCapped(input)
        }
        return RawHttpResponse(code, headers, String(bodyBytes, Charsets.UTF_8))
    }

    private fun writeHttpRequest(
        out: OutputStream,
        host: String,
        port: Int,
        path: String,
        extraHeaders: Map<String, String>
    ) {
        val merged = linkedMapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/plain,*/*",
            "Accept-Encoding" to "identity",
            "Connection" to "close"
        )
        for ((k, v) in extraHeaders) {
            val existing = merged.keys.firstOrNull { it.equals(k, ignoreCase = true) }
            if (existing != null) merged.remove(existing)
            merged[k] = v
        }
        val hostHeader = when {
            port == 443 || port == 80 -> host
            host.contains(':') && !host.startsWith("[") -> "[$host]:$port"
            else -> "$host:$port"
        }
        val requestPath = if (path.startsWith("/")) path else "/$path"
        val sb = StringBuilder()
        sb.append("GET ").append(requestPath).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(hostHeader).append("\r\n")
        for ((k, v) in merged) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    // ── TLS(SNI + 호스트 검증) · 평문 · SOCKS5 경유 ──────────────────────────

    private fun exchangeTls(
        raw: Socket,
        host: String,
        port: Int,
        path: String,
        readTimeoutMs: Int,
        extraHeaders: Map<String, String> = emptyMap()
    ): RawHttpResponse {
        val factory = HttpsURLConnection.getDefaultSSLSocketFactory()
        val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
        try {
            ssl.useClientMode = true
            ssl.soTimeout = readTimeoutMs
            val params = ssl.sslParameters
            if (!isIpLiteral(host)) {
                params.serverNames = listOf(SNIHostName(host))
            }
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.startHandshake()
            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            if (!verifier.verify(host, ssl.session)) {
                throw SSLPeerUnverifiedException("TLS 호스트 이름 검증 실패: $host")
            }
            writeHttpRequest(ssl.getOutputStream(), host, port, path, extraHeaders)
            return readHttpResponse(BufferedInputStream(ssl.getInputStream()))
        } finally {
            try { ssl.close() } catch (_: Throwable) {}
        }
    }

    private fun exchangePlain(
        raw: Socket,
        host: String,
        port: Int,
        path: String,
        readTimeoutMs: Int,
        extraHeaders: Map<String, String> = emptyMap()
    ): RawHttpResponse {
        raw.soTimeout = readTimeoutMs
        writeHttpRequest(raw.getOutputStream(), host, port, path, extraHeaders)
        return readHttpResponse(BufferedInputStream(raw.getInputStream()))
    }

    private fun requestDirect(
        tls: Boolean,
        host: String,
        ip: String,
        port: Int,
        path: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        extraHeaders: Map<String, String> = emptyMap()
    ): RawHttpResponse {
        val addr = InetAddress.getByName(ip)
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress) throw IOException("무효 주소 $ip")
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(addr, port), connectTimeoutMs)
            return if (tls) exchangeTls(sock, host, port, path, readTimeoutMs, extraHeaders)
            else exchangePlain(sock, host, port, path, readTimeoutMs, extraHeaders)
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    /** 로컬 SOCKS5 프록시에 CONNECT 요청을 보내 터널 소켓을 연다. */
    internal fun openSocks5Connection(
        socksHost: String,
        socksPort: Int,
        destHost: String,
        destPort: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): Socket {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(socksHost, socksPort), connectTimeoutMs.coerceAtLeast(500))
            sock.soTimeout = readTimeoutMs
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            out.write(Socks5Protocol.greeting())
            out.flush()
            val greet = readFixed(inp, 2) ?: throw IOException("SOCKS5 인사 응답 없음")
            if ((greet[0].toInt() and 0xFF) != Socks5Protocol.VERSION) throw IOException("SOCKS5 프록시가 아닙니다")
            if ((greet[1].toInt() and 0xFF) != 0x00) throw IOException("SOCKS5 인증 방식 미지원(${greet[1].toInt() and 0xFF})")
            out.write(Socks5Protocol.connectRequest(destHost, destPort))
            out.flush()
            val head = readFixed(inp, 4) ?: throw IOException("SOCKS5 응답 없음")
            if ((head[0].toInt() and 0xFF) != Socks5Protocol.VERSION) throw IOException("SOCKS5 응답 형식 오류")
            val rep = head[1].toInt() and 0xFF
            if (rep != 0x00) throw IOException("SOCKS5 연결 실패: ${Socks5Protocol.describeReply(rep)}")
            when (head[3].toInt() and 0xFF) {
                Socks5Protocol.ATYP_IPV4 -> if (readFixed(inp, 4 + 2) == null) throw IOException("SOCKS5 응답이 짧습니다")
                Socks5Protocol.ATYP_IPV6 -> if (readFixed(inp, 16 + 2) == null) throw IOException("SOCKS5 응답이 짧습니다")
                Socks5Protocol.ATYP_DOMAIN -> {
                    val len = (readFixed(inp, 1)?.get(0)?.toInt() ?: -1) and 0xFF
                    if (len < 0 || readFixed(inp, len + 2) == null) throw IOException("SOCKS5 응답이 짧습니다")
                }
                else -> throw IOException("SOCKS5 주소 형식 오류")
            }
            return sock
        } catch (t: Throwable) {
            try { sock.close() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun requestViaSocks(
        socksHost: String,
        socksPort: Int,
        tls: Boolean,
        tlsHost: String,
        destHost: String,
        port: Int,
        path: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): RawHttpResponse {
        val sock = openSocks5Connection(socksHost, socksPort, destHost, port, connectTimeoutMs, readTimeoutMs)
        try {
            return if (tls) exchangeTls(sock, tlsHost, port, path, readTimeoutMs)
            else exchangePlain(sock, tlsHost, port, path, readTimeoutMs)
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    private fun detectOpenLocalSocks(): List<Pair<String, Int>> {
        val open = ArrayList<Pair<String, Int>>()
        for ((h, p) in LOCAL_SOCKS_CANDIDATES) {
            try {
                val s = Socket()
                try {
                    s.connect(InetSocketAddress(h, p), 250)
                } finally {
                    try { s.close() } catch (_: Throwable) {}
                }
                open += h to p
            } catch (_: Throwable) {
            }
        }
        return open
    }

    // ── DoH(JSON) IPv4 조회 ────────────────────────────────────────────────

    private fun resolveViaDoh(host: String, errors: MutableList<String>): List<String> {
        val found = LinkedHashSet<String>()
        for (endpoint in dohEndpointsFor(host)) {
            val epUrl = try { URL(endpoint) } catch (_: Throwable) { continue }
            val dohHost = epUrl.host ?: continue
            val dohPort = if (epUrl.port > 0) epUrl.port else 443
            val dohPath = buildString {
                append(epUrl.path.ifEmpty { "/" })
                if (epUrl.query != null) append('?').append(epUrl.query)
            }
            val headers = mapOf("Accept" to "application/dns-json")
            try {
                val resp: RawHttpResponse = if (isIpLiteral(dohHost)) {
                    val ip = dohHost.removePrefix("[").removeSuffix("]")
                    requestDirect(true, dohHost, ip, dohPort, dohPath, DOH_CONNECT_TIMEOUT_MS, DOH_READ_TIMEOUT_MS, headers)
                } else {
                    var response: RawHttpResponse? = null
                    var lastError: Throwable? = null
                    val ips = resolveValidAddresses(dohHost)
                        .mapNotNull { it.hostAddress }
                        .filter { isValidIpv4(it) }
                        .ifEmpty { listOf("8.8.8.8", "8.8.4.4") }
                    for (ip in ips) {
                        try {
                            response = requestDirect(true, dohHost, ip, dohPort, dohPath, DOH_CONNECT_TIMEOUT_MS, DOH_READ_TIMEOUT_MS, headers)
                            break
                        } catch (t: Throwable) {
                            lastError = t
                        }
                    }
                    response ?: throw (lastError ?: IOException("DoH 호스트 주소 없음"))
                }
                if (resp.statusCode !in 200..299) throw IOException("HTTP ${resp.statusCode}")
                val ips = parseDohIpv4(resp.body)
                if (ips.isEmpty()) throw IOException("A레코드 없음")
                found.addAll(ips)
                break
            } catch (t: Throwable) {
                errors += "DoH $dohHost: ${errText(t)}"
            }
        }
        return found.toList()
    }

    // ── 공개 진입점 ────────────────────────────────────────────────────────

    /**
     * VPNGate 목록 CSV 를 받는다 (v1.25 다중 경로).
     *  1) 시스템 DNS 의 유효 주소(IPv4 우선)로 직접 TLS(SNI + 호스트 검증)
     *  2) 활성 로컬 SOCKS5(127.0.0.1:10808 등) 경유
     *  3) DoH JSON A레코드 조회(1.1.1.1 → dns.google → 223.5.5.5) 후 IPv4 직접 연결
     *  4) DoH IPv4 를 로컬 SOCKS5 경유로도 시도
     *  5) 최후 폴백: 공식 VPNGate IPv4 풀
     */
    fun fetchCsv(urlText: String, connectTimeoutMs: Int = 8000, readTimeoutMs: Int = 20000): String {
        return fetchCsvInternal(urlText, connectTimeoutMs, readTimeoutMs, 0)
    }

    private fun fetchCsvInternal(
        urlText: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        depth: Int
    ): String {
        val url = try { URL(urlText) } catch (_: Throwable) { throw IOException("URL 형식 오류: $urlText") }
        val host = url.host ?: throw IOException("호스트 없음: $urlText")
        val tls = url.protocol.equals("https", ignoreCase = true)
        val port = if (url.port > 0) url.port else if (tls) 443 else 80
        val path = buildString {
            append(url.path.ifEmpty { "/" })
            if (url.query != null) append('?').append(url.query)
        }
        val perConnect = connectTimeoutMs.coerceIn(1000, 4000)
        val perRead = readTimeoutMs.coerceIn(2000, 12000)
        val errors = ArrayList<String>()
        val triedIps = LinkedHashSet<String>()
        val triedSocksIp = HashSet<String>()

        fun finish(resp: RawHttpResponse): String {
            val code = resp.statusCode
            if (code in 300..399) {
                val location = resp.headers["location"]?.trim().orEmpty()
                if (location.isNotEmpty() && depth < MAX_REDIRECTS) {
                    val next = try { URL(url, location).toString() } catch (_: Throwable) { location }
                    return fetchCsvInternal(next, connectTimeoutMs, readTimeoutMs, depth + 1)
                }
            }
            if (code !in 200..299) throw IOException("HTTP $code")
            val body = resp.body
            if (!body.contains("OpenVPN_ConfigData_Base64") && !body.contains("*vpn_servers")) {
                throw IOException("VPNGate 응답 형식이 아닙니다")
            }
            return body
        }

        // 1) 시스템 DNS → 유효 IPv4 우선 직접 TLS
        val systemAddrs = resolveValidAddresses(host)
        if (systemAddrs.isEmpty()) errors += "DNS($host) 유효 주소 없음"
        for (addr in systemAddrs) {
            val ip = addr.hostAddress ?: continue
            if (!triedIps.add(ip)) continue
            try {
                return finish(requestDirect(tls, host, ip, port, path, perConnect, perRead))
            } catch (t: Throwable) {
                errors += "$ip: ${errText(t)}"
            }
        }

        // 2) 로컬 SOCKS5 프록시(내장 Xray 등)가 실제로 열려 있으면 도메인으로 경유
        val openSocks = detectOpenLocalSocks()
        for ((sh, sp) in openSocks) {
            try {
                return finish(requestViaSocks(sh, sp, tls, host, host, port, path, perConnect, perRead.coerceAtMost(8000)))
            } catch (t: Throwable) {
                errors += "SOCKS $sh:$sp($host): ${errText(t)}"
            }
        }

        // 3) DoH JSON A레코드 조회 → IPv4 직접 연결
        val dohIps = resolveViaDoh(host, errors)
        for (ip in dohIps) {
            if (!triedIps.add(ip)) continue
            try {
                return finish(requestDirect(tls, host, ip, port, path, perConnect, perRead))
            } catch (t: Throwable) {
                errors += "DoH-IP $ip: ${errText(t)}"
            }
        }

        // 4) DoH 로 찾은 IPv4 를 로컬 SOCKS5 경유로도 시도 (프록시쪽 DNS 가 막혔을 때)
        for ((sh, sp) in openSocks) {
            for (ip in dohIps) {
                if (!triedSocksIp.add("$sh:$sp|$ip")) continue
                try {
                    return finish(requestViaSocks(sh, sp, tls, host, ip, port, path, perConnect, perRead.coerceAtMost(8000)))
                } catch (t: Throwable) {
                    errors += "SOCKS $sh:$sp($ip): ${errText(t)}"
                }
            }
        }

        // 5) 최후 IPv4 폴백 풀 (공식 VPNGate 츠쿠바대)
        if (isVpnGateHost(host)) {
            val fallbackConnect = perConnect.coerceAtMost(2500)
            for (ip in FALLBACK_IPV4_POOL) {
                if (triedIps.add(ip)) {
                    try {
                        return finish(requestDirect(tls, host, ip, port, path, fallbackConnect, perRead))
                    } catch (t: Throwable) {
                        errors += "폴백 $ip: ${errText(t)}"
                    }
                }
                for ((sh, sp) in openSocks) {
                    if (!triedSocksIp.add("$sh:$sp|$ip")) continue
                    try {
                        return finish(requestViaSocks(sh, sp, tls, host, ip, port, path, fallbackConnect, perRead.coerceAtMost(8000)))
                    } catch (t: Throwable) {
                        errors += "SOCKS폴백 $sh:$sp($ip): ${errText(t)}"
                    }
                }
            }
        }

        val summary = errors.distinct().take(10).joinToString("; ")
        throw IOException(if (summary.isEmpty()) "네트워크 경로 없음" else summary)
    }

    /**
     * 실시간 VPNGate 목록을 받아 파싱한다. 전부 실패하면 마지막 성공 캐시로 폴백한다.
     * @throws IOException 실시간·캐시 모두 실패한 경우
     */
    fun fetchServers(
        cacheDir: File?,
        onStage: ((String) -> Unit)? = null,
        urls: List<String> = listOf(PRIMARY_URL) + FALLBACK_URLS
    ): VpnGateFetch {
        val errors = ArrayList<String>()
        for (url in urls) {
            try {
                onStage?.invoke("VPNGate 최신 목록 받는 중…")
                val csv = fetchCsv(url)
                val parsed = VpnGateCsvParser.parse(csv)
                if (parsed.servers.isEmpty()) {
                    errors += "$url: ${parsed.error}"
                    continue
                }
                saveCache(cacheDir, csv)
                return VpnGateFetch(parsed, false, url)
            } catch (t: Throwable) {
                errors += "$url: ${t.message ?: t.javaClass.simpleName}"
            }
        }

        val cached = readCache(cacheDir)
        if (cached != null) {
            onStage?.invoke("VPNGate 접속 실패 — 저장된 목록 사용")
            val parsed = VpnGateCsvParser.parse(cached)
            if (parsed.servers.isNotEmpty()) {
                return VpnGateFetch(parsed, true, "cache", warning = errors.joinToString(" | ").take(300))
            }
        }
        throw IOException("VPNGate 목록을 받지 못했습니다 (${errors.firstOrNull() ?: "네트워크 오류"})")
    }

    private fun saveCache(cacheDir: File?, csv: String) {
        if (cacheDir == null) return
        try {
            cacheDir.mkdirs()
            val tmp = File(cacheDir, "$CACHE_FILE.tmp")
            tmp.writeText(csv, Charsets.UTF_8)
            val dst = File(cacheDir, CACHE_FILE)
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                dst.writeText(csv, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun readCache(cacheDir: File?): String? {
        if (cacheDir == null) return null
        return try {
            val f = File(cacheDir, CACHE_FILE)
            if (f.exists() && f.length() > 100) f.readText(Charsets.UTF_8) else null
        } catch (_: Throwable) {
            null
        }
    }
}
