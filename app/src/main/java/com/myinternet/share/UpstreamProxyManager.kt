package com.myinternet.share

import android.content.Context

/**
 * 내장 우회(XrayService) 전용 업스트림 브리지.
 *
 * 이 앱은 외부 프록시 앱(v2rayNG·NekoBox·sing-box 등)을 쓰지 않는다.
 * 업스트림은 XrayService 가 띄우는 로컬 SOCKS5(기본 127.0.0.1:10808) 하나뿐이며,
 * 그 코어가 살아 있을 때만([isActive]) 통신이 이 경유지를 쓴다.
 */
object UpstreamProxyManager {
    private const val PREFS = "upstream_proxy_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"

    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 10808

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

    /**
     * 내장 우회 코어가 실제로 돌고 있을 때만 업스트림을 쓴다.
     * (설정만 true 로 남아 죽은 127.0.0.1:10808 에 붙는 것을 막는 안전장치)
     */
    fun isActive(ctx: Context): Boolean =
        isEnabled(ctx) &&
            XrayService.isCoreAlive() &&
            getHost(ctx) == EmbeddedXrayManager.DEFAULT_SOCKS_HOST &&
            getPort(ctx) == EmbeddedXrayManager.DEFAULT_SOCKS_PORT

    /**
     * 앱/서비스 시작 시, 이전 세션이나 비정상 종료로 enabled=true 가 남아 있으면 정리한다.
     * @return 정리했으면 true
     */
    fun disableIfXrayStopped(ctx: Context): Boolean {
        if (!isEnabled(ctx)) return false
        if (XrayService.running || XrayService.starting || XrayService.transitioning) return false
        setEnabled(ctx, false)
        AppLog.i("upstream", "내장 우회가 꺼져 있어 업스트림 설정 해제 (${getEndpointText(ctx)})")
        return true
    }
    /** 내장 우회 주소로 잡힌 업스트림 설정만 해제한다. */
    fun clearOwnEndpoint(ctx: Context) {
        if (getHost(ctx) == DEFAULT_HOST && getPort(ctx) == EmbeddedXrayManager.DEFAULT_SOCKS_PORT) {
            setEnabled(ctx, false)
        }
    }

    fun summaryText(ctx: Context): String = when {
        isActive(ctx) -> "내장우회 ON (${getEndpointText(ctx)})"
        isEnabled(ctx) -> "대기 (내장 우회 꺼짐 · 경유 안 함)"
        else -> "OFF"
    }
}
