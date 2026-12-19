package com.myinternet.share

import android.content.Context

/**
 * v1.31: 선택한 DoH 프리셋을 SharedPreferences(\"doh_prefs\")에 저장하고 읽는다.
 * 저장/해석 로직은 [DohPresets] (순수 Kotlin)에 있다.
 */
object DohSettings {
    private const val PREFS = "doh_prefs"
    private const val KEY_PRESET = "preset_id"
    private const val KEY_CUSTOM_URL = "custom_url"

    private fun ctx(): Context? = try {
        App.instance
    } catch (_: Throwable) {
        null
    }

    fun presetId(ctx: Context? = ctx()): String {
        val c = ctx ?: return DohPresets.DEFAULT_ID
        return try {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_PRESET, DohPresets.DEFAULT_ID) ?: DohPresets.DEFAULT_ID
        } catch (_: Throwable) {
            DohPresets.DEFAULT_ID
        }
    }

    fun customUrl(ctx: Context? = ctx()): String {
        val c = ctx ?: return ""
        return try {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_CUSTOM_URL, "") ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    fun setPreset(ctx: Context, presetId: String, customUrl: String = customUrl(ctx)) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PRESET, presetId)
                .putString(KEY_CUSTOM_URL, customUrl.trim())
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun queryUrl(host: String, ctx: Context? = ctx()): String =
        DohPresets.queryUrl(presetId(ctx), customUrl(ctx), host)

    fun xrayServers(ctx: Context? = ctx()): List<String> =
        DohPresets.xrayServers(presetId(ctx), customUrl(ctx))

    fun shortLabel(ctx: Context? = ctx()): String =
        DohPresets.shortLabel(presetId(ctx), customUrl(ctx))

    fun label(ctx: Context? = ctx()): String =
        DohPresets.label(presetId(ctx), customUrl(ctx))
}
