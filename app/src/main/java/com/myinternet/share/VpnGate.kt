package com.myinternet.share

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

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
    const val DEFAULT_LIMIT = 50

    /**
     * "최근 50개 추출" — 지금 받은 VPNGate 목록에서 유효한 설정만 골라
     * VPNGate 신뢰 점수(Score) → 측정 속도(Speed) → 핑(Ping) 순으로 상위 N개를 고른다.
     */
    fun selectTop(servers: List<VpnGateServer>, limit: Int = DEFAULT_LIMIT): List<VpnGateServer> {
        if (limit <= 0) return emptyList()
        return servers
            .filter { it.ovpn.isValid && it.ovpn.primaryRemote != null }
            .sortedWith(
                compareByDescending<VpnGateServer> { it.score }
                    .thenByDescending { it.speedBps }
                    .thenBy { if (it.pingMs > 0) it.pingMs else Int.MAX_VALUE }
                    .thenBy { it.ip }
            )
            .take(limit)
    }
}

object VpnGateClient {
    const val PRIMARY_URL = "https://www.vpngate.net/api/iphone/"
    val FALLBACK_URLS = listOf(
        "http://www.vpngate.net/api/iphone/",
        "https://www.vpngate.net/api/iphone/?format=csv"
    )
    const val CACHE_FILE = "vpngate_last.csv"

    fun fetchCsv(urlText: String, connectTimeoutMs: Int = 8000, readTimeoutMs: Int = 20000): String {
        val conn = (URL(urlText).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MyInternet/1.24 (Android)")
            setRequestProperty("Accept", "text/plain,*/*")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (!body.contains("OpenVPN_ConfigData_Base64") && !body.contains("*vpn_servers")) {
                throw IOException("VPNGate 응답 형식이 아닙니다")
            }
            return body
        } finally {
            conn.disconnect()
        }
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
