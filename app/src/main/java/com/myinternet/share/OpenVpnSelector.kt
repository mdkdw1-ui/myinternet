package com.myinternet.share

import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ln
import kotlin.math.min

data class ServerProbe(
    val server: VpnGateServer,
    val reachable: Boolean,
    val handshakeOk: Boolean,
    val latencyMs: Int,
    val proto: String,
    val error: String = ""
)

/**
 * 추출한 OpenVPN 서버의 실제 연결 가능성·속도를 확인하는 프로브 (v1.24).
 *
 * - TCP: 소켓 연결 성공 + OpenVPN P_CONTROL_HARD_RESET_CLIENT_V2 패킷 전송 후
 *        P_CONTROL_HARD_RESET_SERVER_V2 응답(opcode 8) 수신 확인.
 * - UDP: 같은 하드리셋 패킷을 보내 서버 응답(opcode 8)을 기다린다(응답 없으면 미사용).
 * 50개를 병렬(기본 12개)로 테스트하고, 핸드셰이크가 확인된 서버만 빠른 순으로 남긴다.
 */
object OpenVpnProbe {
    const val OPCODE_HARD_RESET_CLIENT_V2 = 7
    const val OPCODE_HARD_RESET_SERVER_V2 = 8
    const val HARD_RESET_CLIENT_V2_BYTE = 0x38 // 7 << 3
    const val DEFAULT_TIMEOUT_MS = 2200
    const val DEFAULT_PARALLELISM = 12

    private val random = SecureRandom()

    /** 14바이트 P_CONTROL_HARD_RESET_CLIENT_V2: 0x38 + 세션ID(8) + ack길이0(1) + 패킷ID0(4). */
    fun buildHardResetPacket(sessionId: ByteArray): ByteArray {
        require(sessionId.size == 8) { "sessionId must be 8 bytes" }
        val p = ByteArray(14)
        p[0] = HARD_RESET_CLIENT_V2_BYTE.toByte()
        System.arraycopy(sessionId, 0, p, 1, 8)
        return p
    }

    fun opcodeOf(packet: ByteArray): Int =
        if (packet.isEmpty()) -1 else (packet[0].toInt() ushr 3) and 0x1f

    fun isHardResetServerReply(packet: ByteArray): Boolean =
        packet.size >= 14 && opcodeOf(packet) == OPCODE_HARD_RESET_SERVER_V2

    /** TCP OpenVPN 프레이밍: 2바이트 빅엔디언 길이 + 패킷. */
    fun frameTcp(packet: ByteArray): ByteArray {
        val n = packet.size
        val out = ByteArray(n + 2)
        out[0] = ((n ushr 8) and 0xff).toByte()
        out[1] = (n and 0xff).toByte()
        System.arraycopy(packet, 0, out, 2, n)
        return out
    }

    private fun readFully(input: InputStream, size: Int): ByteArray? {
        val buf = ByteArray(size)
        var off = 0
        while (off < size) {
            val r = input.read(buf, off, size - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    fun readTcpPacket(input: InputStream): ByteArray? {
        val hdr = readFully(input, 2) ?: return null
        val len = ((hdr[0].toInt() and 0xff) shl 8) or (hdr[1].toInt() and 0xff)
        if (len <= 0 || len > 8192) return null
        return readFully(input, len)
    }

    /**
     * 프로브가 실제로 연결할 유효 주소 목록 (v1.25).
     * `server.ip`(CSV 의 IPv4)를 최우선으로 하고, `remote.host` 의 해석 결과를 뒤에 붙인다.
     * `::`(IPv6 미지정)·`0.0.0.0`·루프백·멀티캐스트·링크로컬은 [VpnGateClient.filterValidAddresses] 로 걸러낸다.
     */
    internal fun candidateAddresses(server: VpnGateServer, remoteHost: String): List<InetAddress> {
        val collected = ArrayList<InetAddress>()
        val preferred = server.ip.trim()
        if (preferred.isNotEmpty()) {
            try {
                collected += InetAddress.getByName(preferred)
            } catch (_: Throwable) {
            }
        }
        val hostClean = remoteHost.trim().removePrefix("[").removeSuffix("]")
        if (hostClean.isNotEmpty() && hostClean != preferred) {
            try {
                collected += InetAddress.getAllByName(hostClean).toList()
            } catch (_: Throwable) {
            }
        }
        return VpnGateClient.filterValidAddresses(collected)
    }

    fun probe(server: VpnGateServer, timeoutMs: Int = DEFAULT_TIMEOUT_MS): ServerProbe {
        val remote = server.ovpn.primaryRemote
            ?: return ServerProbe(server, false, false, 0, server.ovpn.proto, "remote 없음")
        return if (remote.proto == "tcp") probeTcp(server, remote, timeoutMs)
        else probeUdp(server, remote, timeoutMs)
    }

    private fun probeTcp(server: VpnGateServer, remote: OvpnRemote, timeoutMs: Int): ServerProbe {
        val targets = candidateAddresses(server, remote.host)
        if (targets.isEmpty()) {
            return ServerProbe(server, false, false, 0, "tcp", "유효한 서버 주소 없음 (${server.ip}/${remote.host})")
        }
        var lastError = "연결 실패"
        for (target in targets) {
            val sock = Socket()
            try {
                sock.tcpNoDelay = true
                val t0 = System.nanoTime()
                sock.connect(InetSocketAddress(target, remote.port), timeoutMs)
                val connectMs = (((System.nanoTime() - t0) / 1_000_000L).toInt()).coerceAtLeast(1)
                sock.soTimeout = timeoutMs
                val session = ByteArray(8).also { random.nextBytes(it) }
                sock.getOutputStream().apply {
                    write(frameTcp(buildHardResetPacket(session)))
                    flush()
                }
                val reply = try {
                    readTcpPacket(sock.getInputStream())
                } catch (_: SocketTimeoutException) {
                    null
                }
                val hs = reply != null && isHardResetServerReply(reply)
                return ServerProbe(
                    server = server,
                    reachable = true,
                    handshakeOk = hs,
                    latencyMs = connectMs,
                    proto = "tcp",
                    error = if (hs) "" else "OpenVPN 핸드셰이크 응답 없음"
                )
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            } finally {
                try { sock.close() } catch (_: Throwable) {}
            }
        }
        return ServerProbe(server, false, false, 0, "tcp", lastError)
    }

    private fun probeUdp(server: VpnGateServer, remote: OvpnRemote, timeoutMs: Int): ServerProbe {
        val targets = candidateAddresses(server, remote.host)
        if (targets.isEmpty()) {
            return ServerProbe(server, false, false, 0, "udp", "유효한 서버 주소 없음 (${server.ip}/${remote.host})")
        }
        // v1.30: TCP 처럼 UDP 도 유효 주소를 차례로 시도한다.
        // 예전에는 첫 주소에서 응답이 없으면 남은 주소(예: 호스트명의 다른 A 레코드)를 보지 않았다.
        var lastError = "응답 없음"
        for ((idx, target) in targets.withIndex()) {
            val sock = try { DatagramSocket() } catch (t: Throwable) {
                lastError = t.message ?: "socket 오류"
                continue
            }
            try {
                sock.connect(target, remote.port)
                sock.soTimeout = timeoutMs
                val session = ByteArray(8).also { random.nextBytes(it) }
                val packet = buildHardResetPacket(session)
                // 첫 주소는 두 번, 다음 주소들은 지연을 줄이기 위해 한 번만 보낸다.
                val attempts = if (idx == 0) 2 else 1
                for (attempt in 0 until attempts) {
                    val t0 = System.nanoTime()
                    sock.send(DatagramPacket(packet, packet.size))
                    val buf = ByteArray(2048)
                    val rx = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(rx)
                        val ms = (((System.nanoTime() - t0) / 1_000_000L).toInt()).coerceAtLeast(1)
                        val data = buf.copyOf(rx.length)
                        val hs = isHardResetServerReply(data)
                        return ServerProbe(
                            server = server,
                            reachable = true,
                            handshakeOk = hs,
                            latencyMs = ms,
                            proto = "udp",
                            error = if (hs) "" else "예상과 다른 응답"
                        )
                    } catch (_: SocketTimeoutException) {
                        // 다음 시도 / 다음 주소
                    }
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            } finally {
                try { sock.close() } catch (_: Throwable) {}
            }
        }
        return ServerProbe(server, false, false, 0, "udp", lastError)
    }

    fun probeAll(
        servers: List<VpnGateServer>,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        parallelism: Int = DEFAULT_PARALLELISM,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): List<ServerProbe> {
        if (servers.isEmpty()) return emptyList()
        val threads = parallelism.coerceIn(1, servers.size)
        val pool = Executors.newFixedThreadPool(threads) { r ->
            Thread(r, "openvpn-probe").apply { isDaemon = true }
        }
        val ecs = ExecutorCompletionService<ServerProbe>(pool)
        try {
            for (s in servers) {
                ecs.submit {
                    try {
                        probe(s, timeoutMs)
                    } catch (t: Throwable) {
                        ServerProbe(s, false, false, 0, s.ovpn.proto, t.message ?: t.javaClass.simpleName)
                    }
                }
            }
            val results = ArrayList<ServerProbe>(servers.size)
            for (done in 1..servers.size) {
                val f = ecs.take()
                try {
                    results += f.get()
                } catch (_: Throwable) {
                }
                onProgress?.invoke(done, servers.size)
            }
            return results
        } finally {
            pool.shutdownNow()
            try { pool.awaitTermination(200, TimeUnit.MILLISECONDS) } catch (_: Throwable) {}
        }
    }

    /**
     * 연결 가능한 서버만 남기고 **속도 빠른 순**으로 정렬한다 (v1.29).
     *
     * 1) 핸드셰이크 확인(handshakeOk) 서버가 하나라도 있으면 그들만, 없으면 TCP 연결 성공(reachable)만 쓴다.
     * 2) 속도 등급(빠름 → 보통 → 느림, [SpeedFormat.vpnSpeedGrade]) 순으로 묶는다.
     *    예전처럼 scoreOf(점수·업타임·VPNGate Score)로 줄 세우면 400ms 느린 서버가 40ms 빠른 서버보다
     *    앞에 오곤 했다. 이제 속도/지연시간이 최우선 기준이다.
     * 3) 같은 등급 안에서는 [speedScoreOf] 내림차순 → 지연시간 오름차순 → IP 순.
     * 4) 같은 등급 안에서만 [VpnGateSelector.diversifyByPrefix16] 로 서로 다른 /16 대역을 골고루
     *    배치한다(느림 등급 서버가 대역 다양성 때문에 빠름 등급 앞으로 올라오지 않는다).
     */
    fun rankUsable(probes: List<ServerProbe>): List<ServerProbe> {
        val handshaked = probes.filter { it.handshakeOk }
        val pool = if (handshaked.isNotEmpty()) handshaked else probes.filter { it.reachable }
        if (pool.isEmpty()) return emptyList()
        val sorted = pool.sortedWith(
            compareBy<ServerProbe> { speedGradeOf(it).ordinal }
                .thenByDescending { it.handshakeOk }
                .thenByDescending { speedScoreOf(it) }
                .thenBy { it.latencyMs }
                .thenBy { it.server.ip }
        )
        val out = ArrayList<ServerProbe>(sorted.size)
        for (grade in VpnSpeedGrade.values()) {
            val tier = sorted.filter { speedGradeOf(it) == grade }
            if (tier.isNotEmpty()) {
                out += VpnGateSelector.diversifyByPrefix16(tier) { VpnGateSelector.prefix16(it.server.ip) }
            }
        }
        return out
    }

    /** v1.29: 프로브 결과의 속도 등급 (빠름 / 보통 / 느림). */
    fun speedGradeOf(p: ServerProbe): VpnSpeedGrade =
        SpeedFormat.vpnSpeedGrade(p.latencyMs, p.server.speedMbps)

    /**
     * v1.29: 같은 등급 안에서 체감 속도를 견주는 종합 점수.
     * 지연 응답 가점(100000 / ms) + VPNGate 회선 속도 가점(Mbps × 10).
     * 예: 40ms → 2500, 120ms → 833, 200ms → 500 / 100Mbps → 1000, 20Mbps → 200.
     * 등급(빠름/보통/느림)이 1차 기준이므로 이 점수로 다른 등급을 넘지 못한다.
     */
    fun speedScoreOf(p: ServerProbe): Double {
        if (!p.reachable && !p.handshakeOk) return 0.0
        val latency = p.latencyMs.coerceAtLeast(1).toDouble()
        val speed = p.server.speedMbps.coerceAtLeast(0.0)
        return 100_000.0 / latency + speed * 10.0
    }

    /**
     * 종합 점수: 핸드셰이크 확인(필수 우대) + 지연시간(낮을수록) + VPNGate 속도 + 업타임 + VPNGate Score.
     * 같은 품질이면 지연시간이 낮고 속도·업타임이 좋은 서버가 위로 온다.
     */
    fun scoreOf(p: ServerProbe): Double {
        if (!p.reachable && !p.handshakeOk) return 0.0
        val latency = p.latencyMs.coerceAtLeast(1).toDouble()
        val latencyScore = 1000.0 / (1.0 + latency / 40.0)       // 40ms → 500, 200ms → 166
        val speedScore = min(400.0, ln(1.0 + p.server.speedMbps.coerceAtLeast(0.0)) * 80.0)
        val uptimeScore = min(150.0, p.server.uptimeSec.coerceAtLeast(0L) / 3600.0 * 0.5)
        val gateScore = min(150.0, p.server.score.coerceAtLeast(0L) / 20_000.0)
        val handshakeBonus = if (p.handshakeOk) 10_000.0 else 0.0
        return handshakeBonus + latencyScore + speedScore + uptimeScore + gateScore
    }
}
