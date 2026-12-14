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
