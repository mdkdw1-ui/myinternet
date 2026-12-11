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

        var r: Socket? = null
        var err: Exception? = null
        val startTime = System.currentTimeMillis()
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

        val rs = r
        if (rs == null) {
            val errKey = "$targetHost:$dport:${err?.javaClass?.simpleName}"
            val nowErr = System.currentTimeMillis()
            val lastErrLog = errLogThrottle[errKey] ?: 0L
            if (nowErr - lastErrLog > 15_000L) {
                errLogThrottle[errKey] = nowErr
                if (errLogThrottle.size > 500) errLogThrottle.clear()
                recordEvent("CONNECT 실패 $targetHost:$dport ${err?.javaClass?.simpleName}")
                AppLog.e("srv", "CONNECT 실패 $targetHost:$dport ${err?.javaClass?.simpleName}")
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
}
