package com.myinternet.share

/**
 * v1.31: 실시간 트래픽 HUD 문구(순수 Kotlin).
 * 업/다운 속도 · 지연(핑) · 세션 시간 · 누적 전송량을 한 줄씩 만든다.
 */
object HudFormat {

    /** 예: "누적 ↓ 12.3 MB · ↑ 840 KB" */
    fun totalLine(rxBytes: Long, txBytes: Long): String {
        val rx = rxBytes.coerceAtLeast(0L)
        val tx = txBytes.coerceAtLeast(0L)
        return "누적 ↓ ${SpeedFormat.bytes(rx)} · ↑ ${SpeedFormat.bytes(tx)}"
    }

    /** 예: "세션 1분 15초 · 품질 좋음 · 전송량 정상" */
    fun sessionLine(uptimeMillis: Long, latencyMs: Int, extra: String = ""): String {
        val uptime = if (uptimeMillis > 0L) SpeedFormat.duration(uptimeMillis) else "—"
        val quality = SpeedFormat.qualityOf(latencyMs).label
        return buildString {
            append("세션 ").append(uptime)
            append(" · 품질 ").append(quality)
            if (extra.isNotEmpty()) append(" · ").append(extra)
        }
    }

    /** 알림용 짧은 요약: "↓ 1.5 MB/s  ↑ 200 KB/s  ·  45ms  ·  12.3 MB" */
    fun notificationLine(downRate: Long, upRate: Long, latencyMs: Int, rxBytes: Long, txBytes: Long): String {
        val total = SpeedFormat.bytes(rxBytes.coerceAtLeast(0L) + txBytes.coerceAtLeast(0L))
        return buildString {
            append("↓ ").append(SpeedFormat.rate(downRate))
            append("  ↑ ").append(SpeedFormat.rate(upRate))
            if (latencyMs > 0) append("  ·  ").append(SpeedFormat.latency(latencyMs))
            append("  ·  총 ").append(total)
        }
    }

    /** 속도 등급 색 없이 숫자만 한 줄: "빠름 3 · 보통 5 · 느림 2" */
    fun gradeBreakdown(list: List<ServerProbe>): String =
        TempCandidateFilter.summary(list)
}
