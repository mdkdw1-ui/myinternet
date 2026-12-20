package com.myinternet.share

/**
 * v1.35: 진단 로그 스로틀(안드로이드 의존 없는 순수 Kotlin).
 *
 * UDP 릴레이 send 실패처럼 짧은 시간에 수백 번 반복되는 오류를 같은 key 기준으로
 * [intervalMs] 에 한 번만 기록하게 한다. key 가 다르면 따로 센다.
 * 너무 많은 key 가 쌓이면 표를 비워 메모리가 무한정 늘지 않게 한다.
 */
class DiagLogThrottle(
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val maxKeys: Int = DEFAULT_MAX_KEYS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lastLoggedAt = HashMap<String, Long>()

    /**
     * 지금 key 를 기록해야 하면 true(그리고 시각을 갱신), 아직 [intervalMs] 가 지나지 않았으면 false.
     * 시계가 뒤로 간 경우(nowMs < 마지막 기록)에는 다시 기록한다.
     */
    @Synchronized
    fun shouldLog(key: String, nowMs: Long = clock()): Boolean {
        val last = lastLoggedAt[key]
        if (last != null && nowMs >= last && nowMs - last < intervalMs) return false
        if (lastLoggedAt.size >= maxKeys && !lastLoggedAt.containsKey(key)) {
            lastLoggedAt.clear()
        }
        lastLoggedAt[key] = nowMs
        return true
    }

    @Synchronized
    fun clear() {
        lastLoggedAt.clear()
    }

    @Synchronized
    fun size(): Int = lastLoggedAt.size

    companion object {
        /** 기본 스로틀 간격 15초. */
        const val DEFAULT_INTERVAL_MS = 15_000L
        const val DEFAULT_MAX_KEYS = 200
    }
}
