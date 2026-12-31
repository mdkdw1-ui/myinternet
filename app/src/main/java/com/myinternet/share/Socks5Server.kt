package com.myinternet.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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

class Socks5Server(
    private val port: Int,
    private val bindHost: String? = null,
    // v1.36: 원격 클라이언트 로컬 릴레이 모드. hev 네이티브 소켓은
    // bindProcessToNetwork(Wi-Fi) 로 묶이지 않아 핫스팟 서버(10.x)에 닿지 못할 수 있으므로,
    // hev 는 127.0.0.1 의 이 릴레이에 붙고, 릴레이의 Java 소켓만 Wi-Fi 망에 묶어 서버로 나간다.
    private val relayUpstreamHost: String? = null,
    private val relayUpstreamPort: Int = 0,
    private val relayNetwork: Network? = null
) {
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
    /** v1.35: UDP 전송 실패·TCP 성공 진단 로그를 15초에 한 번만 남기는 스로틀. */
    private val udpErrThrottle = DiagLogThrottle()
    private val tcpOkThrottle = DiagLogThrottle()
    /** v1.38: UDP 53 → TCP DNS-over-SOCKS5 포워딩 성공/실패 진단 스로틀. */
    private val dnsTcpOkThrottle = DiagLogThrottle()
    private val dnsTcpFailThrottle = DiagLogThrottle()
    /** v1.42: AAAA 빈 응답 · 큰 응답 TC 변환 진단 스로틀. */
    private val dnsAaaaThrottle = DiagLogThrottle()
    private val dnsTcpTruncThrottle = DiagLogThrottle()
    /** v1.42: 원격 클라이언트 DNS-over-TCP 응답 캐시(같은 질문은 TCP CONNECT 를 다시 열지 않는다). */
    private val dnsResponseCache = DnsResponseCache()
    /** v1.42: 1.1.1.1:53 실패가 이어지면 이 시각까지는 8.8.8.8:53 을 먼저 시도한다. */
    @Volatile private var dnsTcpPreferBackupUntil = 0L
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

    @Volatile private var outboundCache: Pair<Long, Network?>? = null

    /**
     * v1.36: 서버 직접 포워딩용 인터넷 망. 핫스팟 AP 인터페이스나 인터넷 없는 Wi-Fi 로
     * 나가지 않도록 검증된 셀룰러를 우선하고, 없으면 검증된 Wi-Fi, 그다음 인터넷 capability 망.
     * 릴레이 모드에서는 업스트림이 Wi-Fi 쪽이라 이 망을 쓰지 않는다.
     */
    private fun outboundNetwork(): Network? {
        if (relayUpstreamHost != null) return null
        val now = System.currentTimeMillis()
        outboundCache?.let { if (now - it.first < 5000) return it.second }
        var best: Network? = null
        var bestScore = -1
        try {
            val cm = App.instance.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                var score = 0
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 4
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) score += 2
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) score += 1
                if (score > bestScore) { bestScore = score; best = n }
            }
        } catch (_: Throwable) {}
        outboundCache = now to best
        return best
    }

    private fun newOutboundSocket(): Socket =
        try { outboundNetwork()?.socketFactory?.createSocket() ?: Socket() } catch (_: Throwable) { Socket() }

    /** 업스트림 엔드포인트: 릴레이 모드면 핫스팟 서버, 아니면 내장 코어가 살아 있을 때만. */
    private fun upstreamEndpoint(): Pair<String, Int>? {
        if (!relayUpstreamHost.isNullOrBlank() && relayUpstreamPort in 1..65535) {
            return relayUpstreamHost to relayUpstreamPort
        }
        return try {
            if (UpstreamProxyManager.isActive(App.instance)) {
                UpstreamProxyManager.getHost(App.instance) to UpstreamProxyManager.getPort(App.instance)
            } else null
        } catch (_: Throwable) { null }
    }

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
        val dohLabel = try { DohSettings.shortLabel(App.instance) } catch (_: Throwable) { "Cloudflare" }
        return "healthy=${isHealthy()} port=$boundPort active=${activeConnections.get()}(tcp=${activeTcp.get()},udp=${activeUdp.get()}) doh=$dohLabel dohFail=$dohFailCount dohCooldownMs=$rem"
    }

    fun clearDnsCache() {
        synchronized(dnsCache) {
            dnsCache.clear()
        }
        negDnsCache.clear()
        errLogThrottle.clear()
        udpErrThrottle.clear()
        tcpOkThrottle.clear()
        dnsTcpOkThrottle.clear()
        dnsTcpFailThrottle.clear()
        dnsAaaaThrottle.clear()
        dnsTcpTruncThrottle.clear()
        dnsResponseCache.clear()
        dnsTcpPreferBackupUntil = 0L
        dohFailCount = 0
        dohCooldownUntil = 0L
    }

    /**
     * v1.35: UDP send 실패를 15초 간격으로 AppLog.e("srv", ...) 와 최근 이벤트에 남긴다.
     *  기존에는 `catch (_: Exception) { continue }` 로 완전히 묵혀 서버 로그만으로는
     *  UDP 릴레이 장애(ENETUNREACH·라우팅 없음 등)를 파악할 수 없었다.
     */
    private fun logUdpSendFailure(kind: String, target: String, e: Exception) {
        val key = "$kind:$target:${e.javaClass.simpleName}"
        if (!udpErrThrottle.shouldLog(key)) return
        val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        val msg = "UDP 전송 실패($kind) $target $detail"
        recordEvent(msg)
        AppLog.e("srv", msg)
    }

    private companion object {
        /**
         * v1.32: hev-socks5-tunnel 의 misc.read-write-timeout(300초)보다 아주 살짝 길게 둔다.
         * 90초/30초처럼 짧으면 유휴 뒤 다음 패킷·요청이 서버 쪽에서 먼저 끊겨 '끊김'처럼 보인다.
         */
        const val TCP_IDLE_TIMEOUT_MS = 310_000
        const val UDP_IDLE_TIMEOUT_MS = 330_000L
        /** v1.38: DNS-over-TCP 업스트림 질의 응답 대기 시간(ms). */
        const val DNS_TCP_TIMEOUT_MS = 8_000
        /** v1.42: 뒤 DNS 서버로 성공했을 때 그 순서를 유지하는 시간(ms). */
        const val DNS_TCP_BACKUP_PREFER_MS = 60_000L
    }

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        // v1.32: 핫스팟 클라이언트(다른 폰의 Wi-Fi)에서도 붙을 수 있도록 IPv4 전체 대역(0.0.0.0)에 연다.
        val addr = if (bindHost.isNullOrBlank()) InetSocketAddress("0.0.0.0", port) else InetSocketAddress(bindHost, port)
        ss.bind(addr)
        server = ss
        boundPort = ss.localPort
        running = true
        AppLog.i("srv", "SOCKS5 서버 시작 ${bindHost ?: "0.0.0.0"}:$boundPort")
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
                    // 서버 소켓이 일시적으로 망가지며 오류가 연속으로 날 때 CPU 가 100% 로 도는 것을 막는다.
                    try { Thread.sleep(50) } catch (_: InterruptedException) { break }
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
            val urlText = try {
                DohSettings.queryUrl(host, App.instance)
            } catch (_: Throwable) {
                DohPresets.queryUrl(DohPresets.DEFAULT_ID, null, host)
            }
            val url = URL(urlText)
            val c = ((outboundNetwork()?.openConnection(url) ?: url.openConnection()) as HttpsURLConnection).apply {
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
            val out = ArrayList<InetAddress>()
            for (ip in DohResponseParser.parseIpv4(body)) {
                try {
                    out.add(InetAddress.getByName(ip))
                } catch (_: Exception) {}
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
                    (outboundNetwork()?.getAllByName(host)?.toList()
                        ?: InetAddress.getAllByName(host).toList())
                        .sortedBy { if (it is Inet4Address) 0 else 1 }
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
        val s = try {
            relayNetwork?.socketFactory?.createSocket() ?: Socket()
        } catch (_: Throwable) { Socket() }
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(upHost, upPort), 8000)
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
            s.soTimeout = TCP_IDLE_TIMEOUT_MS
            return s
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }

    /**
     * v1.38: UDP로 들어온 DNS 질의를 이미 검증된 업스트림 SOCKS5 CONNECT 경로
     * (`connectViaUpstream(upHost, upPort, "1.1.1.1", 53)` → 실패 시 `"8.8.8.8", 53`)로
     * RFC 1035 DNS-over-TCP(2바이트 길이 + 질의)로 전달하고 응답 본문을 돌려준다.
     * @return (DNS 응답 본문, 사용한 서버 문자열)
     */
    private fun dnsQueryViaTcp(upHost: String, upPort: Int, query: ByteArray): Pair<ByteArray, String> {
        var lastErr: Exception? = null
        // v1.43: 한 서버가 SERVFAIL/REFUSED 로 답했을 때, 다른 서버도 실패하면 그 응답이라도 돌려준다.
        var failoverResp: Pair<ByteArray, String>? = null
        val preferBackup = System.currentTimeMillis() < dnsTcpPreferBackupUntil
        val servers = DnsTcpFraming.orderedUpstreamServers(preferBackup)
        val primary = DnsTcpFraming.UPSTREAM_DNS_SERVERS.firstOrNull()
        for ((idx, serverPort) in servers.withIndex()) {
            val (server, port) = serverPort
            var s: Socket? = null
            try {
                val sock = connectViaUpstream(upHost, upPort, server, port)
                s = sock
                sock.soTimeout = DNS_TCP_TIMEOUT_MS
                val uo = sock.getOutputStream()
                val ui = DataInputStream(sock.getInputStream())
                DnsTcpFraming.writeFramed(uo, query)
                val resp = DnsTcpFraming.readFramed(ui)
                if (resp == null || resp.isEmpty()) throw Exception("빈 DNS 응답")
                // v1.43: 앞 서버가 SERVFAIL/REFUSED 면 다음 서버에 다시 물어본다(1.1.1.1 ↔ 8.8.8.8).
                val rcode = DnsTcpFraming.responseRcode(resp)
                if (DnsTcpFraming.shouldFailoverRcode(rcode) && idx < servers.size - 1) {
                    failoverResp = resp to "$server:$port"
                    lastErr = Exception("DNS $server:$port rcode=$rcode → 다음 서버")
                    continue
                }
                // v1.42: 1.1.1.1 이 실패해 8.8.8.8 로 성공했으면 60초 동안은 그 순서를 유지한다(질의마다 5초 대기 방지).
                dnsTcpPreferBackupUntil = if (primary != null && primary.first != server)
                    System.currentTimeMillis() + DNS_TCP_BACKUP_PREFER_MS else 0L
                return resp to "$server:$port"
            } catch (e: Exception) {
                lastErr = e
            } finally {
                try { s?.close() } catch (_: Exception) {}
            }
        }
        failoverResp?.let { return it }
        throw lastErr ?: Exception("DNS-over-TCP 서버 없음")
    }

    /**
     * v1.42: 원격 클라이언트 UDP DNS 질의 처리 — 캐시 확인 → (없으면) TCP DNS 질의 →
     * UDP 한도(MAX_UDP_RESPONSE_BYTES)를 넘는 응답은 TC(Truncated)로 바꾸고, 성공 응답은 TTL 동안 캐시한다.
     */
    private fun dnsLookupViaTcp(upHost: String, upPort: Int, query: ByteArray): Pair<ByteArray, String> {
        val key = DnsTcpFraming.queryCacheKey(query)
        val now = System.currentTimeMillis()
        if (key != null) {
            val cached = dnsResponseCache.get(key, now)
            if (cached != null) {
                return DnsTcpFraming.rewriteId(cached, query) to "cache"
            }
        }
        val (raw, via) = dnsQueryViaTcp(upHost, upPort, query)
        if (raw.size > DnsTcpFraming.MAX_UDP_RESPONSE_BYTES) {
            val tc = DnsTcpFraming.truncatedResponse(raw)
            if (tc != null) {
                if (dnsTcpTruncThrottle.shouldLog("dns-tcp-tc:$via")) {
                    val msg = "DNS 응답 ${raw.size}B > UDP 한도(${DnsTcpFraming.MAX_UDP_RESPONSE_BYTES}B) → TC 응답(TCP 재질의 유도) $via"
                    recordEvent(msg)
                    AppLog.i("srv", msg)
                }
                return tc to via
            }
        }
        if (key != null && DnsTcpFraming.responseRcode(raw) == 0) {
            val ttl = DnsTcpFraming.minTtlSeconds(raw)
            if (ttl != null) dnsResponseCache.put(key, raw, ttl, now)
        }
        return raw to via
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

        val upstream = upstreamEndpoint()
        val useUpstream = upstream != null

        var r: Socket? = null
        var err: Exception? = null
        var viaLabel = ""
        val startTime = System.currentTimeMillis()
        if (upstream != null) {
            val upHost = upstream.first
            val upPort = upstream.second
            viaLabel = "업스트림 $upHost:$upPort"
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
                    val s = newOutboundSocket()
                    try {
                        s.tcpNoDelay = true
                        s.keepAlive = true
                        s.connect(InetSocketAddress(a, dport), 4000)
                        s.soTimeout = TCP_IDLE_TIMEOUT_MS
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
            // v1.35: 같은 목적지 성공 진단은 15초에 한 번만 남긴다(정상 동작도 로그로 확인 가능하게).
            if (tcpOkThrottle.shouldLog("tcp-ok:$targetHost:$dport")) {
                val via = if (useUpstream) viaLabel else "직접 ${rs.inetAddress?.hostAddress}"
                AppLog.i("srv", "CONNECT 성공 $targetHost:$dport ($via, ${System.currentTimeMillis() - startTime}ms)")
            }
            c.soTimeout = TCP_IDLE_TIMEOUT_MS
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
        val upstream = upstreamEndpoint()
        if (upstream != null) {
            udpAssociateViaUpstream(c, i, o, upstream.first, upstream.second)
            return
        }
        // v1.36: 클라이언트 쪽 소켓과 인터넷 쪽 소켓을 분리한다.
        //  인터넷 쪽만 셀룰러(검증된 인터넷 망)에 묶어야 핫스팟 클라이언트 패킷 수신과
        //  인터넷 응답 수신이 서로 다른 인터페이스에서 모두 성립한다.
        val us = DatagramSocket(0)
        val netUs = DatagramSocket(0)
        try { outboundNetwork()?.bindSocket(netUs) } catch (_: Throwable) {}
        activeUdp.incrementAndGet()
        activeDatagrams.add(us)
        activeDatagrams.add(netUs)
        try { us.soTimeout = 15000 } catch (_: Exception) {}
        try { netUs.soTimeout = 15000 } catch (_: Exception) {}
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
        val clientPort = AtomicInteger(-1)
        val lastActive = AtomicLong(System.currentTimeMillis())
        recordEvent("UDP_ASSOCIATE 시작 ${clientAddr.hostAddress} → 릴레이 포트 ${us.localPort}")
        AppLog.i("srv", "UDP_ASSOCIATE 시작 client=${clientAddr.hostAddress} relay=${us.localPort}")

        // 클라이언트 -> 인터넷
        thread(isDaemon = true) {
            val buf = ByteArray(65535 + 260)
            val pkt = DatagramPacket(buf, buf.size)
            val sp = DatagramPacket(buf, 0)
            try {
                while (running && !us.isClosed && !netUs.isClosed) {
                    pkt.setData(buf, 0, buf.size)
                    try {
                        us.receive(pkt)
                        lastActive.set(System.currentTimeMillis())
                    } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastActive.get() > UDP_IDLE_TIMEOUT_MS) break
                        continue
                    }
                    val prevPort = clientPort.get()
                    if (!sameAddress(pkt.address, clientAddr) || (prevPort != -1 && pkt.port != prevPort)) continue
                    if (prevPort == -1) clientPort.set(pkt.port)
                    val len = pkt.length
                    if (len < 10 || buf[2].toInt() != 0) continue
                    var idx = 3
                    val at = buf[idx++].toInt() and 255
                    val dst: InetAddress = when (at) {
                        1 -> {
                            if (idx + 6 > len) continue
                            val a = buf.copyOfRange(idx, idx + 4)
                            idx += 4
                            if (isVirtualTunnelBytes(a)) {
                                val mapped = LocalDnsMap.resolveDomainBytes(a) ?: continue
                                try {
                                    if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED) &&
                                        AdBlockFilterManager.isBlocked(mapped)) continue
                                } catch (_: Throwable) {}
                                try { resolve(mapped).first() } catch (_: Exception) { continue }
                            } else InetAddress.getByAddress(a)
                        }
                        4 -> {
                            if (idx + 18 > len) continue
                            val a = buf.copyOfRange(idx, idx + 16)
                            idx += 16
                            InetAddress.getByAddress(a)
                        }
                        3 -> {
                            if (idx + 1 > len) continue
                            val l = buf[idx++].toInt() and 255
                            if (idx + l + 2 > len) continue
                            val h = String(buf, idx, l)
                            idx += l
                            try {
                                if (FeatureFlags.isEnabled(App.instance, FeatureFlags.ADBLOCK_ENABLED) &&
                                    AdBlockFilterManager.isBlocked(h)) continue
                            } catch (_: Throwable) {}
                            try { resolve(h).first() } catch (_: Exception) { continue }
                        }
                        else -> continue
                    }
                    if (idx + 2 > len) continue
                    val dp = ((buf[idx].toInt() and 255) shl 8) or (buf[idx + 1].toInt() and 255)
                    idx += 2
                    sp.setData(buf, idx, len - idx)
                    sp.address = dst
                    sp.port = dp
                    try { netUs.send(sp) } catch (e: Exception) {
                        logUdpSendFailure("목적지", "${dst.hostAddress}:$dp", e)
                        continue
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { us.close() } catch (_: Exception) {}
                try { netUs.close() } catch (_: Exception) {}
                try { c.close() } catch (_: Exception) {}
            }
        }

        // 인터넷 -> 클라이언트
        thread(isDaemon = true) {
            val hdr = 22
            val buf = ByteArray(65535 + hdr)
            val pkt = DatagramPacket(buf, hdr, buf.size - hdr)
            val sp = DatagramPacket(buf, 0)
            try {
                while (running && !us.isClosed && !netUs.isClosed) {
                    pkt.setData(buf, hdr, buf.size - hdr)
                    try {
                        netUs.receive(pkt)
                        lastActive.set(System.currentTimeMillis())
                    } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastActive.get() > UDP_IDLE_TIMEOUT_MS) break
                        continue
                    }
                    val cPort = clientPort.get()
                    if (cPort == -1) continue
                    val len = pkt.length
                    val a = pkt.address.address
                    val hl = 4 + a.size + 2
                    if (hl > hdr) continue
                    val st = hdr - hl
                    buf[st] = 0; buf[st + 1] = 0; buf[st + 2] = 0
                    buf[st + 3] = (if (a.size == 4) 1 else 4).toByte()
                    System.arraycopy(a, 0, buf, st + 4, a.size)
                    buf[st + 4 + a.size] = (pkt.port ushr 8).toByte()
                    buf[st + 5 + a.size] = (pkt.port and 255).toByte()
                    sp.setData(buf, st, hl + len)
                    sp.address = clientAddr
                    sp.port = cPort
                    try { us.send(sp) } catch (e: Exception) {
                        logUdpSendFailure("클라이언트", "${clientAddr.hostAddress}:$cPort", e)
                        continue
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { us.close() } catch (_: Exception) {}
                try { netUs.close() } catch (_: Exception) {}
                try { c.close() } catch (_: Exception) {}
            }
        }

        try {
            while (running && !us.isClosed && !netUs.isClosed) {
                try {
                    if (i.read() < 0) break
                } catch (_: SocketTimeoutException) {
                    if (us.isClosed || netUs.isClosed ||
                        System.currentTimeMillis() - lastActive.get() > UDP_IDLE_TIMEOUT_MS) break
                }
            }
        } catch (_: Exception) {
        } finally {
            activeUdp.decrementAndGet()
            activeDatagrams.remove(us)
            activeDatagrams.remove(netUs)
            try { us.close() } catch (_: Exception) {}
            try { netUs.close() } catch (_: Exception) {}
            AppLog.i("srv", "UDP_ASSOCIATE 종료 relay=${us.localPort} active=${activeUdp.get()}")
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
            val sock = try {
                relayNetwork?.socketFactory?.createSocket() ?: Socket()
            } catch (_: Throwable) { Socket() }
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
            // v1.36: 릴레이 모드에서는 업스트림 UDP 소켓을 핫스팟 Wi-Fi 망에 묶는다.
            try { relayNetwork?.bindSocket(upUs) } catch (_: Throwable) {}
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

            // v1.42: 업스트림(SOCKS5 서버) 제어 연결 감시 — 서버가 연결을 닫으면(서버 재시작·유휴 정리·망 끊김)
            //   이 UDP 연관을 정리해 hev 가 다음 패킷에서 새 SOCKS5 UDP 연관을 맺게 한다.
            //   예전에는 서버 쪽이 닫혀도 클라이언트가 보내는 동안 이 연관이 그대로 남아 UDP(QUIC·게임)가 먹통이었다.
            thread(isDaemon = true, name = "socks-up-ctl") {
                try {
                    val ctlIn = sock.getInputStream()
                    val b = ByteArray(1)
                    while (running && !us.isClosed && !upUs.isClosed) {
                        val r = try {
                            ctlIn.read(b)
                        } catch (_: java.net.SocketTimeoutException) {
                            continue
                        }
                        if (r < 0) break
                    }
                } catch (_: Throwable) {
                } finally {
                    try { us.close() } catch (_: Exception) {}
                    try { upUs.close() } catch (_: Exception) {}
                    try { sock.close() } catch (_: Exception) {}
                    try { c.close() } catch (_: Exception) {}
                    AppLog.i("srv", "업스트림 제어 연결 종료 → UDP 연관 정리(다음 패킷에서 재연결)")
                }
            }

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
                            if (System.currentTimeMillis() - lastActive.get() > UDP_IDLE_TIMEOUT_MS) break
                            continue
                        }
                        val prevPort = clientPort.get()
                        if (!sameAddress(p.address, clientAddr) || (prevPort != -1 && p.port != prevPort)) continue
                        if (prevPort == -1) clientPort.set(p.port)

                        val len = p.length
                        if (len < 10 || buf[2].toInt() != 0) continue

                        var idx = 3
                        val at = buf[idx++].toInt() and 255
                        val addrStart = idx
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
                                idx += l
                            }
                            4 -> {
                                if (idx + 18 > len) continue
                                idx += 16
                            }
                            else -> continue
                        }
                        if (idx + 2 > len) continue
                        val dp = DnsTcpFraming.decodeLength(buf[idx].toInt(), buf[idx + 1].toInt())

                        // v1.38: 원격 클라이언트(로컬 릴레이)에서 목적지 포트가 53 인 DNS 질의는
                        //   업스트림으로 UDP 전송하지 않고, 이미 100% 동작하는 TCP CONNECT 경로로
                        //   RFC 1035 DNS-over-TCP 로 전달한다. pool.execute 로 비동기 처리해
                        //   us.receive 루프가 블로킹되지 않게 한다.
                        if (dp == DnsTcpFraming.DNS_PORT && relayUpstreamHost != null) {
                            val payloadOff = idx + 2
                            val query = buf.copyOfRange(payloadOff, len)
                            val replyPort = clientPort.get()
                            if (query.isEmpty() || replyPort <= 0) continue
                            val replyAddr = when (at) {
                                1 -> buf.copyOfRange(addrStart, addrStart + 4)
                                4 -> buf.copyOfRange(addrStart, addrStart + 16)
                                3 -> {
                                    val l = buf[addrStart].toInt() and 255
                                    if (l <= 0 || addrStart + 1 + l > len) continue
                                    buf.copyOfRange(addrStart + 1, addrStart + 1 + l)
                                }
                                else -> continue
                            }
                            val replyAddrCopy = replyAddr.copyOf()
                            lastActive.set(System.currentTimeMillis())
                            // v1.42: AAAA(IPv6) 질의는 이 VPN 이 IPv4 전용이라 빈 응답(NOERROR, 답 없음)으로 바로 답한다.
                            //   local 모드의 hev mapdns 와 같은 결과 — 앱이 나갈 수 없는 IPv6 주소로 먼저 붙다 멈추지 않는다.
                            if (DnsTcpFraming.isAaaaQuery(query)) {
                                val empty = DnsTcpFraming.emptyNoDataResponse(query)
                                if (empty != null) {
                                    try {
                                        val emptyPkt = DnsTcpFraming.buildUdpResponse(at, replyAddrCopy, dp, empty)
                                        us.send(DatagramPacket(emptyPkt, emptyPkt.size, clientAddr, replyPort))
                                        lastActive.set(System.currentTimeMillis())
                                        if (dnsAaaaThrottle.shouldLog("dns-aaaa")) {
                                            val msg = "DNS AAAA 빈 응답(IPv4 전용 터널) — IPv6 연결 시도 지연 방지"
                                            recordEvent(msg)
                                            AppLog.i("srv", msg)
                                        }
                                    } catch (e: Exception) {
                                        logUdpSendFailure("클라이언트", "${clientAddr.hostAddress}:$replyPort", e)
                                    }
                                }
                                continue
                            }
                            try {
                                pool.execute {
                                    if (!running) return@execute
                                    try {
                                        val (dnsResp, via) = dnsLookupViaTcp(upHost, upPort, query)
                                        if (!running) return@execute
                                        val out = DnsTcpFraming.buildUdpResponse(at, replyAddrCopy, dp, dnsResp)
                                        val replyPkt = DatagramPacket(out, out.size, clientAddr, replyPort)
                                        us.send(replyPkt)
                                        lastActive.set(System.currentTimeMillis())
                                        if (dnsTcpOkThrottle.shouldLog("dns-tcp-ok:$via")) {
                                            val msg = "DNS-over-TCP 성공 $via 질의=${query.size}B 응답=${dnsResp.size}B"
                                            recordEvent(msg)
                                            AppLog.i("srv", msg)
                                        }
                                    } catch (e: Exception) {
                                        if (dnsTcpFailThrottle.shouldLog("dns-tcp-fail:${e.javaClass.simpleName}")) {
                                            val msg = DisconnectLog.cause(
                                                DisconnectLog.DNS_FAIL,
                                                "DNS-over-TCP 실패 ${e.javaClass.simpleName}: ${e.message} → SERVFAIL 즉시 응답"
                                            )
                                            recordEvent(msg)
                                            AppLog.e("srv", msg)
                                        }
                                        // v1.43: 모든 업스트림 DNS 서버가 실패해도 클라이언트가 5초씩 기다리지 않도록
                                        //   즉시 SERVFAIL 응답을 돌려준다(리졸버가 바로 다른 경로를 시도).
                                        try {
                                            val sf = DnsTcpFraming.servfailResponse(query)
                                            if (sf != null && running) {
                                                val out = DnsTcpFraming.buildUdpResponse(at, replyAddrCopy, dp, sf)
                                                us.send(DatagramPacket(out, out.size, clientAddr, replyPort))
                                            }
                                        } catch (_: Exception) {}
                                    }
                                }
                            } catch (e: Exception) {
                                if (dnsTcpFailThrottle.shouldLog("dns-tcp-submit:${e.javaClass.simpleName}")) {
                                    AppLog.e("srv", "DNS-over-TCP 작업 제출 실패 ${e.javaClass.simpleName}: ${e.message}")
                                }
                            }
                            continue
                        }

                        sp.setData(forwardBuf, 0, forwardLen)
                        sp.address = upRelayAddr
                        sp.port = rbndPort
                        // v1.35: 업스트림 UDP 전송 실패도 무음으로 묵히지 않는다.
                        try { upUs.send(sp) } catch (e: Exception) {
                            logUdpSendFailure("업스트림", "${upRelayAddr.hostAddress}:$rbndPort", e)
                            continue
                        }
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
                            if (System.currentTimeMillis() - lastActive.get() > UDP_IDLE_TIMEOUT_MS) break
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
                        try { us.send(sp) } catch (e: Exception) {
                            logUdpSendFailure("클라이언트", "${clientAddr.hostAddress}:$cPort", e)
                            continue
                        }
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
                        if (us.isClosed || upUs.isClosed || System.currentTimeMillis() - lastActive.get() > UDP_IDLE_TIMEOUT_MS) break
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
