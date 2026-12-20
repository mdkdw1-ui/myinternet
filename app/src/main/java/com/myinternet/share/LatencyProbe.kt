package com.myinternet.share

import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * 실시간 지연시간 측정. (v1.23)
 *
 * 무엇을 재는가: 지금 앱이 실제로 쓰는 경로(내장 코어 SOCKS5 또는 핫스팟 서버 SOCKS5)에
 * TCP 로 붙어 CONNECT 를 던지고, 그 응답이 돌아오는 시간을 잰다. 이 값에는
 * 폰→서버 회선 + 서버→목적지 연결 시간이 함께 들어가서, 화면에 보이는 "체감 지연"과
 * 가장 가깝다. (단순 로컬 SOCKS 포트 접속 시간은 늘 1ms 라 의미가 없다.)
 *
 * 측정은 메인 스레드에서 하지 않는다. 결과는 [LatencyMonitor.last] 에 남겨
 * 화면과 알림이 함께 읽는다.
 */
object LatencyProbe {
    /** 지연 측정에 쓰는 목적지. DNS·TLS 가 필요 없는 평문 HTTP(80) 로 왕복만 확인한다. */
    const val DEFAULT_TARGET_HOST = "www.gstatic.com"
    const val DEFAULT_TARGET_PORT = 80

    data class Sample(
        val ms: Int,
        val detail: String,
        val target: String,
        val atMillis: Long
    ) {
        val ok: Boolean get() = ms > 0
    }

    /**
     * SOCKS5 프록시를 거쳐 목적지까지의 지연(ms).
     * 실패하면 ms = -1 과 이유를 돌려준다(화면은 "—" 로 표시).
     *
     * v1.32: [socketFactory] — 원격 핫스팟 클라이언트에서는 서버와 같은 Wi-Fi 로 묶인
     *   Network.socketFactory 를 넘겨, 셀룰러 기본 망으로 접속해 프록시 접속 거부/시간 초과가
     *   나지 않게 한다. null 이면 기존처럼 기본 소켓을 쓴다.
     */
    fun viaSocks(
        proxyHost: String,
        proxyPort: Int,
        targetHost: String = DEFAULT_TARGET_HOST,
        targetPort: Int = DEFAULT_TARGET_PORT,
        timeoutMs: Int = 4000,
        socketFactory: SocketFactory? = null
    ): Sample {
        val label = "$targetHost:$targetPort"
        var socket: Socket? = null
        return try {
            val sock: Socket = socketFactory?.createSocket() ?: Socket()
            socket = sock
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
            sock.soTimeout = timeoutMs

            val out = sock.getOutputStream()
            val input = DataInputStream(sock.getInputStream())

            out.write(Socks5Protocol.greeting())
            out.flush()
            val greeting = ByteArray(2)
            input.readFully(greeting)
            if ((greeting[0].toInt() and 0xFF) != Socks5Protocol.VERSION) {
                return Sample(-1, "SOCKS5 아님", label, System.currentTimeMillis())
            }
            if ((greeting[1].toInt() and 0xFF) != 0x00) {
                return Sample(-1, "프록시 인증 요구", label, System.currentTimeMillis())
            }

            val request = Socks5Protocol.connectRequest(targetHost, targetPort)
            val startedAt = System.nanoTime()
            out.write(request)
            out.flush()

            val head = ByteArray(4)
            input.readFully(head)
            val size = Socks5Protocol.replySize(head, 4)
            if (size < 0) {
                return Sample(-1, "응답 형식 오류", label, System.currentTimeMillis())
            }
            val rest = ByteArray(size - 4)
            input.readFully(rest)
            val elapsedMs = ((System.nanoTime() - startedAt) / 1_000_000L).toInt()
            val rep = head[1].toInt() and 0xFF
            if (rep != 0x00) {
                return Sample(
                    -1,
                    Socks5Protocol.describeReply(rep),
                    label,
                    System.currentTimeMillis()
                )
            }
            Sample(elapsedMs.coerceAtLeast(1), "SOCKS5 경유", label, System.currentTimeMillis())
        } catch (t: Throwable) {
            Sample(-1, failureText(t), label, System.currentTimeMillis())
        } finally {
            try { socket?.close() } catch (_: Throwable) {}
        }
    }

    /** 프록시를 거치지 않는 기준 지연(프록시가 죽었는지 회선이 죽었는지 구분할 때). */
    fun direct(
        targetHost: String = "1.1.1.1",
        targetPort: Int = 443,
        timeoutMs: Int = 3000
    ): Sample {
        var socket: Socket? = null
        return try {
            val sock = Socket()
            socket = sock
            val startedAt = System.nanoTime()
            sock.connect(InetSocketAddress(targetHost, targetPort), timeoutMs)
            val ms = ((System.nanoTime() - startedAt) / 1_000_000L).toInt()
            Sample(ms.coerceAtLeast(1), "직접 연결", "$targetHost:$targetPort", System.currentTimeMillis())
        } catch (t: Throwable) {
            Sample(-1, failureText(t), "$targetHost:$targetPort", System.currentTimeMillis())
        } finally {
            try { socket?.close() } catch (_: Throwable) {}
        }
    }

    /** UDP ASSOCIATE 가 되는지(내장 코어가 UDP 릴레이를 받는지) — 자가 진단용. */
    fun udpAssociate(proxyHost: String, proxyPort: Int, timeoutMs: Int = 3000): Boolean {
        var socket: Socket? = null
        return try {
            val sock = Socket()
            socket = sock
            sock.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
            sock.soTimeout = timeoutMs
            val out = sock.getOutputStream()
            val input = DataInputStream(sock.getInputStream())
            out.write(Socks5Protocol.greeting())
            out.flush()
            val greeting = ByteArray(2)
            input.readFully(greeting)
            if ((greeting[1].toInt() and 0xFF) != 0x00) return false
            out.write(Socks5Protocol.udpAssociateRequest())
            out.flush()
            val head = ByteArray(4)
            input.readFully(head)
            (head[1].toInt() and 0xFF) == 0x00
        } catch (_: Throwable) {
            false
        } finally {
            try { socket?.close() } catch (_: Throwable) {}
        }
    }

    private fun failureText(t: Throwable): String = when (t) {
        is java.net.SocketTimeoutException -> "응답 없음(시간 초과)"
        is java.net.ConnectException -> "프록시 접속 거부"
        is java.net.UnknownHostException -> "이름 해석 실패"
        else -> t.javaClass.simpleName + (t.message?.let { " $it" } ?: "")
    }
}

/**
 * 마지막 지연 측정값 보관소. 화면(MainActivity)과 알림(BraveVPNService)이 함께 읽는다.
 */
object LatencyMonitor {
    @Volatile
    var last: LatencyProbe.Sample = LatencyProbe.Sample(-1, "", "", 0L)
        private set

    /** 화면 요약: "87ms · 좋음" */
    fun summary(): String {
        val s = last
        if (s.ms <= 0) return "—"
        return "${SpeedFormat.latency(s.ms)} · ${SpeedFormat.qualityOf(s.ms).label}"
    }

    fun report(sample: LatencyProbe.Sample) {
        last = sample
    }

    fun reset() {
        last = LatencyProbe.Sample(-1, "", "", 0L)
    }

    /** 지연 측정을 다시 할 때가 됐는가(마지막 측정이 staleAfterMs 보다 오래됐거나 실패했을 때). */
    fun shouldProbe(nowMillis: Long, staleAfterMs: Long): Boolean {
        val s = last
        if (s.ms <= 0) return true
        return nowMillis - s.atMillis >= staleAfterMs
    }
}
