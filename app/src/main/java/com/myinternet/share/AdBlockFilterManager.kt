package com.myinternet.share

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

object AdBlockFilterManager {
    private val blockedDomains = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loaded = false

    fun load(context: Context) {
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
            loaded = true
            AppLog.i("adblock", "AdGuard 필터 로드: ${blockedDomains.size}개 도메인")
        } catch (t: Throwable) {
            AppLog.e("adblock", "필터 로드 실패", t)
        }
    }

    fun isBlocked(domain: String): Boolean {
        val d = domain.lowercase()
        if (blockedDomains.contains(d)) return true
        var idx = d.indexOf('.')
        while (idx > 0) {
            if (blockedDomains.contains(d.substring(idx + 1))) return true
            idx = d.indexOf('.', idx + 1)
        }
        return false
    }

    fun size(): Int = blockedDomains.size
}
