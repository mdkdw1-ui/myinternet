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
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class TunFirewallBridge(
    private val ctx: Context,
    private val tunFd: ParcelFileDescriptor
) {
    private data class FlowKey(val proto: Int, val srcPort: Int, val dstIp: Int, val dstPort: Int)
    private data class FlowEntry(val uid: Int, val resolvedAt: Long)

    private val pfdBridge: ParcelFileDescriptor
    private val pfdHev: ParcelFileDescriptor
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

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
                    traceDnsIfMatch("DOWN", buf, n, false)
                    var tries = 0
                    while (running) {
                        try {
                            Os.write(tunRawFd, buf, 0, n)
                            downPackets.incrementAndGet()
                            lastDownAt = System.currentTimeMillis()
                            break
                        } catch (t: Throwable) {
                            if (isTransientErrno(t) && ++tries <= 5) {
                                Thread.sleep(1)
                                continue
                            }
                            if (isTransientErrno(t)) {
                                writeDrops.incrementAndGet()
                                break
                            }
                            throw t
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running) AppLog.e("fw", "TunFirewallBridge downThread 중단", t)
            }
        }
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
