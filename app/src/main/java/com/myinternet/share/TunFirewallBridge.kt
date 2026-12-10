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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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

    private var upThread: Thread? = null
    private var downThread: Thread? = null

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

    fun start() {
        ForegroundAppTracker.start(ctx)
        val tunIn = FileInputStream(tunFd.fileDescriptor)
        val tunOut = FileOutputStream(tunFd.fileDescriptor)
        val bridgeFd = pfdBridge.fileDescriptor

        upThread = thread(isDaemon = true, name = "fw-tun-up") {
            val buf = ByteArray(32768)
            try {
                while (running) {
                    val n = try {
                        tunIn.read(buf)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) {
                            Thread.sleep(1)
                            continue
                        }
                        throw e
                    }
                    if (n <= 0) {
                        if (n < 0) break
                        continue
                    }
                    if (!shouldDropPacket(buf, n)) {
                        writeBridgeWithRetry(bridgeFd, buf, n)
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
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) {
                            Thread.sleep(1)
                            continue
                        }
                        throw e
                    }
                    if (n <= 0) {
                        if (n < 0) break
                        continue
                    }
                    try {
                        tunOut.write(buf, 0, n)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN || e.errno == OsConstants.ENOBUFS) {
                            Thread.sleep(1)
                            continue
                        }
                        throw e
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
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) {
                    continue
                }
                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.ENOBUFS) {
                    if (++tries <= 3) {
                        Thread.sleep(1)
                        continue
                    }
                    // 버퍼 포화 시 단일 IP 패킷 드롭으로 스레드 생존 보장 (TCP 재전송 처리)
                    return
                }
                throw e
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
