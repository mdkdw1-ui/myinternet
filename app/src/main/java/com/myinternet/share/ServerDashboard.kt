package com.myinternet.share

/**
 * v1.31: 즐겨찾기 서버 핀 고정 + 국가/속도/핑 대시보드 순수 로직.
 *
 * 참고: 2dust/v2rayNG 는 서버 목록에서 자주 쓰는 서버를 위로 고정하고, 프로필마다
 * 지연·속도를 함께 보여 준다. 여기서는 VPNGate 후보(ServerProbe)에 같은 패턴을 적용한다.
 */
data class CountryStat(
    val code: String,
    val count: Int,
    val bestLatencyMs: Int,
    val bestSpeedMbps: Double,
    val bestGrade: VpnSpeedGrade
)

data class DashboardSummary(
    val total: Int,
    val favoriteCount: Int,
    val countryCount: Int,
    val countries: List<CountryStat>,
    val fastest: ServerProbe?
)

object ServerDashboard {

    fun countryLabel(p: ServerProbe): String =
        p.server.countryShort.ifBlank { p.server.country }.ifBlank { "?" }

    fun favoriteProbes(list: List<ServerProbe>, favoriteIds: Set<String>): List<ServerProbe> =
        list.filter { it.server.id in favoriteIds }

    /** 즐겨찾기를 원래 품질 순서 그대로 맨 위에 고정한다(핀 고정). */
    fun pinnedOrder(list: List<ServerProbe>, favoriteIds: Set<String>): List<ServerProbe> {
        if (favoriteIds.isEmpty()) return list
        val fav = ArrayList<ServerProbe>()
        val rest = ArrayList<ServerProbe>()
        for (p in list) {
            if (p.server.id in favoriteIds) fav += p else rest += p
        }
        return fav + rest
    }

    /**
     * 국가별 통계 — 개수 내림차순 → 최고 지연 오름차순 → 국가 코드순.
     * 같은 국가 안에서 가장 빠른(등급/지연/회선속도) 서버를 대표로 삼는다.
     */
    fun countryStats(list: List<ServerProbe>): List<CountryStat> {
        if (list.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<ServerProbe>>()
        for (p in list) grouped.getOrPut(countryLabel(p)) { ArrayList() } += p
        val stats = grouped.map { (code, items) ->
            val best = items.sortedWith(
                compareBy<ServerProbe> { OpenVpnProbe.speedGradeOf(it).ordinal }
                    .thenBy { if (it.latencyMs > 0) it.latencyMs else Int.MAX_VALUE }
                    .thenByDescending { it.server.speedMbps }
                    .thenBy { it.server.ip }
            ).first()
            CountryStat(
                code = code,
                count = items.size,
                bestLatencyMs = best.latencyMs,
                bestSpeedMbps = best.server.speedMbps,
                bestGrade = OpenVpnProbe.speedGradeOf(best)
            )
        }
        return stats.sortedWith(
            compareByDescending<CountryStat> { it.count }
                .thenBy { if (it.bestLatencyMs > 0) it.bestLatencyMs else Int.MAX_VALUE }
                .thenBy { it.code }
        )
    }

    /** 예: "US 12 · JP 8 · DE 3 · SG 2" */
    fun countrySummary(list: List<ServerProbe>, maxCountries: Int = 4): String {
        val stats = countryStats(list)
        if (stats.isEmpty()) return "국가 정보 없음"
        return stats.take(maxCountries).joinToString(" · ") { "${it.code} ${it.count}" }
    }

    /** 예: "US · 45.1.1.1 · 45ms · 빠름 · 120Mbps" */
    fun probeLine(p: ServerProbe): String {
        val mbps = String.format(java.util.Locale.US, "%.0f", p.server.speedMbps)
        val latency = if (p.latencyMs > 0) "${p.latencyMs}ms" else "—"
        return "${countryLabel(p)} · ${p.server.ip} · $latency · ${OpenVpnProbe.speedGradeOf(p).label} · ${mbps}Mbps"
    }

    fun favoriteRow(p: ServerProbe): String = "★ " + probeLine(p)

    fun summary(list: List<ServerProbe>, favoriteIds: Set<String>): DashboardSummary {
        val stats = countryStats(list)
        val fastest = list.firstOrNull()
        return DashboardSummary(
            total = list.size,
            favoriteCount = list.count { it.server.id in favoriteIds },
            countryCount = stats.size,
            countries = stats,
            fastest = fastest
        )
    }
}
