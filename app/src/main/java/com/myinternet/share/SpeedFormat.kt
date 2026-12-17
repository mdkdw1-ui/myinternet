package com.myinternet.share

import java.util.Locale

/**
 * 화면·알림에 쓰는 숫자 표기. (v1.23)
 *
 * 안드로이드 API 를 쓰지 않는 순수 함수만 두어 JVM 단위 테스트로 검증한다.
 * 기존 화면은 `String.format("%.1fKB")` 를 1초마다 새로 만들며 단위가 붙어 있지 않아
 * "1234.0KB" 처럼 읽기 어려웠고, 지연시간 표기가 없었다.
 */
object SpeedFormat {
    private const val KB = 1024.0
    private const val MB = 1024.0 * 1024.0
    private const val GB = 1024.0 * 1024.0 * 1024.0

    /** 1536 -> "1.5 KB" */
    fun bytes(value: Long): String {
        val v = if (value < 0L) 0L else value
        return when {
            v < 1024L -> "$v B"
            v < 1024L * 1024L -> trim(v / KB) + " KB"
            v < 1024L * 1024L * 1024L -> trim(v / MB) + " MB"
            else -> trim(v / GB) + " GB"
        }
    }

    /** 초당 바이트 -> "1.5 MB/s" */
    fun rate(bytesPerSecond: Long): String = bytes(bytesPerSecond) + "/s"

    /** 지연시간(ms). 0 이하 = 아직 측정되지 않음. */
    fun latency(ms: Int): String = when {
        ms <= 0 -> "—"
        ms >= 10_000 -> "10s+"
        ms >= 1_000 -> trim(ms / 1000.0) + "s"
        else -> "${ms}ms"
    }

    /** 연결 유지 시간 표기: 75초 -> "1분 15초" */
    fun duration(millis: Long): String {
        val total = (if (millis < 0L) 0L else millis) / 1000L
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return when {
            h > 0L -> "${h}시간 ${m}분"
            m > 0L -> "${m}분 ${s}초"
            else -> "${s}초"
        }
    }

    /** 지연시간 품질 등급. 화면 색·알림 문구에 쓴다. */
    fun qualityOf(ms: Int): LatencyQuality = when {
        ms <= 0 -> LatencyQuality.UNKNOWN
        ms <= 80 -> LatencyQuality.EXCELLENT
        ms <= 150 -> LatencyQuality.GOOD
        ms <= 300 -> LatencyQuality.FAIR
        ms <= 700 -> LatencyQuality.POOR
        else -> LatencyQuality.BAD
    }

    private fun trim(d: Double): String {
        val text = if (d >= 100.0) {
            String.format(Locale.US, "%.0f", d)
        } else {
            String.format(Locale.US, "%.1f", d)
        }
        // "3.0" -> "3" (소수점이 의미 없을 때만)
        return if (text.endsWith(".0")) text.dropLast(2) else text
    }
}

enum class LatencyQuality(val label: String, val colorHex: String) {
    UNKNOWN("측정 전", "#90A4AE"),
    EXCELLENT("아주 좋음", "#1B5E20"),
    GOOD("좋음", "#2E7D32"),
    FAIR("보통", "#EF6C00"),
    POOR("느림", "#E65100"),
    BAD("매우 느림", "#C62828")
}
