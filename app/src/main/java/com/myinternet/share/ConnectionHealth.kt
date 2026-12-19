package com.myinternet.share

/**
 * v1.31: 연결 끊김 감지 + 자동 재연결/다음 서버 페일오버 정책 — 순수 Kotlin.
 *
 * 참고한 오픈소스 패턴
 *  - Jigsaw-Code/Intra: IntraVpnService.State { NEW, WORKING, FAILING } —
 *    마지막 DNS 질의 성공/실패로 연결 상태를 판정하고, 망이 바뀌면
 *    setUnderlyingNetworks 로 기반 망을 다시 묶는다.
 *  - schwabe/ics-openvpn: 'Reconnect on network change' — 망 변경 시 끊기지 않고 다시 붙는다.
 *  - 2dust/v2rayNG · MatsuriDayo/nekoray: 연결이 실패하면 다음 후보/프록시로 넘어간다.
 *
 * 여기서는 "몇 번 연속 실패하면 끊김으로 보고, 쿨다운 안에서 한 번만 복구 요청" 을 계산한다.
 */
enum class LinkHealth(val label: String) {
    UNKNOWN("측정 전"),
    HEALTHY("정상"),
    DEGRADED("불안정"),
    FAILING("끊김 의심")
}

data class HealthDecision(
    val health: LinkHealth,
    val shouldRecover: Boolean,
    val reason: String,
    val consecutiveFailures: Int
)

class ConnectionHealthWatchdog(
    private val failThreshold: Int = 2,
    private val recoverCooldownMs: Long = 60_000L
) {
    @Volatile var health: LinkHealth = LinkHealth.UNKNOWN
        private set
    @Volatile var consecutiveFailures: Int = 0
        private set
    @Volatile var lastLatencyMs: Int = 0
        private set
    @Volatile var lastSuccessAtMs: Long = 0L
        private set
    @Volatile var lastRecoverAtMs: Long = 0L
        private set

    @Synchronized
    fun reset() {
        health = LinkHealth.UNKNOWN
        consecutiveFailures = 0
        lastLatencyMs = 0
        lastSuccessAtMs = 0L
        lastRecoverAtMs = 0L
    }

    /**
     * @param ok      지연 프로브가 성공했는가
     * @param latencyMs 성공 시 측정된 지연(ms), 실패 시 0 이하
     */
    @Synchronized
    fun onProbe(ok: Boolean, latencyMs: Int, nowMs: Long): HealthDecision {
        if (ok) {
            consecutiveFailures = 0
            health = LinkHealth.HEALTHY
            lastLatencyMs = latencyMs.coerceAtLeast(1)
            lastSuccessAtMs = nowMs
            return HealthDecision(health, false, "연결 정상 (${lastLatencyMs}ms)", 0)
        }
        consecutiveFailures++
        lastLatencyMs = 0
        return if (consecutiveFailures >= failThreshold) {
            health = LinkHealth.FAILING
            val canRecover = lastRecoverAtMs <= 0L || nowMs - lastRecoverAtMs >= recoverCooldownMs
            if (canRecover) {
                lastRecoverAtMs = nowMs
                HealthDecision(
                    health, true,
                    "연결 끊김 감지: 연속 ${consecutiveFailures}회 무응답 → 자동 재연결",
                    consecutiveFailures
                )
            } else {
                HealthDecision(
                    health, false,
                    "연결 불안정: 연속 ${consecutiveFailures}회 무응답 (복구 쿨다운 중)",
                    consecutiveFailures
                )
            }
        } else {
            health = LinkHealth.DEGRADED
            HealthDecision(
                health, false,
                "연결 불안정: ${consecutiveFailures}회 무응답",
                consecutiveFailures
            )
        }
    }
}

/** 임시 OpenVPN 이 예기치 않게 끊겼을 때 다음 서버로 넘어갈지 결정한다. */
data class FailoverDecision(
    val shouldFailover: Boolean,
    val nextAttempt: Int,
    val reason: String
)

object FailoverPolicy {
    const val DEFAULT_MAX_ATTEMPTS = 3
    const val DEFAULT_COOLDOWN_MS = 30_000L

    fun shouldFailover(
        wasConnected: Boolean,
        nowDisconnected: Boolean,
        userInitiated: Boolean,
        attempts: Int,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        nowMs: Long,
        lastAttemptAtMs: Long,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): FailoverDecision {
        if (!wasConnected) return FailoverDecision(false, attempts, "연결된 적 없음")
        if (!nowDisconnected) return FailoverDecision(false, attempts, "아직 끊긴 상태 아님")
        if (userInitiated) return FailoverDecision(false, attempts, "사용자가 직접 끊음")
        if (attempts >= maxAttempts) {
            return FailoverDecision(false, attempts, "자동 전환 최대 횟수(${maxAttempts}) 도달")
        }
        if (lastAttemptAtMs > 0L && nowMs - lastAttemptAtMs < cooldownMs) {
            return FailoverDecision(false, attempts, "자동 전환 쿨다운 중")
        }
        return FailoverDecision(true, attempts + 1, "끊김 감지 → 다음 빠른 서버로 자동 전환 (${attempts + 1}/$maxAttempts)")
    }
}

/** 연결 상태 배지 — 히어로/알림 표시용. */
object HealthText {
    fun badge(health: LinkHealth, autoReconnect: Boolean): String = when (health) {
        LinkHealth.UNKNOWN -> "헬스체크 대기"
        LinkHealth.HEALTHY -> "연결 정상"
        LinkHealth.DEGRADED -> "응답 지연"
        LinkHealth.FAILING -> if (autoReconnect) "자동 복구 중" else "끊김 의심"
    }
}
