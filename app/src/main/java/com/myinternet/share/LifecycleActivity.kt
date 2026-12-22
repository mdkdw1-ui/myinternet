package com.myinternet.share

import android.app.Activity
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * v1.41: androidx.lifecycle LifecycleOwner 를 수동으로 구동하는 Activity 기반 클래스.
 *
 * 기존 화면들은 테마·시스템 바·startActivityForResult 동작을 그대로 유지하기 위해
 * android.app.Activity 를 직접 상속하고 있었다. AppCompatActivity 로 바꾸면 테마 요구사항과
 * 화면 동작이 달라질 수 있으므로, Activity 동작은 그대로 두고 LifecycleRegistry 만 연결해
 * `lifecycleScope` · `repeatOnLifecycle` 을 쓸 수 있게 한다.
 *
 * 생명주기 이벤트 순서:
 *   onCreate → ON_CREATE, onStart → ON_START, onResume → ON_RESUME,
 *   onPause → ON_PAUSE, onStop → ON_STOP, onDestroy → ON_DESTROY
 *  → 화면이 STOPPED 가 되면 repeatOnLifecycle(STARTED) 폴링이 자동 취소되고,
 *    다시 STARTED 가 되면 재개된다. onDestroy 에서 lifecycleScope 전체가 취소된다.
 */
open class LifecycleActivity : Activity(), LifecycleOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    override fun onStart() {
        super.onStart()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    override fun onResume() {
        super.onResume()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onPause() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        super.onPause()
    }

    override fun onStop() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        super.onStop()
    }

    override fun onDestroy() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    /**
     * 화면이 살아 있고 STARTED 일 때만 메인 스레드에서 [block] 을 실행한다.
     * 백그라운드 상태에서 도착한 진행률·상태 문자열 갱신을 건너뛰어 불필요한 UI 작업을 막는다.
     */
    protected fun launchOnUiStarted(block: () -> Unit): Job = lifecycleScope.launch(Dispatchers.Main) {
        if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            block()
        }
    }

    /**
     * [delayMs] 뒤 한 번 메인 스레드에서 [block] 을 실행한다.
     * Activity 가 destroy 되면 lifecycleScope 와 함께 취소되므로 죽은 Activity 를 붙든 예약 작업이 남지 않는다.
     * (기존 Handler.postDelayed 의 안전한 대체)
     */
    protected fun launchUiDelayed(delayMs: Long, block: () -> Unit): Job = lifecycleScope.launch(Dispatchers.Main) {
        delay(delayMs)
        if (!isFinishing && !isDestroyed) block()
    }
}
