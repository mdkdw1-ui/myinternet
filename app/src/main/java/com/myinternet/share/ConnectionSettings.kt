package com.myinternet.share

import android.content.Context

/**
 * v1.31: 연결 끊김 자동 복구 · 임시 OpenVPN 자동 페일오버 설정.
 */
object ConnectionSettings {
    private const val PREFS = "connection_prefs"
    private const val KEY_AUTO_RECONNECT = "auto_reconnect"
    private const val KEY_AUTO_FAILOVER = "auto_failover"

    fun isAutoReconnect(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_RECONNECT, true)

    fun setAutoReconnect(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_RECONNECT, enabled).apply()
    }

    fun isAutoFailover(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_FAILOVER, true)

    fun setAutoFailover(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_FAILOVER, enabled).apply()
    }
}
