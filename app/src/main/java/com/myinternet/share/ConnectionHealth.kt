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
    fun reset(keepCooldown: Boolean = false) {
        health = LinkHealth.UNKNOWN
        consecutiveFailures = 0
        lastLatencyMs = 0
        lastSuccessAtMs = 0L
        if (!keepCooldown) lastRecoverAtMs = 0L
    }

    /** 프로브가 지연돼도 실제 수신(rx)이 흐르면 끊김이 아닌 회선 포화로 본다. */
    @Synchronized
    fun onTrafficAlive(nowMs: Long) {
        consecutiveFailures = 0
        health = LinkHealth.HEALTHY
        lastSuccessAtMs = nowMs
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

/**
 * v1.42: 자동 복구(터널 재생성·코어 재시작) 백오프 — 순수 Kotlin.
 *
 *  끊김이 계속되는데도 일정 간격으로 터널을 계속 부수고 다시 만들면 기존 소켓이 다 끊겨
 *  "자주 끊긴다"는 체감을 키우고 배터리도 낭비된다.
 *  복구 시도가 연속으로 실패하면(그 사이 헬스 프로브가 HEALTHY 가 되지 못하면) 대기 시간을
 *  0 → 5 → 15 → 30 → 60초(상한)로 늘리고, 정상이 확인되면 곧바로 처음(0)으로 되돌린다.
 */
class RecoveryBackoff(
    private val stepsMs: List<Long> = DEFAULT_STEPS_MS,
    private val healthyThreshold: Int = 2
) {
    @Volatile var attempts: Int = 0
        private set
    private var healthyStreak: Int = 0

    /** 복구를 예약할 때 호출. 이번 복구를 얼마나 늦출지(ms) 돌려주고 연속 시도 횟수를 올린다. */
    @Synchronized
    fun nextDelayMs(): Long {
        healthyStreak = 0
        val idx = attempts.coerceIn(0, stepsMs.lastIndex)
        if (attempts < stepsMs.size) attempts++
        return stepsMs[idx]
    }

    /** 연속 healthyThreshold 회 정상 확인 시에만 백오프를 0 으로 되돌린다. */
    @Synchronized
    fun onHealthy() {
        healthyStreak++
        if (healthyStreak >= healthyThreshold) {
            attempts = 0
        }
    }

    @Synchronized
    fun reset() {
        attempts = 0
        healthyStreak = 0
    }

    companion object {
        val DEFAULT_STEPS_MS: List<Long> = listOf(0L, 5_000L, 15_000L, 30_000L, 60_000L)
    }
}

/**
 * v1.42: 끊김 원인을 구분해 로그에 남기는 문구(순수 Kotlin).
 * AppLog 에서 "끊김 원인[" 로 찾으면 왜 끊겼는지 바로 가릴 수 있다.
 */
object DisconnectLog {
    const val NETWORK_CHANGE = "네트워크 변경"
    const val UNDERLYING_LOST = "기반 망 손실"
    const val TUNNEL_ENDED = "터널 종료"
    const val TUNNEL_STALL = "터널 멈춤"
    const val DNS_FAIL = "DNS 실패"
    const val SLEEP_FREEZE = "절전 정지"
    const val HEALTH_PROBE = "헬스 프로브 무응답"
    const val START_FAIL = "터널 시작 실패"
    const val REVOKED = "시스템 회수"

    fun cause(category: String, detail: String): String = "끊김 원인[$category] $detail"
}
