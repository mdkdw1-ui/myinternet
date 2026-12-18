package com.myinternet.share

import android.content.Context
import android.os.Build
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AppLog {
    private var file: File? = null
    private var appCtx: Context? = null
    // SimpleDateFormat 은 스레드 안전하지 않다. AppLog 는 여러 스레드(서비스·프로브·UI)에서
    // 동시에 불리므로 스레드마다 따로 만들어 날짜 문자열이 깨지거나 예외가 나지 않게 한다.
    private val fmt = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US) }
    private const val MAX = 400_000L
    const val DIAG_PORT = 19819

    private val fileLock = Any()
    @Volatile private var diagStarted = false
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AppLog-IO").apply { isDaemon = true }
    }

    fun init(ctx: Context) {
        synchronized(this) {
            appCtx = ctx.applicationContext
            if (file == null) file = File(ctx.applicationContext.filesDir, "app.log")
            if (!diagStarted) {
                diagStarted = true
                startDiagServer()
            }
        }
    }

    private fun startDiagServer() {
        val t = Thread({
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), DIAG_PORT))
                }
                while (!Thread.currentThread().isInterrupted) {
                    val sock = try { ss.accept() } catch (_: Throwable) { break }
                    Thread({
                        try {
                            sock.soTimeout = 1500
                            val r = sock.getInputStream().bufferedReader()
                            while (true) {
                                val line = r.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val body = buildDiagReport().toByteArray(Charsets.UTF_8)
                            val hdr = ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/plain; charset=utf-8\r\n" +
                                "Content-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                            val os = sock.getOutputStream()
                            os.write(hdr)
                            os.write(body)
                            os.flush()
                        } catch (_: Throwable) {
                        } finally {
                            try { sock.close() } catch (_: Throwable) {}
                        }
                    }, "AppLog-DiagClient").apply { isDaemon = true }.start()
                }
            } catch (_: Throwable) {
            } finally {
                try { ss?.close() } catch (_: Throwable) {}
            }
        }, "AppLog-Diag")
        t.isDaemon = true
        t.start()
    }

    fun buildDiagReport(): String {
        val sb = StringBuilder()
        sb.append("pid=").append(android.os.Process.myPid())
            .append(" sdk=").append(Build.VERSION.SDK_INT).append('\n')
        sb.append("vpn: running=").append(BraveVPNService.running)
            .append(" mode=").append(BraveVPNService.currentActiveMode.ifEmpty { "-" })
            .append(" lastError=").append(BraveVPNService.lastError.ifEmpty { "-" }).append('\n')
        val stats = BraveVPNService.getStatsSafe()
        if (stats != null && stats.size >= 4) {
            sb.append("hev.stats: tx=").append(stats[1]).append("B rx=").append(stats[3]).append("B\n")
        } else {
            sb.append("hev.stats: -\n")
        }
        sb.append("localSocks: ").append(BraveVPNService.localSocksInstance?.diagSummary() ?: "-").append('\n')
        sb.append("bridge: ").append(BraveVPNService.activeBridge?.diagSummary() ?: "-")
            .append(" localDnsMap=").append(LocalDnsMap.size()).append('\n')
        sb.append("server: running=").append(ServerService.running)
            .append(" port=").append(ServerService.PORT)
            .append(" clients=").append(ServerService.activeClientCount).append('\n')
        sb.append("wireguard: running=").append(WireGuardService.running)
            .append(" lastError=").append(WireGuardService.lastError.ifEmpty { "-" }).append('\n')
        sb.append("xray: running=").append(XrayService.running)
            .append(" starting=").append(XrayService.starting)
            .append(" transition=").append(XrayService.transitioning)
            .append(" alive=").append(XrayService.isCoreAlive())
            .append(" profile=").append(XrayService.activeProfileName.ifEmpty { "-" })
            .append(" lastError=").append(XrayService.lastError.ifEmpty { "-" }).append('\n')

        val ctx = appCtx
        if (ctx != null) {
            sb.append("firewall: ").append(FirewallManager.summaryText(ctx)).append('\n')
            sb.append("tracker: screenActive=").append(ForegroundAppTracker.isScreenActive)
                .append(" usageAccess=").append(ForegroundAppTracker.hasUsageAccess(ctx))
                .append(" batteryOptIgnored=").append(ForegroundAppTracker.isBatteryOptimizationIgnored(ctx))
                .append(" fgPkg=").append(ForegroundAppTracker.currentForegroundPkg ?: "-")
                .append(" fgUid=").append(ForegroundAppTracker.currentForegroundUid).append('\n')
            sb.append("adblock: blocked=").append(AdBlockFilterManager.size())
                .append(" whitelist=").append(AdBlockFilterManager.whitelistSize()).append('\n')
            sb.append("upstream: ").append(UpstreamProxyManager.summaryText(ctx)).append('\n')
        }

        val xrayTail = if (ctx != null) {
            try {
                val xf = java.io.File(ctx.filesDir, EmbeddedXrayManager.XRAY_LOG)
                if (xf.exists()) {
                    synchronized(fileLock) { xf.readText() }.lineSequence().toList().takeLast(25).joinToString("\n")
                } else "(xray.log 없음)"
            } catch (t: Throwable) { "(xray.log 오류: ${t.message})" }
        } else "-"

        val hevTail = if (ctx != null) {
            try {
                val hf = File(ctx.filesDir, "hev.log")
                if (hf.exists()) {
                    synchronized(fileLock) { hf.readText() }.lineSequence().toList().takeLast(15).joinToString("\n")
                } else "(hev.log 없음)"
            } catch (t: Throwable) { "(hev.log 오류: ${t.message})" }
        } else "-"

        val tail = try {
            val f = file
            if (f != null && f.exists()) {
                synchronized(fileLock) { f.readText() }.lineSequence().toList().takeLast(20).joinToString("\n")
            } else "(app.log 없음)"
        } catch (t: Throwable) { "(app.log 오류: ${t.message})" }

        sb.append("\n--- recent dns (up/down) ---\n")
            .append(BraveVPNService.activeBridge?.recentDnsTrace() ?: "(bridge 없음)")
        sb.append("\n\n--- socks5 events ---\n")
            .append(BraveVPNService.localSocksInstance?.recentEventsSummary() ?: "-")
        sb.append("\n\n--- xray.log tail (25) ---\n").append(xrayTail)
        sb.append("\n\n--- hev.log tail (15) ---\n").append(hevTail)
        sb.append("\n\n--- recent errors ---\n").append(extractErrorSummary(tail, hevTail))
        sb.append("\n\n--- app.log tail (20) ---\n").append(tail).append('\n')
        return sb.toString()
    }

    fun log(level: String, tag: String, msg: String, t: Throwable? = null) {
        android.util.Log.println(if (level == "E") android.util.Log.ERROR else android.util.Log.INFO, "MI-$tag", msg)
        val f = file ?: return
        val timestamp = (fmt.get() ?: SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)).format(Date())
        val trace = if (t != null) android.util.Log.getStackTraceString(t) else null

        ioExecutor.execute {
            synchronized(fileLock) {
                try {
                    if (f.length() > MAX) {
                        val txt = f.readText()
                        f.writeText(txt.takeLast((MAX / 2).toInt()))
                    }
                    val sb = StringBuilder()
                    sb.append(timestamp).append(' ').append(level).append('/').append(tag).append(": ").append(msg).append('\n')
                    if (trace != null) sb.append(trace).append('\n')
                    f.appendText(sb.toString())
                } catch (_: Exception) {}
            }
        }
    }

    fun i(tag: String, msg: String) = log("I", tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) = log("E", tag, msg, t)

    fun readFile(ctx: Context, name: String): String = synchronized(fileLock) {
        try {
            val f = File(ctx.filesDir, name)
            if (f.exists()) f.readText() else "(없음)"
        } catch (e: Exception) { "(읽기 실패: ${e.message})" }
    }

    /** 파일 끝에서 maxLines 줄만 읽는다(큰 로그도 OOM 없이 — 512KB 만 읽는다). */
    fun readTail(ctx: Context, name: String, maxLines: Int): String = synchronized(fileLock) {
        try {
            val f = File(ctx.filesDir, name)
            if (!f.exists()) return "(없음)"
            readTailFile(f, maxLines)
        } catch (e: Exception) {
            "(읽기 실패: ${e.message})"
        }
    }

    private fun readTailFile(f: File, maxLines: Int): String {
        val maxBytes = 512L * 1024L
        java.io.RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            val start = (len - maxBytes).coerceAtLeast(0L)
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            var text = String(buf, Charsets.UTF_8)
            if (start > 0L) {
                // 중간에서 시작했으면 첫 줄이 잘렸을 수 있다.
                val nl = text.indexOf('\n')
                if (nl >= 0) text = text.substring(nl + 1)
            }
            val lines = text.lineSequence().toList()
            return if (lines.size <= maxLines) lines.joinToString("\n")
            else lines.subList(lines.size - maxLines, lines.size).joinToString("\n")
        }
    }

    private fun runCmdWithTimeout(cmd: Array<String>): String {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(cmd)
            Thread { try { p.errorStream.bufferedReader().readText() } catch (_: Exception) {} }.apply { isDaemon = true }.start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(3, TimeUnit.SECONDS)
            out
        } catch (e: Exception) {
            "(실행 실패: ${e.message})"
        } finally {
            try { p?.destroy() } catch (_: Exception) {}
        }
    }

    private val noiseMarkers = arrayOf(
        "VRI[", "BLASTBufferQueue", "HWUI", "TDesigner", "LiveIconUtils",
        "AppIconSolution", "Kumiho", "AbsListView", "InputTransport",
        "InputMethod", "Insets", "ImeFocusController", "ImeTracker",
        "Choreographer", "BBA2", "vendor.perf.ems.egg", "GSC",
        "ScrollView", "Surface (", "ViewRootImpl", "CompatibilityInfo",
        "NativeTurbo", "DecorView", "WindowOnBackDispatcher", "ResourcesManager",
        "OpenGLRenderer", "Adreno", "Mali", "BufferQueue", "Toast"
    )

    private fun isNoiseLine(line: String): Boolean {
        for (m in noiseMarkers) {
            if (line.contains(m)) return true
        }
        return false
    }

    fun readLogcat(): String = runCmdWithTimeout(arrayOf("logcat", "-d", "-v", "time", "-t", "800"))

    fun readLogcatFiltered(): String {
        val raw = runCmdWithTimeout(arrayOf("logcat", "-d", "-v", "time", "-t", "1500"))
        if (raw.startsWith("(실행 실패")) return raw
        val filtered = raw.lineSequence()
            .filter { line ->
                line.isNotBlank() && !isNoiseLine(line) && (
                    line.contains("MI-") ||
                    line.contains(" E/") ||
                    line.startsWith("E/") ||
                    line.contains(" F/") ||
                    line.startsWith("F/") ||
                    line.contains("AndroidRuntime") ||
                    line.contains("FATAL EXCEPTION") ||
                    line.contains("Caused by:")
                )
            }
            .toList()
        return if (filtered.isEmpty()) "(핵심 로그 또는 에러 없음)" else filtered.takeLast(400).joinToString("\n")
    }

    fun extractErrorSummary(vararg sources: String): String {
        val errKeywords = arrayOf(
            " E/", " F/", "실패", "오류", "중단", "거부", "세션 예외", "예외:",
            "비정상", "초과", "Exception", "Error", "FATAL",
            "Caused by:", "ECONN", "ETIMEDOUT", "ENOBUFS"
        )
        val out = LinkedHashMap<String, String>()
        for (src in sources) {
            for (line in src.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty() || isNoiseLine(t)) continue
                if (t == "(없음)" || t == "(핵심 로그 또는 에러 없음)") continue
                val isErr = t.startsWith("E/") || errKeywords.any { t.contains(it) }
                if (isErr) {
                    val sig = t.substringAfter(": ", t)
                    out[sig] = t
                }
            }
        }
        val values = out.values.toList()
        return if (values.isEmpty()) "(최근 오류 없음)" else values.takeLast(80).joinToString("\n")
    }

    fun readCrashBuffer(): String = runCmdWithTimeout(arrayOf("logcat", "-d", "-b", "crash", "-v", "time", "-t", "200"))

    fun clear(ctx: Context, onDone: (() -> Unit)? = null) {
        ioExecutor.execute {
            synchronized(fileLock) {
                try { File(ctx.filesDir, "app.log").delete() } catch (_: Exception) {}
                try { File(ctx.filesDir, "hev.log").delete() } catch (_: Exception) {}
                try { File(ctx.filesDir, EmbeddedXrayManager.XRAY_LOG).delete() } catch (_: Exception) {}
                try { File(ctx.filesDir, EmbeddedXrayManager.XRAY_ACCESS_LOG).delete() } catch (_: Exception) {}
                try {
                    val p = Runtime.getRuntime().exec(arrayOf("logcat", "-c"))
                    p.waitFor(2, TimeUnit.SECONDS)
                    p.destroy()
                } catch (_: Exception) {}
            }
            onDone?.invoke()
        }
    }
}
