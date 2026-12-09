package com.myinternet.share

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

object AdBlockFilterManager {
    private val blockedDomains = ConcurrentHashMap.newKeySet<String>()
    private val whitelist = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loaded = false

    // ★ 게임사 키워드 (자동 화이트리스트)
    private val gameKeywords = listOf(
        "netmarble", "nexon", "ncsoft", "nhn", "kakao", "smilegate",
        "gamewith", "unity3d", "pubg", "supercell",
        "roblox", "mihoyo", "hoyoverse", "krafton", "gravity", "linecorp",
        "plaync", "pearlabyss", "wemade", "neowiz", "com2us",
        "gamevil", "devsisters", "riot", "epicgames",
        "tencent", "netease", "bandai", "sega", "square-enix", "capcom",
        "steam", "playstation", "nintendo", "xboxlive", "battle.net"
    )

    fun load(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                context.assets.open("adguard_dns_filter.txt").bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("!") || trimmed.startsWith("#")) return@forEach
                        val parts = trimmed.split(Regex("\\s+"))
                        val domain = when {
                            parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1") -> parts[1]
                            trimmed.startsWith("||") -> trimmed.removePrefix("||").removeSuffix("^")
                            else -> null
                        }
                        if (!domain.isNullOrBlank() && domain != "localhost") {
                            blockedDomains.add(domain.lowercase())
                        }
                    }
                }
                // 저장된 화이트리스트 복원
                context.getSharedPreferences("adblock_whitelist", Context.MODE_PRIVATE)
                    .getStringSet("domains", emptySet())?.forEach { whitelist.add(it.lowercase()) }
                loaded = true
                AppLog.i("adblock", "AdGuard: ${blockedDomains.size}개 차단 / ${whitelist.size}개 허용")
            } catch (t: Throwable) {
                AppLog.e("adblock", "필터 로드 실패", t)
            }
        }
    }

    fun isBlocked(domain: String): Boolean {
        val d = domain.lowercase()
        // 1. 화이트리스트 우선
        if (isWhitelisted(d)) return false
        // 2. 게임 키워드 → 자동 허용 + 학습
        if (gameKeywords.any { d.contains(it) }) {
            addToWhitelist(d)
            AppLog.i("adblock", "게임 자동 허용: $d")
            return false
        }
        // 3. 차단 필터 매칭 (서브도메인 포함)
        if (blockedDomains.contains(d)) return true
        var idx = d.indexOf('.')
        while (idx > 0) {
            if (blockedDomains.contains(d.substring(idx + 1))) return true
            idx = d.indexOf('.', idx + 1)
        }
        return false
    }

    private fun isWhitelisted(domain: String): Boolean {
        if (whitelist.contains(domain)) return true
        var idx = domain.indexOf('.')
        while (idx > 0) {
            if (whitelist.contains(domain.substring(idx + 1))) return true
            idx = domain.indexOf('.', idx + 1)
        }
        return false
    }

    fun addToWhitelist(domain: String) {
        val d = domain.lowercase()
        if (whitelist.add(d)) {
            try {
                App.instance.getSharedPreferences("adblock_whitelist", Context.MODE_PRIVATE)
                    .edit().putStringSet("domains", whitelist).apply()
            } catch (_: Throwable) {}
        }
    }

    fun whitelistSize(): Int = whitelist.size
    fun size(): Int = blockedDomains.size
}
