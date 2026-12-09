package com.myinternet.share

import android.content.Context

object FeatureFlags {
    private const val PREFS = "feature_flags"
    const val DNS_ENABLED = "dns_enabled"
    const val FIREWALL_ENABLED = "firewall_enabled"
    const val ADBLOCK_ENABLED = "adblock_enabled"
    const val MULTIHOP_ENABLED = "multihop_enabled"

    fun isEnabled(ctx: Context, key: String): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, true)

    fun setEnabled(ctx: Context, key: String, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(key, value).apply()
    }
}
