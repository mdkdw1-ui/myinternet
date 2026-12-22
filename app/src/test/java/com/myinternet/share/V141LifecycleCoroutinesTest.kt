package com.myinternet.share

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.41 단위 테스트: Coroutines + Lifecycle KTX 적용 (UI 생명주기 폴링·취소 안전성).
 *
 *  - Activity 의 수동 Thread / Handler 폴링을 lifecycleScope + repeatOnLifecycle(STARTED) +
 *    Dispatchers.IO 로 정리했고, 화면이 STOPPED 면 폴링이 자동 취소·재개된다.
 *  - CancellationException 은 절대 삼키지 않고 그대로 전파한다.
 *  - VPN Service · 핫스팟 서버처럼 화면이 닫혀도 지속돼야 하는 루프는 Activity 스코프와 분리해 유지한다.
 *  - 핵심 VPN 기능(v1.40 기반 망 선언·setMetered(false)·3초 감시 폴백·hev-socks5-tunnel)은 그대로다.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class V141LifecycleCoroutinesTest {

    private fun source(name: String): File? = listOf(
        File("src/main/java/com/myinternet/share/$name"),
        File("app/src/main/java/com/myinternet/share/$name")
    ).firstOrNull { it.isFile }

    private fun text(name: String): String = source(name)!!.readText()

    private fun codeLines(name: String): List<String> = text(name).lines().filterNot {
        val t = it.trimStart()
        t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }

    private fun buildGradle(): File? = listOf(
        File("build.gradle.kts"),
        File("app/build.gradle.kts")
    ).firstOrNull { it.isFile }

    // ── 1. 의존성·버전 ─────────────────────────────────────────────────────

    @Test
    fun coroutinesAndroidAndLifecycleRuntimeKtxAdded() {
        val src = buildGradle()!!.readText()
        assertTrue(
            "kotlinx-coroutines-android 1.8.1 의존성이 있어야 한다",
            src.contains("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
        )
        assertTrue(
            "lifecycle-runtime-ktx 2.8.0 의존성이 있어야 한다",
            src.contains("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
        )
    }

    @Test
    fun coroutinesTestDependencyAvailableForVirtualTimeTests() {
        val src = buildGradle()!!.readText()
        assertTrue(src.contains("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1"))
    }

    @Test
    fun versionIs141AndCode24() {
        val src = buildGradle()!!.readText()
        assertTrue(src.contains("versionCode = 24"))
        assertTrue(src.contains("versionName = \"1.41\""))
        val main = text("MainActivity.kt")
        assertFalse("옛 1.40 fallback 이 남아 있으면 안 된다", main.contains("?: \"1.40\""))
        assertTrue(main.contains("?: \"1.41\""))
        assertTrue(main.contains("\"1.41\""))
    }

    // ── 2. LifecycleActivity 브리지 ───────────────────────────────────────

    @Test
    fun lifecycleActivityBridgesAllLifecycleEventsToRegistry() {
        val f = source("LifecycleActivity.kt")
        assertNotNull("LifecycleActivity.kt 가 있어야 한다", f)
        val src = f!!.readText()
        assertTrue(src.contains("open class LifecycleActivity : Activity(), LifecycleOwner"))
        assertTrue(src.contains("private val lifecycleRegistry = LifecycleRegistry(this)"))
        assertTrue(src.contains("override val lifecycle: Lifecycle"))
        for (event in listOf("ON_CREATE", "ON_START", "ON_RESUME", "ON_PAUSE", "ON_STOP", "ON_DESTROY")) {
            assertTrue("$event 이벤트를 전파해야 한다", src.contains("Lifecycle.Event.$event"))
        }
        assertTrue("onCreate 에서 ON_CREATE 를 보내야 한다",
            Regex("override fun onCreate\\([^)]*\\)\\s*\\{[\\s\\S]*?ON_CREATE").containsMatchIn(src))
        assertTrue("onStop 에서 ON_STOP 을 보내야 한다",
            Regex("override fun onStop\\(\\)\\s*\\{[\\s\\S]*?ON_STOP").containsMatchIn(src))
        assertTrue("onDestroy 에서 ON_DESTROY 를 보내야 한다",
            Regex("override fun onDestroy\\(\\)\\s*\\{[\\s\\S]*?ON_DESTROY").containsMatchIn(src))
    }

    @Test
    fun lifecycleActivityProvidesStartedAndDelayedUiHelpers() {
        val src = text("LifecycleActivity.kt")
        assertTrue(src.contains("protected fun launchOnUiStarted("))
        assertTrue(src.contains("protected fun launchUiDelayed("))
        assertTrue("지연 UI 작업도 lifecycleScope 로 묶어 destroy 시 취소한다",
            src.contains("lifecycleScope.launch(Dispatchers.Main)"))
        assertTrue(src.contains("lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)"))
        assertTrue(src.contains("delay(delayMs)"))
    }

    @Test
    fun allUiActivitiesExtendLifecycleActivity() {
        for (name in listOf("MainActivity.kt", "FirewallActivity.kt", "SplitTunnelActivity.kt", "LogActivity.kt")) {
            val src = text(name)
            assertTrue("$name 은 LifecycleActivity 를 상속해야 한다",
                src.contains("class ${name.removeSuffix(".kt")} : LifecycleActivity()"))
        }
    }

    // ── 3. lifecycleScope + repeatOnLifecycle(STARTED) 폴링 ───────────────

    @Test
    fun uiCoroutinesUsesLifecycleScopeRepeatOnLifecycleStarted() {
        val src = text("UiCoroutines.kt")
        assertTrue(src.contains("lifecycleScope.launch"))
        assertTrue(src.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(src.contains("UiCoroutines.runPollingLoop(intervalMs, initialDelayMs, tick)"))
        assertFalse("GlobalScope 를 쓰면 안 된다", src.contains("GlobalScope"))
    }

    @Test
    fun uiCoroutinesRethrowsCancellationExceptionBeforeCatchingThrowable() {
        val src = text("UiCoroutines.kt")
        val cancelIdx = src.indexOf("catch (e: CancellationException)")
        val throwIdx = src.indexOf("throw e", cancelIdx)
        val throwableIdx = src.indexOf("catch (_: Throwable)", throwIdx)
        assertTrue("CancellationException catch 가 있어야 한다", cancelIdx >= 0)
        assertTrue("CancellationException 을 다시 던져야 한다", throwIdx > cancelIdx)
        assertTrue("일반 Throwable catch 는 CancellationException 뒤에 와야 한다",
            throwableIdx > throwIdx)
        assertTrue("delay 로 주기를 기다려야 한다", src.contains("delay(intervalMs)"))
    }

    @Test
    fun mainStatsUpdaterMovedToStartedPollingLoop() {
        val main = text("MainActivity.kt")
        assertTrue("1초 HUD 갱신은 launchStartedPolling 으로 돌아야 한다",
            main.contains("launchStartedPolling(intervalMs = 1000L, initialDelayMs = 800L)"))
        val idx = main.indexOf("private fun startStatsUpdater()")
        assertTrue(idx >= 0)
        val block = main.substring(idx, minOf(main.length, idx + 400))
        assertTrue(block.contains("refresh()"))
        assertTrue(block.contains("updateLiveMetrics()"))
        assertFalse("예전 uiHandler 재예약 폴링이 남으면 안 된다",
            block.contains("uiHandler.postDelayed"))
    }

    @Test
    fun uiActivitiesContainNoManualThreadOrHandlerPolling() {
        val forbidden = listOf(
            "runOnUiThread",
            "uiHandler",
            "Handler(Looper",
            "Thread {",
            "thread(isDaemon",
            "Thread.sleep"
        )
        for (name in listOf("MainActivity.kt", "FirewallActivity.kt", "SplitTunnelActivity.kt", "LogActivity.kt")) {
            val code = codeLines(name).joinToString("\n")
            for (bad in forbidden) {
                assertFalse("$name 에 수동 스레딩 '$bad' 이 남아 있으면 안 된다", code.contains(bad))
            }
        }
    }

    @Test
    fun mainActivityHasNoPostDelayedHandlerWork() {
        val code = codeLines("MainActivity.kt").joinToString("\n")
        assertFalse("Handler.postDelayed 가 남아 있으면 안 된다", code.contains("postDelayed"))
        assertFalse("removeCallbacks 가 남아 있으면 안 된다", code.contains("removeCallbacks"))
    }

    // ── 4. Activity 비동기 경로가 lifecycleScope + Dispatchers.IO 로 이동 ──

    @Test
    fun mainActivityBackgroundTasksUseLifecycleScopeAndDispatchersIo() {
        val main = text("MainActivity.kt")
        countAtLeast(main, "lifecycleScope.launch", 8)
        countAtLeast(main, "withContext(Dispatchers.IO)", 6)
        assertTrue(main.contains("withContext(Dispatchers.IO) { SelfDiagnostics.run(this@MainActivity) }"))
        assertTrue(main.contains("withContext(Dispatchers.IO) { SelfDiagnostics.autoFix(this@MainActivity, checks, this@MainActivity) }"))
        assertTrue("runAutoRepair 는 Thread.sleep 대신 delay(wait) 를 쓴다", main.contains("delay(wait)"))
        assertTrue(main.contains("withContext(Dispatchers.IO) { NetUtil.discoverServerHostDetailed(this@MainActivity) }"))
        assertTrue(main.contains("withContext(Dispatchers.IO) {\n                    SiteAccessChecker.check(url, SiteAccessChecker.DEFAULT_TIMEOUT_MS)"))
    }

    @Test
    fun latencyProbeAndTestsRunOnDispatchersIoWithCancellationRethrow() {
        val main = text("MainActivity.kt")
        assertTrue(main.contains("LatencyProbe.viaSocks(target.first, target.second, socketFactory = factory)"))
        val latencyIdx = main.indexOf("private fun maybeProbeLatency")
        val latencyBlock = main.substring(latencyIdx, main.indexOf("private fun scheduleVpnStart"))
        assertTrue(latencyBlock.contains("lifecycleScope.launch"))
        assertTrue(latencyBlock.contains("withContext(Dispatchers.IO)"))
        assertTrue(latencyBlock.contains("catch (e: CancellationException)"))
        assertTrue(latencyBlock.contains("LatencyMonitor.report(sample)"))
        val testIdx = main.indexOf("private fun runTest(")
        val testBlock = main.substring(testIdx, main.indexOf("private fun correctClientHost"))
        assertTrue(testBlock.contains("lifecycleScope.launch"))
        assertTrue(testBlock.contains("withContext(Dispatchers.IO)"))
        assertTrue(testBlock.contains("catch (e: CancellationException)"))
    }

    @Test
    fun tempOpenVpnWaitLoopsUseCoroutineDelayInsteadOfBlockingSleep() {
        val main = text("MainActivity.kt")
        val connectIdx = main.indexOf("private suspend fun connectTempServerAndWait")
        assertTrue("connectTempServerAndWait 가 suspend 함수여야 한다", connectIdx >= 0)
        val connectBlock = main.substring(connectIdx, main.indexOf("private suspend fun disconnectTempAndWait"))
        assertTrue(connectBlock.contains("withContext(Dispatchers.Main)"))
        assertTrue(connectBlock.contains("delay(120L)"))
        assertTrue(connectBlock.contains("coroutineContext.ensureActive()"))
        val disconnectIdx = main.indexOf("private suspend fun disconnectTempAndWait")
        val disconnectBlock = main.substring(disconnectIdx, main.indexOf("private fun onOpenVpnStateChanged"))
        assertTrue(disconnectBlock.contains("delay(120L)"))
        assertTrue(disconnectBlock.contains("catch (e: CancellationException)"))
        val autoIdx = main.indexOf("private fun startTempVpnAuto()")
        val autoBlock = main.substring(autoIdx, connectIdx)
        assertTrue(autoBlock.contains("lifecycleScope.launch"))
        assertTrue(autoBlock.contains("withContext(Dispatchers.IO)"))
        assertTrue("취소 시에도 CancellationException 을 삼키지 않고 다시 던져야 한다",
            autoBlock.contains("catch (e: CancellationException)") && autoBlock.contains("throw e"))
        assertTrue(autoBlock.contains("withContext(NonCancellable + Dispatchers.IO) { disconnectTempAndWait() }"))
    }

    @Test
    fun firewallAndSplitTunnelAndLogActivitiesUseLifecycleScopeIo() {
        val fw = text("FirewallActivity.kt")
        assertTrue(fw.contains("lifecycleScope.launch"))
        assertTrue(fw.contains("withContext(Dispatchers.IO)"))
        assertTrue(fw.contains("packageManager.getApplicationIcon(item.packageName)"))
        assertTrue(fw.contains("catch (e: CancellationException)"))

        val split = text("SplitTunnelActivity.kt")
        assertTrue(split.contains("lifecycleScope.launch"))
        assertTrue(split.contains("withContext(Dispatchers.IO)"))
        assertTrue(split.contains("SplitTunnelManager.installedApps(this@SplitTunnelActivity)"))

        val log = text("LogActivity.kt")
        assertTrue(log.contains("lifecycleScope.launch"))
        assertTrue(log.contains("withContext(Dispatchers.IO)"))
        assertTrue(log.contains("AppLog.readFile(this@LogActivity, \"app.log\")"))
        assertTrue(log.contains("catch (e: CancellationException)"))
    }

    @Test
    fun everyUiFileRethrowsCancellationException() {
        for (name in listOf("MainActivity.kt", "FirewallActivity.kt", "SplitTunnelActivity.kt", "LogActivity.kt")) {
            val src = text(name)
            assertTrue("$name 에 CancellationException 재던짐이 있어야 한다",
                src.contains("catch (e: CancellationException)") && src.contains("throw e"))
        }
    }

    // ── 5. VPN Service·핫스팟 감시 루프는 Activity 생명주기와 분리 유지 ────

    @Test
    fun persistentServicesDoNotUseActivityLifecycleScope() {
        for (name in listOf(
            "BraveVPNService.kt", "ServerService.kt", "XrayService.kt",
            "WireGuardService.kt", "TunFirewallBridge.kt", "Socks5Server.kt", "LocalHotspot.kt"
        )) {
            val src = text(name)
            assertFalse("$name 은 lifecycleScope 를 쓰면 안 된다(화면이 닫혀도 살아야 함)", src.contains("lifecycleScope"))
            assertFalse("$name 은 repeatOnLifecycle 을 쓰면 안 된다", src.contains("repeatOnLifecycle"))
            assertFalse("$name 은 LifecycleActivity 를 상속하면 안 된다", src.contains("LifecycleActivity"))
        }
    }

    @Test
    fun vpnServiceStatsWatchLoopStillRunsOnItsOwnThread() {
        val vpn = text("BraveVPNService.kt")
        assertTrue("3초 통계·감시 스레드는 그대로 유지한다", vpn.contains("statsThread = thread(isDaemon = true)"))
        assertTrue(vpn.contains("while (!Thread.currentThread().isInterrupted && running)"))
        assertTrue(vpn.contains("Thread.sleep(3000)"))
        assertTrue(vpn.contains("statsThread?.interrupt()"))
        assertTrue("기반 망 capabilities 폴백 감시도 stats 루프에서 계속 돌아야 한다",
            vpn.contains("checkUnderlyingCapabilityGuard()"))
    }

    @Test
    fun vpnCoreV140ContractsPreserved() {
        val vpn = text("BraveVPNService.kt")
        assertTrue(vpn.contains("ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null)"))
        assertTrue(vpn.contains("builder.setUnderlyingNetworks(arrayOf("))
        assertTrue(vpn.contains("builder.setMetered(false)"))
        assertTrue(vpn.contains("setUnderlyingNetworks(emptyArray())"))
        assertTrue(vpn.contains("TProxyStartService"))
        assertTrue(vpn.contains("TProxyStopService"))
        val tun = text("TunFirewallBridge.kt")
        assertTrue(tun.contains("fw-tun-up") && tun.contains("fw-tun-down"))
        val socks = text("Socks5Server.kt")
        assertTrue(socks.contains("DnsTcpFraming.DNS_PORT"))
    }

    // ── 6. 순수 코루틴 폴링 루프 동작 (가상 시간) ────────────────────────

    @Test
    fun pollingLoopRunsOnSchedule() = runTest {
        var ticks = 0
        val job = launch { UiCoroutines.runPollingLoop(intervalMs = 1000L) { ticks++ } }
        runCurrent()
        assertEquals(1, ticks)
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(2, ticks)
        advanceTimeBy(2000L)
        runCurrent()
        assertEquals(4, ticks)
        job.cancelAndJoin()
    }

    @Test
    fun pollingLoopContinuesAfterOrdinaryException() = runTest {
        var ticks = 0
        val job = launch {
            UiCoroutines.runPollingLoop(intervalMs = 500L) {
                ticks++
                if (ticks == 2) throw IllegalStateException("transient failure")
            }
        }
        runCurrent()
        advanceTimeBy(2000L)
        runCurrent()
        assertEquals("일반 예외가 나도 다음 주기까지 계속 돌아야 한다", 5, ticks)
        job.cancelAndJoin()
    }

    @Test
    fun pollingLoopRethrowsCancellationExceptionFromTick() = runTest {
        var ticks = 0
        val job = launch {
            UiCoroutines.runPollingLoop(intervalMs = 100L) {
                ticks++
                throw CancellationException("tick cancelled")
            }
        }
        runCurrent()
        job.join()
        assertTrue(job.isCancelled)
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals("CancellationException 은 삼키지 않고 루프를 끝내야 한다", 1, ticks)
    }

    @Test
    fun pollingLoopStopsPromptlyWhenCancelledDuringDelay() = runTest {
        var ticks = 0
        val job = launch { UiCoroutines.runPollingLoop(intervalMs = 1000L) { ticks++ } }
        runCurrent()
        assertEquals(1, ticks)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals("취소 뒤에는 폴링이 다시 돌면 안 된다", 1, ticks)
    }

    @Test
    fun pollingLoopHonorsInitialDelay() = runTest {
        var ticks = 0
        val job = launch {
            UiCoroutines.runPollingLoop(intervalMs = 1000L, initialDelayMs = 800L) { ticks++ }
        }
        runCurrent()
        assertEquals(0, ticks)
        advanceTimeBy(799L)
        runCurrent()
        assertEquals(0, ticks)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, ticks)
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(2, ticks)
        job.cancelAndJoin()
    }

    @Test
    fun pollingLoopSurvivesRepeatedFailuresAndKeepsInterval() = runTest {
        var ticks = 0
        val job = launch {
            UiCoroutines.runPollingLoop(intervalMs = 250L) {
                ticks++
                throw RuntimeException("always fail $ticks")
            }
        }
        runCurrent()
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(5, ticks)
        assertTrue(job.isActive)
        job.cancelAndJoin()
    }

    private fun countAtLeast(haystack: String, needle: String, count: Int) {
        var from = 0
        var found = 0
        while (true) {
            val idx = haystack.indexOf(needle, from)
            if (idx < 0) break
            found++
            from = idx + needle.length
        }
        assertTrue("'$needle' 이 최소 $count 회 있어야 한다 (실제 $found)", found >= count)
    }
}
