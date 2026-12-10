package com.myinternet.share

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AppLog {
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private const val MAX = 400_000L

    private val fileLock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AppLog-IO").apply { isDaemon = true }
    }

    fun init(ctx: Context) {
        if (file == null) file = File(ctx.applicationContext.filesDir, "app.log")
    }

    fun log(level: String, tag: String, msg: String, t: Throwable? = null) {
        android.util.Log.println(if (level == "E") android.util.Log.ERROR else android.util.Log.INFO, "MI-$tag", msg)
        val f = file ?: return
        val timestamp = fmt.format(Date())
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

    private fun runCmdWithTimeout(cmd: Array<String>): String {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(cmd)
            Thread { try { p.errorStream.bufferedReader().readText() } catch (_: Exception) {} }.start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(3, TimeUnit.SECONDS)
            out
        } catch (e: Exception) {
            "(실행 실패: ${e.message})"
        } finally {
            try { p?.destroy() } catch (_: Exception) {}
        }
    }

    fun readLogcat(): String = runCmdWithTimeout(arrayOf("logcat", "-d", "-v", "time", "-t", "500"))

    fun readCrashBuffer(): String = runCmdWithTimeout(arrayOf("logcat", "-d", "-b", "crash", "-v", "time", "-t", "200"))

    fun clear(ctx: Context, onDone: (() -> Unit)? = null) {
        ioExecutor.execute {
            synchronized(fileLock) {
                try { File(ctx.filesDir, "app.log").delete() } catch (_: Exception) {}
                try { File(ctx.filesDir, "hev.log").delete() } catch (_: Exception) {}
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
