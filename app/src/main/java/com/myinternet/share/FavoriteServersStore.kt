package com.myinternet.share

import android.content.Context

/** v1.31: 즐겨찾기 서버 키(VpnGateServer.id) 저장소. */
object FavoriteServersStore {
    private const val PREFS = "server_favorites"
    private const val KEY_IDS = "ids"

    fun all(ctx: Context): Set<String> {
        return try {
            HashSet(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_IDS, emptySet()) ?: emptySet())
        } catch (_: Throwable) {
            emptySet()
        }
    }

    fun isFavorite(ctx: Context, id: String): Boolean = id in all(ctx)

    /** @return 토글 후 즐겨찾기 여부 */
    fun toggle(ctx: Context, id: String): Boolean {
        val set = HashSet(all(ctx))
        val added = if (set.contains(id)) { set.remove(id); false } else { set.add(id); true }
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_IDS, set).apply()
        } catch (_: Throwable) {
        }
        return added
    }

    fun count(ctx: Context): Int = all(ctx).size

    fun clear(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_IDS, emptySet()).apply()
        } catch (_: Throwable) {
        }
    }
}
