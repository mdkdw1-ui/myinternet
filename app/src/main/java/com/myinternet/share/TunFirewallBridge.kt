package com.myinternet.share

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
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

    private val pfdBridge: ParcelFileDescriptor
    private val pfdHev: ParcelFileDescriptor
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile private var running = true
    @Volatile private var cachedFwVersion = FirewallManager.version
    private val uidCache = ConcurrentHashMap<Int, Boolean>()
    private val flowCache = ConcurrentHashMap<FlowKey, Boolean>()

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

    fun start() {
        val tunIn = FileInputStream(tunFd.fileDescriptor)
        val tunOut = FileOutputStream(tunFd.fileDescriptor)
        val bridgeFd = pfdBridge.fileDescriptor

        upThread = thread(isDaemon = true, name = "fw-tun-up") {
            val buf = ByteArray(32768)
            try {
                while (running) {
                    val n = tunIn.read(buf)
                    if (n <= 0) {
                        if (n < 0) break
                        continue
                    }
                    if (!shouldDropPacket(buf, n)) {
                        Os.write(bridgeFd, buf, 0, n)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        downThread = thread(isDaemon = true, name = "fw-tun-down") {
            val buf = ByteArray(32768)
            try {
                while (running) {
                    val n = Os.read(bridgeFd, buf, 0, buf.size)
                    if (n <= 0) {
                        if (n < 0) break
                        continue
                    }
                    tunOut.write(buf, 0, n)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun stop() {
        running = false
        try { pfdBridge.close() } catch (_: Throwable) {}
        try { pfdHev.close() } catch (_: Throwable) {}
        try { upThread?.interrupt() } catch (_: Throwable) {}
        try { downThread?.interrupt() } catch (_: Throwable) {}
        upThread = null
        downThread = null
    }

    private fun shouldDropPacket(buf: ByteArray, len: Int): Boolean {
        if (!FirewallManager.isEnabled(ctx)) return false
        val ver = (buf[0].toInt() ushr 4) and 0xF
        if (ver != 4 || len < 20) return false
        val ihl = (buf[0].toInt() and 0xF) * 4
        if (ihl < 20 || len < ihl + 4) return false

        val proto = buf[9].toInt() and 0xFF
        if (proto != OsConstants.IPPROTO_TCP && proto != OsConstants.IPPROTO_UDP) return false

        val curVer = FirewallManager.version
        if (curVer != cachedFwVersion) {
            uidCache.clear()
            flowCache.clear()
            cachedFwVersion = curVer
        }

        val srcPort = ((buf[ihl].toInt() and 0xFF) shl 8) or (buf[ihl + 1].toInt() and 0xFF)
        val dstPort = ((buf[ihl + 2].toInt() and 0xFF) shl 8) or (buf[ihl + 3].toInt() and 0xFF)
        val dstIpInt = ((buf[16].toInt() and 0xFF) shl 24) or
            ((buf[17].toInt() and 0xFF) shl 16) or
            ((buf[18].toInt() and 0xFF) shl 8) or
            (buf[19].toInt() and 0xFF)

        val key = FlowKey(proto, srcPort, dstIpInt, dstPort)
        flowCache[key]?.let { return it }

        val srcBytes = buf.copyOfRange(12, 16)
        val dstBytes = buf.copyOfRange(16, 20)
        val uid = resolveUid(proto, srcBytes, srcPort, dstBytes, dstPort)
        if (uid <= 0) return false

        val blocked = uidCache.getOrPut(uid) { FirewallManager.isUidBlocked(ctx, uid) }
        if (flowCache.size > 2048) flowCache.clear()
        flowCache[key] = blocked
        return blocked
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
