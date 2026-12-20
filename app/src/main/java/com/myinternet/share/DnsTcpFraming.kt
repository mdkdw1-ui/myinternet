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
}
