package com.myinternet.share

import android.content.Context
import java.io.DataInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

object UpstreamProxyManager {
    private const val PREFS = "upstream_proxy_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"

    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 10808

    private val KNOWN_PROXY_PACKAGES = arrayOf(
        "com.v2ray.ang",
        "com.v2ray.actinium",
        "moe.nb4a",
        "io.nekohasekai.sfa",
        "app.hiddify.com",
        "com.github.kr328.clash",
        "com.metacubed.clash.meta",
        "com.matsuri.android",
        "com.kitsunebi.kitsunebi4android",
        "org.shadowsocks.android",
        "com.github.shadowsocks",
        "com.termux"
    )

    private val LAUNCHABLE_PROXY_APPS = arrayOf(
        "v2rayNG" to "com.v2ray.ang",
        "v2rayNG (Actinium)" to "com.v2ray.actinium",
        "NekoBox" to "moe.nb4a",
        "sing-box" to "io.nekohasekai.sfa",
        "Hiddify" to "app.hiddify.com",
        "Clash Meta" to "com.metacubed.clash.meta"
    )

    fun findInstalledProxyApps(ctx: Context): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val pm = ctx.packageManager
        for ((label, pkg) in LAUNCHABLE_PROXY_APPS) {
            try {
                if (pm.getLaunchIntentForPackage(pkg) != null) {
                    out.add(label to pkg)
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getHost(ctx: Context): String {
        val h = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HOST, DEFAULT_HOST)?.trim()
        return if (h.isNullOrEmpty()) DEFAULT_HOST else h
    }

    fun getPort(ctx: Context): Int {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_PORT, DEFAULT_PORT)
        return if (p in 1..65535) p else DEFAULT_PORT
    }

    fun getEndpointText(ctx: Context): String = "${getHost(ctx)}:${getPort(ctx)}"

    fun setEndpoint(ctx: Context, raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        var host = text
        var port = getPort(ctx)
        val colon = text.lastIndexOf(':')
        if (colon > 0 && colon < text.length - 1 && !text.endsWith(']')) {
            val hPart = text.substring(0, colon).trim()
            val pPart = text.substring(colon + 1).trim().toIntOrNull() ?: return false
            if (hPart.isEmpty() || pPart !in 1..65535) return false
            host = hPart
            port = pPart
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOST, host)
            .putInt(KEY_PORT, port)
            .apply()
        return true
    }

    fun summaryText(ctx: Context): String {
        return if (isEnabled(ctx)) "ON (${getHost(ctx)}:${getPort(ctx)})" else "OFF"
    }

    private fun findListeningUidsForPort(port: Int): Set<Int> {
        val out = HashSet<Int>()
        val targetHex = String.format("%04X", port)
        for (path in arrayOf("/proc/net/tcp", "/proc/net/tcp6")) {
            try {
                val f = File(path)
                if (!f.canRead()) continue
                f.forEachLine { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 8 && cols[3] == "0A") {
                        val localAddr = cols[1]
                        val colon = localAddr.lastIndexOf(':')
                        if (colon > 0 && localAddr.substring(colon + 1).equals(targetHex, ignoreCase = true)) {
                            cols[7].toIntOrNull()?.let { if (it > 0) out.add(it) }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun getBypassPackages(ctx: Context): Set<String> {
        val out = LinkedHashSet<String>()
        val pm = ctx.packageManager
        for (pkg in KNOWN_PROXY_PACKAGES) {
            if (pkg == ctx.packageName) continue
            try {
                pm.getPackageInfo(pkg, 0)
                out.add(pkg)
            } catch (_: Throwable) {}
        }
        val uids = findListeningUidsForPort(getPort(ctx))
        for (uid in uids) {
            try {
                val pkgs = pm.getPackagesForUid(uid) ?: continue
                for (p in pkgs) {
                    if (p != ctx.packageName) out.add(p)
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    fun testConnection(host: String, port: Int): String {
        var s: Socket? = null
        return try {
            val sock = Socket()
            sock.connect(InetSocketAddress(host, port), 2500)
            sock.soTimeout = 2500
            s = sock
            val o = sock.getOutputStream()
            val i = DataInputStream(sock.getInputStream())
            o.write(byteArrayOf(5, 1, 0))
            o.flush()
            val ver = i.readUnsignedByte()
            val method = i.readUnsignedByte()
            if (ver == 5 && method == 0) {
                "연결 성공 ($host:$port) · SOCKS5 응답 정상"
            } else {
                "응답 오류 (ver=$ver method=$method) · 인증 없는 SOCKS5가 필요합니다"
            }
        } catch (t: Throwable) {
            "연결 실패 ($host:$port): ${t.message ?: t.javaClass.simpleName}\n※ v2rayNG / NekoBox / sing-box가 실행 중인지 확인하세요."
        } finally {
            try { s?.close() } catch (_: Throwable) {}
        }
    }
}
