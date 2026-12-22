package com.myinternet.share

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * v1.41: Activity UI 쪽 수동 Thread/Handler 를 대신하는 생명주기·코루틴 유틸.
 *
 * 핵심 원칙
 *  - 화면이 보이는(STARTED) 동안만 UI 폴링을 돌리고, STOPPED 가 되면 자동으로 멈춘다.
 *  - CancellationException 은 절대 삼키지 않는다(취소를 일반 실패로 오인해 계속 돌지 않게).
 *  - VPN Service · 핫스팟 감시처럼 화면과 무관하게 지속돼야 하는 루프는 여기 쓰지 않는다
 *    (Service 자체 스레드/전용 CoroutineScope 유지).
 */
object UiCoroutines {
    /**
     * 주기 폴링 한 세션의 본문.
     *  · [tick] 이 일반 예외로 실패해도 다음 주기까지 계속 돈다.
     *  · [CancellationException] 은 절대 삼키지 않고 다시 던져 취소가 즉시 전파되게 한다.
     */
    suspend fun runPollingLoop(
        intervalMs: Long,
        initialDelayMs: Long = 0L,
        tick: suspend () -> Unit
    ) {
        if (initialDelayMs > 0L) delay(initialDelayMs)
        while (coroutineContext.isActive) {
            try {
                tick()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 일시적 예외로 폴링 전체가 죽지 않게 다음 주기로 넘긴다.
            }
            delay(intervalMs)
        }
    }
}

/**
 * lifecycleScope + repeatOnLifecycle(STARTED) 로 화면이 보일 때만 도는 폴링을 시작한다.
 *
 *  · STARTED 가 아닌 동안에는 블록이 시작되지 않거나 취소되어 delay 도 함께 멈춘다.
 *  · 화면이 돌아와 다시 STARTED 가 되면 [initialDelayMs] 뒤부터 새로 폴링한다.
 *  · Activity 가 destroy 되면 lifecycleScope 가 취소되어 누수 없이 끝난다.
 */
fun LifecycleOwner.launchStartedPolling(
    intervalMs: Long,
    initialDelayMs: Long = 0L,
    tick: suspend () -> Unit
): Job = lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        UiCoroutines.runPollingLoop(intervalMs, initialDelayMs, tick)
    }
}
