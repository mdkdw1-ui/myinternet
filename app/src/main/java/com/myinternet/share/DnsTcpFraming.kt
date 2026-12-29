package com.myinternet.share

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream

/**
 * v1.38: 원격 클라이언트 로컬 릴레이(Socks5Server)의 UDP 53 → TCP DNS 포워딩을 위한
 * 순수 Kotlin 헬퍼.
 *
 *  - RFC 1035 DNS-over-TCP 프레이밍: [2바이트 big-endian 길이][DNS 본문] 인코딩/디코딩
 *  - SOCKS5 UDP 요청 헤더 파싱(RFC 1928: RSV(2) FRAG(1) ATYP DST.ADDR DST.PORT)
 *  - SOCKS5 UDP 응답 패킷 조립(원래 질의했던 목적지 IP/포트를 출발지로 사용)
 *
 * Android 클래스에 의존하지 않으므로 JVM 단위 테스트로 검증한다.
 */
object DnsTcpFraming {
    const val DNS_PORT = 53
    const val MAX_FRAME_LENGTH = 0xFFFF

    /** 업스트림으로 DNS-over-TCP 질의를 보낼 서버 목록(순서대로 시도, 실패 시 다음 서버). */
    val UPSTREAM_DNS_SERVERS: List<Pair<String, Int>> =
        listOf("1.1.1.1" to DNS_PORT, "8.8.8.8" to DNS_PORT)

    /** 길이를 2바이트 big-endian 으로. */
    fun encodeLength(length: Int): ByteArray {
        require(length in 0..MAX_FRAME_LENGTH) { "DNS-over-TCP 길이 범위 초과: $length" }
        return byteArrayOf(((length ushr 8) and 0xFF).toByte(), (length and 0xFF).toByte())
    }

    /** 2바이트 big-endian 길이를 정수로. */
    fun decodeLength(hi: Int, lo: Int): Int = ((hi and 0xFF) shl 8) or (lo and 0xFF)

    /** bytes[offset..offset+1] 의 2바이트 big-endian 길이를 정수로. */
    fun decodeLength(bytes: ByteArray, offset: Int = 0): Int {
        require(offset >= 0 && offset + 2 <= bytes.size) { "길이 필드를 읽을 수 없습니다(offset=$offset, size=${bytes.size})" }
        return decodeLength(bytes[offset].toInt(), bytes[offset + 1].toInt())
    }

    /** DNS 질의/응답 본문 앞에 2바이트 big-endian 길이를 붙여 TCP 프레임을 만든다. */
    fun frame(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty()) { "DNS 프레임 본문이 비어 있습니다" }
        require(payload.size <= MAX_FRAME_LENGTH) { "DNS 프레임 본문이 너무 큽니다: ${payload.size}" }
        return encodeLength(payload.size) + payload
    }

    /** [2바이트 길이 + 본문] 프레임에서 길이를 떼고 본문만 꺼낸다. 형식이 아니면 null. */
    fun extractFramePayload(frame: ByteArray): ByteArray? {
        if (frame.size < 2) return null
        val length = decodeLength(frame, 0)
        if (length == 0 || 2 + length > frame.size) return null
        return frame.copyOfRange(2, 2 + length)
    }

    /** [2바이트 길이 + 본문] 을 OutputStream 으로 보낸다. */
    fun writeFramed(out: OutputStream, payload: ByteArray) {
        out.write(frame(payload))
        out.flush()
    }

    /**
     * InputStream(DataInputStream)에서 [2바이트 길이 + 본문] 프레임 하나를 읽는다.
     * 스트림 끝(EOF)이면 null. 본문 길이가 0 이면 빈 배열.
     * @throws EOFException 길이 필드는 읽었는데 본문이 그 전에 끊긴 경우
     */
    fun readFramed(input: DataInputStream): ByteArray? {
        val length = try {
            input.readUnsignedShort()
        } catch (_: EOFException) {
            return null
        }
        if (length == 0) return ByteArray(0)
        val body = ByteArray(length)
        input.readFully(body)
        return body
    }

    /** SOCKS5 UDP 요청 헤더(RSV/FRAG/ATYP/DST.ADDR/DST.PORT) 파싱 결과. */
    data class Socks5UdpHeader(
        val atyp: Int,
        /** ATYP=1: IPv4 4바이트, ATYP=4: IPv6 16바이트, ATYP=3: 도메인 이름 바이트(길이 바이트 제외). */
        val dstAddr: ByteArray,
        val dstHost: String,
        val dstPort: Int,
        /** UDP 페이로드(DNS 질의 등)가 시작하는 오프셋. */
        val payloadOffset: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Socks5UdpHeader) return false
            return atyp == other.atyp &&
                dstAddr.contentEquals(other.dstAddr) &&
                dstHost == other.dstHost &&
                dstPort == other.dstPort &&
                payloadOffset == other.payloadOffset
        }

        override fun hashCode(): Int {
            var result = atyp
            result = 31 * result + dstAddr.contentHashCode()
            result = 31 * result + dstHost.hashCode()
            result = 31 * result + dstPort
            result = 31 * result + payloadOffset
            return result
        }
    }

    /**
     * SOCKS5 UDP 요청 패킷(buf[0..length-1])에서 헤더를 파싱한다.
     * RSV 가 0,0 이 아니거나 FRAG 가 0 이 아니거나 형식이 깨졌으면 null.
     */
    fun parseUdpHeader(buf: ByteArray, length: Int = buf.size): Socks5UdpHeader? {
        if (length < 10 || length > buf.size) return null
        if (buf[0].toInt() != 0 || buf[1].toInt() != 0 || buf[2].toInt() != 0) return null
        val atyp = buf[3].toInt() and 0xFF
        var idx = 4
        val addrBytes: ByteArray
        val host: String
        when (atyp) {
            Socks5Protocol.ATYP_IPV4 -> {
                if (idx + 4 > length) return null
                addrBytes = buf.copyOfRange(idx, idx + 4)
                host = "${addrBytes[0].toInt() and 0xFF}.${addrBytes[1].toInt() and 0xFF}." +
                    "${addrBytes[2].toInt() and 0xFF}.${addrBytes[3].toInt() and 0xFF}"
                idx += 4
            }
            Socks5Protocol.ATYP_IPV6 -> {
                if (idx + 16 > length) return null
                addrBytes = buf.copyOfRange(idx, idx + 16)
                host = ipv6Text(addrBytes)
                idx += 16
            }
            Socks5Protocol.ATYP_DOMAIN -> {
                if (idx + 1 > length) return null
                val l = buf[idx].toInt() and 0xFF
                idx += 1
                if (l == 0 || idx + l > length) return null
                addrBytes = buf.copyOfRange(idx, idx + l)
                host = String(addrBytes, Charsets.UTF_8)
                idx += l
            }
            else -> return null
        }
        if (idx + 2 > length) return null
        val port = decodeLength(buf[idx].toInt(), buf[idx + 1].toInt())
        return Socks5UdpHeader(atyp, addrBytes, host, port, idx + 2)
    }

    /**
     * SOCKS5 UDP 응답 패킷을 조립한다:
     * `00 00 00 ATYP DST.ADDR DST.PORT payload`
     * (원래 클라이언트가 질의했던 목적지 IP/포트를 출발지로 사용)
     */
    fun buildUdpResponse(atyp: Int, dstAddr: ByteArray, dstPort: Int, payload: ByteArray): ByteArray {
        require(dstPort in 0..MAX_FRAME_LENGTH) { "포트 범위 초과: $dstPort" }
        val out = ByteArrayOutputStream(4 + 1 + dstAddr.size + 2 + payload.size)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        when (atyp) {
            Socks5Protocol.ATYP_IPV4 -> {
                require(dstAddr.size == 4) { "IPv4 주소는 4바이트여야 합니다: ${dstAddr.size}" }
                out.write(Socks5Protocol.ATYP_IPV4)
                out.write(dstAddr)
            }
            Socks5Protocol.ATYP_IPV6 -> {
                require(dstAddr.size == 16) { "IPv6 주소는 16바이트여야 합니다: ${dstAddr.size}" }
                out.write(Socks5Protocol.ATYP_IPV6)
                out.write(dstAddr)
            }
            Socks5Protocol.ATYP_DOMAIN -> {
                require(dstAddr.isNotEmpty() && dstAddr.size <= 255) { "도메인 길이 오류: ${dstAddr.size}" }
                out.write(Socks5Protocol.ATYP_DOMAIN)
                out.write(dstAddr.size)
                out.write(dstAddr)
            }
            else -> throw IllegalArgumentException("지원하지 않는 ATYP=$atyp")
        }
        out.write((dstPort ushr 8) and 0xFF)
        out.write(dstPort and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    /** 질의 패킷의 헤더(목적지)를 그대로 출발지로 써서 DNS 응답 UDP 패킷을 조립한다. */
    fun buildUdpResponseFor(header: Socks5UdpHeader, dnsResponse: ByteArray): ByteArray =
        buildUdpResponse(header.atyp, header.dstAddr, header.dstPort, dnsResponse)

    private fun ipv6Text(addr: ByteArray): String {
        val sb = StringBuilder()
        for (i in 0 until 8) {
            if (i > 0) sb.append(':')
            val hi = addr[i * 2].toInt() and 0xFF
            val lo = addr[i * 2 + 1].toInt() and 0xFF
            sb.append(Integer.toHexString((hi shl 8) or lo))
        }
        return sb.toString()
    }

    // ── v1.42: 원격 클라이언트 DNS 개선(AAAA 차단 · 큰 응답 TC · 캐시) ─────────

    const val DNS_HEADER_SIZE = 12
    const val DNS_TYPE_A = 1
    const val DNS_TYPE_AAAA = 28

    /**
     * UDP(SOCKS5) 로 hev 에 돌려줄 수 있는 DNS 응답의 최대 크기(바이트).
     * hev 의 UDP 수신 버퍼는 UDP_BUF_SIZE(1500)+SOCKS5 헤더(256)=1756 이고,
     * 앱으로 가는 tun MTU 는 1420 이라 그보다 큰 응답은 잘리거나 버려진다.
     * 이 한도를 넘으면 TC(Truncated) 응답으로 바꿔 클라이언트가 TCP DNS 로 다시 묻게 한다.
     */
    const val MAX_UDP_RESPONSE_BYTES = 1300

    /** v1.42: DNS 응답 캐시 TTL 범위(초). */
    const val DNS_CACHE_MIN_TTL_SECONDS = 5
    const val DNS_CACHE_MAX_TTL_SECONDS = 60

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    /** 질의의 첫 질문(qname + qtype + qclass)이 끝나는 오프셋. 형식이 깨졌으면 -1. */
    fun questionEndOffset(msg: ByteArray, length: Int = msg.size): Int {
        if (length < DNS_HEADER_SIZE + 5 || length > msg.size) return -1
        var off = DNS_HEADER_SIZE
        while (true) {
            if (off >= length) return -1
            val len = msg[off].toInt() and 0xFF
            if (len == 0) {
                off += 1
                break
            }
            if ((len and 0xC0) != 0) return -1 // 질문 이름에는 압축 포인터가 쓰이지 않는다
            off += 1 + len
            if (off > length) return -1
        }
        if (off + 4 > length) return -1
        return off + 4
    }

    fun questionCount(msg: ByteArray): Int =
        if (msg.size < DNS_HEADER_SIZE) -1 else decodeLength(msg[4].toInt(), msg[5].toInt())

    private fun answerCount(msg: ByteArray): Int =
        if (msg.size < DNS_HEADER_SIZE) -1 else decodeLength(msg[6].toInt(), msg[7].toInt())

    /** 첫 질문의 타입(1=A, 28=AAAA, 65=HTTPS …). 형식이 깨졌으면 -1. */
    fun firstQuestionType(msg: ByteArray): Int {
        val end = questionEndOffset(msg)
        if (end < 0) return -1
        return decodeLength(msg[end - 4].toInt(), msg[end - 3].toInt())
    }

    /**
     * AAAA(IPv6 주소) 질의인가.
     * 원격 클라이언트 VPN 은 IPv4 주소·라우트만 받으므로, AAAA 응답이 오면 앱이 나갈 수 없는 IPv6 주소로
     * 먼저 연결을 시도하다 지연·실패한다. local 모드의 hev mapdns 도 AAAA 질의에는 빈 답을 준다.
     */
    fun isAaaaQuery(msg: ByteArray): Boolean =
        questionCount(msg) >= 1 && firstQuestionType(msg) == DNS_TYPE_AAAA

    /**
     * 같은 질문인지 가리는 캐시 키 — 질의에서 ID(앞 2바이트)만 뺀 나머지(질문 + EDNS 등).
     * 질문이 정확히 1개이고 형식이 온전할 때만 키를 만든다(아니면 null → 캐시 안 함).
     */
    fun queryCacheKey(query: ByteArray): String? {
        if (query.size <= DNS_HEADER_SIZE) return null
        if (questionCount(query) != 1) return null
        if (questionEndOffset(query) < 0) return null
        return hex(query.copyOfRange(2, query.size))
    }

    /** 캐시된 응답의 ID(앞 2바이트)를 새 질의의 ID 로 바꾼 사본. */
    fun rewriteId(response: ByteArray, query: ByteArray): ByteArray {
        if (response.size < DNS_HEADER_SIZE || query.size < 2) return response
        val out = response.copyOf()
        out[0] = query[0]
        out[1] = query[1]
        return out
    }

    /**
     * 질의와 같은 질문만 담고 답이 없는 응답을 만든다.
     * [rcode] 는 응답 코드(0=NOERROR, 2=SERVFAIL).
     */
    private fun questionOnlyResponse(query: ByteArray, rcode: Int): ByteArray? {
        if (query.size < DNS_HEADER_SIZE) return null
        val end = questionEndOffset(query)
        if (end < 0) return null
        val out = query.copyOfRange(0, end)
        out[2] = ((query[2].toInt() and 0x01) or 0x80).toByte() // QR=1, RD 유지
        out[3] = (0x80 or (rcode and 0x0F)).toByte()             // RA=1, RCODE
        out[4] = 0
        out[5] = 1                                               // QDCOUNT=1
        for (i in 6..11) out[i] = 0                              // AN/NS/AR=0
        return out
    }

    /**
     * 질의와 같은 질문만 담고 답이 없는 응답(NOERROR, ANCOUNT=0)을 만든다.
     * AAAA 질의를 빈 응답으로 돌려줄 때 쓴다(hev mapdns 가 local 모드에서 하는 것과 동일한 결과).
     */
    fun emptyNoDataResponse(query: ByteArray): ByteArray? = questionOnlyResponse(query, 0)

    const val DNS_RCODE_SERVFAIL = 2
    const val DNS_RCODE_REFUSED = 5

    /**
     * v1.43: 업스트림 DNS-over-TCP 가 모두 실패했을 때 클라이언트에 즉시 돌려줄 SERVFAIL 응답.
     * 응답이 없으면 클라이언트 리졸버가 5초씩 재시도하며 체감 끊김이 길어진다.
     */
    fun servfailResponse(query: ByteArray): ByteArray? = questionOnlyResponse(query, DNS_RCODE_SERVFAIL)

    /**
     * v1.43: 한 DNS 서버가 SERVFAIL·REFUSED 로 답하면 다른 서버(8.8.8.8 ↔ 1.1.1.1)로 넘어갈 가치가 있다.
     */
    fun shouldFailoverRcode(rcode: Int): Boolean =
        rcode == DNS_RCODE_SERVFAIL || rcode == DNS_RCODE_REFUSED

    /**
     * 응답을 TC(Truncated) 응답으로 바꾼다 — 헤더 + 첫 질문만 남기고 TC 비트를 세운다.
     * UDP 한도보다 큰 응답을 클라이언트가 TCP DNS 로 다시 질의하게 한다. 형식이 깨졌으면 null.
     */
    fun truncatedResponse(response: ByteArray): ByteArray? {
        if (response.size < DNS_HEADER_SIZE) return null
        val end = questionEndOffset(response)
        if (end < 0) return null
        val out = response.copyOfRange(0, end)
        out[2] = (out[2].toInt() or 0x02).toByte() // TC=1
        for (i in 6..11) out[i] = 0                // AN/NS/AR=0
        return out
    }

    /** 응답의 RCODE(0=NOERROR). 형식이 깨졌으면 -1. */
    fun responseRcode(response: ByteArray): Int =
        if (response.size < DNS_HEADER_SIZE) -1 else response[3].toInt() and 0x0F

    /** 압축 이름(포인터 0xC0) 또는 라벨 이름을 건너뛴 다음 오프셋. 형식이 깨졌으면 null. */
    private fun skipName(msg: ByteArray, start: Int): Int? {
        var off = start
        var guard = 0
        while (true) {
            if (off >= msg.size || guard++ > 255) return null
            val len = msg[off].toInt() and 0xFF
            if (len == 0) return off + 1
            if ((len and 0xC0) == 0xC0) return if (off + 2 <= msg.size) off + 2 else null
            if ((len and 0xC0) != 0) return null
            off += 1 + len
        }
    }

    /**
     * 응답의 답(answer) RR 들 중 가장 짧은 TTL(초). 압축 이름을 건너뛰며 ANSWER 섹션만 훑는다
     * (OPT RR 의 TTL 필드는 실제 TTL 이 아니어서 제외). 답이 없거나 형식이 깨졌으면 null.
     */
    fun minTtlSeconds(response: ByteArray): Int? {
        if (response.size < DNS_HEADER_SIZE) return null
        val qd = questionCount(response)
        val an = answerCount(response)
        if (qd < 0 || an <= 0) return null
        var off = DNS_HEADER_SIZE
        repeat(qd) {
            off = skipName(response, off) ?: return null
            if (off + 4 > response.size) return null
            off += 4
        }
        var min: Int? = null
        repeat(an) {
            off = skipName(response, off) ?: return null
            if (off + 10 > response.size) return null
            val ttl = ((response[off + 4].toInt() and 0xFF) shl 24) or
                ((response[off + 5].toInt() and 0xFF) shl 16) or
                ((response[off + 6].toInt() and 0xFF) shl 8) or
                (response[off + 7].toInt() and 0xFF)
            val rdLen = decodeLength(response[off + 8].toInt(), response[off + 9].toInt())
            off += 10 + rdLen
            if (off > response.size) return null
            if (min == null || ttl < min!!) min = ttl
        }
        return min
    }

    /**
     * v1.42: 업스트림 DNS-over-TCP 서버 순서. 최근에 앞 서버(1.1.1.1:53)가 실패했으면
     * [preferBackup]=true 로 뒤 서버(8.8.8.8:53)를 먼저 시도해 매 질의마다 5초씩 기다리지 않게 한다.
     */
    fun orderedUpstreamServers(preferBackup: Boolean): List<Pair<String, Int>> =
        if (preferBackup && UPSTREAM_DNS_SERVERS.size > 1) UPSTREAM_DNS_SERVERS.reversed()
        else UPSTREAM_DNS_SERVERS
}

/**
 * v1.42: 원격 클라이언트 로컬 릴레이의 DNS-over-TCP 응답 캐시.
 *
 *  같은 질문(qname·qtype·qclass·EDNS)을 TTL 안에 다시 물으면 업스트림으로 TCP CONNECT(릴레이→서버→1.1.1.1:53)를
 *  다시 열지 않고, 캐시된 응답의 ID 만 새 질의 ID 로 바꿔 돌려준다.
 *  TTL 은 응답의 answer TTL 중 가장 짧은 값으로, 5초~60초로 제한한다.
 */
class DnsResponseCache(
    private val maxEntries: Int = 256,
    private val maxTtlSeconds: Int = DnsTcpFraming.DNS_CACHE_MAX_TTL_SECONDS,
    private val minTtlSeconds: Int = DnsTcpFraming.DNS_CACHE_MIN_TTL_SECONDS
) {
    private data class Entry(val response: ByteArray, val expiresAtMs: Long)

    private val map = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    /** 유효한 캐시 응답(원래 ID 그대로). 없으면 null. */
    @Synchronized
    fun get(key: String, nowMs: Long): ByteArray? {
        val e = map[key] ?: return null
        if (e.expiresAtMs <= nowMs) {
            map.remove(key)
            return null
        }
        return e.response
    }

    /**
     * 응답을 캐시에 저장하고 실제로 쓴 TTL(초)을 돌려준다.
     * [ttlSeconds] 가 0 이하이거나 응답이 비었으면 저장하지 않고 0 을 돌려준다.
     */
    @Synchronized
    fun put(key: String, response: ByteArray, ttlSeconds: Int, nowMs: Long): Int {
        if (ttlSeconds <= 0 || response.size < DnsTcpFraming.DNS_HEADER_SIZE) return 0
        val ttl = ttlSeconds.coerceIn(minTtlSeconds, maxTtlSeconds)
        map[key] = Entry(response.copyOf(), nowMs + ttl * 1000L)
        return ttl
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size
}
