package com.myinternet.share

/**
 * SOCKS5 요청/응답 바이트 조립·해석. (v1.23)
 *
 * 지연시간 측정(LatencyProbe)과 자가 진단이 같은 규칙을 쓰도록 한 곳에 모았고,
 * 소켓 없이 바이트만 다루는 부분은 JVM 단위 테스트로 검증한다.
 *
 * 참고: RFC 1928 (SOCKS Protocol Version 5)
 */
object Socks5Protocol {
    const val VERSION: Int = 0x05
    const val CMD_CONNECT: Int = 0x01
    const val CMD_UDP_ASSOCIATE: Int = 0x03
    const val ATYP_IPV4: Int = 0x01
    const val ATYP_DOMAIN: Int = 0x03
    const val ATYP_IPV6: Int = 0x04

    /** 인증 없음(0x00) 하나만 제안하는 인사말. */
    fun greeting(): ByteArray = byteArrayOf(VERSION.toByte(), 0x01, 0x00)

    /**
     * CONNECT/UDP ASSOCIATE 요청.
     * IPv4 리터럴이면 ATYP=1, IPv6 면 ATYP=4, 그 밖에는 도메인(ATYP=3)으로 보낸다.
     */
    fun request(cmd: Int, host: String, port: Int): ByteArray {
        val normalized = host.trim().removePrefix("[").removeSuffix("]")
        val addr: ByteArray
        val atyp: Int
        val ipv4 = parseIpv4(normalized)
        val ipv6 = if (ipv4 == null) parseIpv6(normalized) else null
        when {
            ipv4 != null -> {
                atyp = ATYP_IPV4
                addr = ipv4
            }
            ipv6 != null -> {
                atyp = ATYP_IPV6
                addr = ipv6
            }
            else -> {
                atyp = ATYP_DOMAIN
                val bytes = normalized.toByteArray(Charsets.UTF_8)
                require(bytes.size in 1..255) { "도메인 길이 오류: ${bytes.size}" }
                addr = byteArrayOf(bytes.size.toByte()) + bytes
            }
        }
        return byteArrayOf(
            VERSION.toByte(),
            cmd.toByte(),
            0x00,
            atyp.toByte()
        ) + addr + byteArrayOf(((port shr 8) and 0xFF).toByte(), (port and 0xFF).toByte())
    }

    fun connectRequest(host: String, port: Int): ByteArray = request(CMD_CONNECT, host, port)

    fun udpAssociateRequest(host: String = "0.0.0.0", port: Int = 0): ByteArray =
        request(CMD_UDP_ASSOCIATE, host, port)

    /**
     * CONNECT 응답 헤더 크기(4 + 주소 + 2). 헤더만 보고 계산한다.
     *  - ATYP=1 → 10바이트
     *  - ATYP=4 → 22바이트
     *  - ATYP=3 → 7 + 도메인 길이
     */
    fun replySize(header: ByteArray, length: Int): Int {
        if (length < 4) return -1
        if (header[0].toInt() and 0xFF != VERSION) return -1
        return when (header[3].toInt() and 0xFF) {
            ATYP_IPV4 -> 10
            ATYP_IPV6 -> 22
            ATYP_DOMAIN -> if (length < 5) -1 else 7 + (header[4].toInt() and 0xFF)
            else -> -1
        }
    }

    /** 응답 코드(REP) 설명. 사용자 화면·로그에 그대로 쓴다. */
    fun describeReply(rep: Int): String = when (rep) {
        0x00 -> "성공"
        0x01 -> "일반 서버 오류"
        0x02 -> "규칙상 연결 거부"
        0x03 -> "네트워크 도달 불가"
        0x04 -> "호스트 도달 불가"
        0x05 -> "연결 거부됨"
        0x06 -> "TTL 만료"
        0x07 -> "명령 미지원"
        0x08 -> "주소 형식 미지원"
        else -> "알 수 없는 오류(코드 $rep)"
    }

    /** 목적지 주소(ATYP/주소/포트)를 사람이 읽는 문자열로. atypIndex 는 ATYP 바이트 위치(기본 3). */
    fun parseBoundAddress(reply: ByteArray, atypIndex: Int = 3): String {
        if (reply.size < atypIndex + 1) return ""
        val atyp = reply[atypIndex].toInt() and 0xFF
        val offset = atypIndex
        return try {
            when (atyp) {
                ATYP_IPV4 -> {
                    if (reply.size < offset + 6) return ""
                    "${reply[offset + 1].toInt() and 0xFF}.${reply[offset + 2].toInt() and 0xFF}." +
                        "${reply[offset + 3].toInt() and 0xFF}.${reply[offset + 4].toInt() and 0xFF}:" +
                        portAt(reply, offset + 5)
                }
                ATYP_DOMAIN -> {
                    if (reply.size < offset + 2) return ""
                    val len = reply[offset + 1].toInt() and 0xFF
                    if (reply.size < offset + 2 + len + 2) return ""
                    String(reply, offset + 2, len, Charsets.UTF_8) + ":" + portAt(reply, offset + 2 + len)
                }
                ATYP_IPV6 -> {
                    if (reply.size < offset + 18) return ""
                    val sb = StringBuilder()
                    for (i in 0 until 8) {
                        if (i > 0) sb.append(':')
                        val hi = reply[offset + 1 + i * 2].toInt() and 0xFF
                        val lo = reply[offset + 2 + i * 2].toInt() and 0xFF
                        sb.append(Integer.toHexString((hi shl 8) or lo))
                    }
                    "[$sb]:" + portAt(reply, offset + 17)
                }
                else -> ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun portAt(b: ByteArray, idx: Int): Int {
        if (b.size < idx + 2) return 0
        return ((b[idx].toInt() and 0xFF) shl 8) or (b[idx + 1].toInt() and 0xFF)
    }

    /** "192.168.0.1" -> 바이트. 형식이 아니면 null. */
    fun parseIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    /** "2001:db8::1" 같은 축약 표기도 8그룹 16바이트로. 형식이 아니면 null. */
    fun parseIpv6(host: String): ByteArray? {
        if (!host.contains(':')) return null
        val halves = host.split("::")
        if (halves.size > 2) return null
        fun groups(text: String): List<String> =
            if (text.isEmpty()) emptyList() else text.split(':')

        val head = groups(halves[0])
        val tail = if (halves.size == 2) groups(halves[1]) else emptyList()
        if (halves.size == 1 && head.size != 8) return null

        val missing = 8 - head.size - tail.size
        if (halves.size == 2 && missing < 1) return null
        if (halves.size == 1 && missing != 0) return null

        val all = ArrayList<String>(8)
        all.addAll(head)
        repeat(if (halves.size == 2) missing else 0) { all.add("0") }
        all.addAll(tail)

        val out = ByteArray(16)
        if (all.size != 8) return null
        for (i in 0 until 8) {
            val g = all[i]
            if (g.isEmpty() || g.length > 4) return null
            val v = g.toIntOrNull(16) ?: return null
            if (v !in 0..0xFFFF) return null
            out[i * 2] = ((v shr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (v and 0xFF).toByte()
        }
        return out
    }
}
