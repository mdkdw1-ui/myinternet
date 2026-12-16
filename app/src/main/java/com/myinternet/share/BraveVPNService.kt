package com.myinternet.share

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import hev.htproxy.TProxyService
import java.io.File
import java.net.Inet4Address
import kotlin.concurrent.thread

class BraveVPNService : VpnService() {
    private var pfd: ParcelFileDescriptor? = null
    private var localSocks: Socks5Server? = null
    private var tunBridge: TunFirewallBridge? = null
    private var started = false
    private var statsThread: Thread? = null
    /** 절전 방지: VPN 이 켜져 있는 동안 CPU·Wi-Fi 를 깨워 둔다. */
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    /** 기반 네트워크(Wi-Fi 등) 변경 감지. */
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    /** 지금 살아 있는 기반 망(VPN 이 아닌 Wi-Fi·모바일)들의 집합. */
    private var baseNets: MutableSet<Network> = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<Network, Boolean>()
    )
    private var netBaselineSet = false
    private var netWatchRegisteredAt = 0L
    private var pendingNetRecovery: Runnable? = null
    private var lastRecoveryAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    /** 다시 붙일 때 쓰는 마지막 접속 호스트(로컬 모드는 항상 127.0.0.1). */
    private var activeHost = "127.0.0.1"
    private val PREFS_NAME = "vpn_prefs"
    private val KEY_HOST = "last_host"
    private val KEY_MODE = "last_mode"

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            stopTunnel()
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == "update_notif") {
            if (running) {
                promoteForeground(currentActiveMode.ifEmpty { "udp" })
            }
            return START_STICKY
        }

        // 이전 세션/비정상 종료로 업스트림 설정이 남아 있으면 먼저 정리한다.
        UpstreamProxyManager.disableIfXrayStopped(this)
        lastError = ""

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = intent?.getStringExtra("mode") ?: prefs.getString(KEY_MODE, "udp") ?: "udp"
        promoteForeground(mode)

        var host = intent?.getStringExtra("host")
        if (mode == "local") {
            host = "127.0.0.1"
            prefs.edit().putString(KEY_MODE, "local").apply()
        } else {
            if (host.isNullOrBlank()) host = prefs.getString(KEY_HOST, null)
            if (host.isNullOrBlank()) {
                host = detectGatewayHost()
                if (host.isNullOrBlank()) {
                    lastError = "서버 호스트 IP를 찾을 수 없습니다."
                    stopTunnel()
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            prefs.edit().putString(KEY_HOST, host).putString(KEY_MODE, mode).apply()
        }

        if (FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)) {
            thread(isDaemon = true) { AdBlockFilterManager.load(this) }
        }

        startTunnel(host, mode)
        return START_STICKY
    }

    private fun promoteForeground(mode: String = currentActiveMode) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("vpn", "VPN 상태", NotificationManager.IMPORTANCE_LOW)
        )
        val flags = StringBuilder()
        if (FeatureFlags.isEnabled(this, FeatureFlags.DNS_ENABLED)) flags.append("DNS(DoH) ")
        if (FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)) flags.append("광고차단 ")
        if (FirewallManager.isEnabled(this)) flags.append("방화벽 ")
        // 업스트림은 내장 우회(XrayService) 하나뿐이다.
        if (XrayService.isCoreAlive()) flags.append("내장우회 ")
        if (directLocalActive) flags.append("직결 ")

        val title = if (mode == "local") "MyInternet 이 폰 보호 VPN" else "MyInternet VPN"
        val n = Notification.Builder(this, "vpn")
            .setContentTitle(title)
            .setContentText("활성: ${flags.toString().trim().ifEmpty { "기본" }}")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(2, n)
        }
    }

    private fun detectGatewayHost(): String? {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (r in lp.routes) {
                    val g = r.gateway
                    if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun startTunnel(host: String, mode: String) {
        stopTunnel()
        LocalDnsMap.reset()
        try {
            System.setProperty("java.io.tmpdir", filesDir.absolutePath)
            Class.forName("hev.htproxy.TProxyService")

            val builder = Builder()
                .setSession(if (mode == "local") "MyInternet-Guard" else "MyInternet")
                .setMtu(1420)
                .addAddress("198.18.0.1", 32)
                .addDnsServer("198.18.0.2")

            // 이 폰 보호 VPN + 내장 우회 직결 경로:
            //  방화벽·광고차단이 모두 꺼져 있으면 TunFirewallBridge·Socks5Server(자바 2단 복사)를
            //  건너뛰고 hev-socks5-tunnel 이 tun fd 를 직접 받아 127.0.0.1:10808(Xray socks-in)로 붙는다.
            //
            //  중요(2026-12-16 수정): 예전에는 'XrayService.isCoreAlive()' 일 때만 직결이라,
            //  프로필 전환으로 코어가 재시작되는 9초 사이에 터널을 다시 만들면 영영 '직결=false'
            //  (브리지·업스트림 없음 = 중국 직결)로 떨어져 모든 연결이 타임아웃했다.
            //  이제는 프로필이 있으면 코어 상태와 무관하게 항상 그는 10808 로 직결하고,
            //  코어가 꺼져 있으면 아래에서 자동으로 다시 켠다.
            val hasProfile = EmbeddedXrayManager.getActiveProfile(this) != null
            val filtering = FirewallManager.isEnabled(this) ||
                FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)
            val xrayDirect = mode == "local" && hasProfile && !filtering

            val useBridge = if (mode == "local") {
                !xrayDirect
            } else {
                FirewallManager.isEnabled(this) &&
                    FirewallManager.getMode(this) == FirewallManager.Mode.FOREGROUND_ONLY
            }

            if (mode == "local" && hasProfile && !XrayService.isCoreAlive() && !XrayService.starting) {
                AppLog.i("vpn", "내장 코어가 꺼져 있어 시작을 요청합니다")
                XrayService.requestRestart(this)
            }

            if (useBridge || mode == "local") {
                // 로컬 보호 모드(브리지·직결 모두)에서는 본 앱만 제외하고 나머지 앱이 터널을 탄다.
                // 직결에서도 내장 코어가 이 앱 프로세스 안에서 돌기 때문에, 이 앱을 VPN 예외로 두지 않으면
                // 코어의 서버 연결이 다시 터널로 들어가는 루프가 생긴다.
                builder.addDisallowedApplication(packageName)
            } else {
                // 핫스팟 클라이언트 정적 모드(항상 차단/허용)에서는 VpnService.Builder로 적용
                FirewallManager.applyToVpnBuilder(this, builder)
            }

            // 내장 우회 코어는 이 앱 프로세스 안에서 돌기 때문에, 위에서 이 앱을 VPN 예외로 두면
            // 코어의 서버 연결(및 로컬 SOCKS5)이 터널로 다시 들어가는 루프가 생기지 않는다.
            if (XrayService.isCoreAlive()) {
                AppLog.i("vpn", "내장 우회 루프 방지: 이 앱($packageName)을 VPN 예외로 유지")
            }

            // 사설 IP(10/172.16-31/192.168) 제외한 공인 IP만 VPN 라우팅
            for (i in 1..223) {
                if (i == 10 || i == 127) continue
                if (i == 172) {
                    for (j in 0..255) {
                        if (j in 16..31) continue
                        builder.addRoute("172.$j.0.0", 16)
                    }
                } else if (i == 192) {
                    for (j in 0..255) {
                        if (j == 168) continue
                        builder.addRoute("192.$j.0.0", 16)
                    }
                } else {
                    builder.addRoute("$i.0.0.0", 8)
                }
            }

            val fd = builder.establish() ?: run {
                lastError = "VPN 인터페이스 생성 실패 (권한 확인 필요)"
                AppLog.e("vpn", "establish 실패")
                stopSelf()
                return
            }
            pfd = fd
            // 터널이 살아 있는 동안 프로세스가 절전으로 재워지지 않게 CPU·Wi-Fi 를 잡아 둔다.
            acquireKeepAwake()

            var targetHost = host
            var targetPort = ServerService.PORT
            if (mode == "local") {
                if (xrayDirect) {
                    // 자바 SOCKS5 서버를 거치지 않고 내장 코어의 socks-in 으로 직접 연결한다.
                    targetHost = EmbeddedXrayManager.DEFAULT_SOCKS_HOST
                    targetPort = EmbeddedXrayManager.DEFAULT_SOCKS_PORT
                } else {
                    val ls = Socks5Server(0, "127.0.0.1")
                    ls.start()
                    localSocks = ls
                    localSocksInstance = ls
                    targetHost = "127.0.0.1"
                    targetPort = ls.boundPort
                }
            }

            val hevTunFd = if (useBridge) {
                val bridge = TunFirewallBridge(applicationContext, fd, useLocalDnsMap = (mode == "local"))
                bridge.start()
                tunBridge = bridge
                activeBridge = bridge
                bridge.hevFd
            } else {
                activeBridge = null
                fd.fd
            }

            val logFile = File(filesDir, "hev.log")
            val cfg = File(filesDir, "hev.yml")
            val udpMode = if (mode == "tcp") "tcp" else "udp"

            // mapdns는 원격 클라이언트 모드에서 ATYP=3 도메인 전달용으로 유지 (로컬 모드는 TunFirewallBridge LocalDnsMap이 직접 응답)
            val dnsLine = "    address: 198.18.0.2\n    port: 53\n    network: 100.64.0.0\n    netmask: 255.192.0.0\n    cache-size: 20000"

            // misc.read-write-timeout: hev 가 한 연결을 유휴 상태로 끊어버리는 시간(ms).
            //  기존 60초는 유튜브·메신저 장기 폴링이 잠깐 쉴 때도 끊겨 "잘 되다가 끊기는" 데 한몫했다
            //  → 300초(5분)로 늘려 실제로 죽은 연결만 정리되게 한다.
            cfg.writeText(
                """
                tunnel:
                  mtu: 1420
                  ipv4: 198.18.0.1
                socks5:
                  address: $targetHost
                  port: $targetPort
                  udp: '$udpMode'
                  pipeline: true
                mapdns:
                $dnsLine
                misc:
                  log-file: ${logFile.absolutePath}
                  log-level: warn
                  read-write-timeout: 300000
                """.trimIndent() + "\n"
            )

            val ok = synchronized(jniLock) {
                TProxyService.TProxyStartService(cfg.absolutePath, hevTunFd)
            }
            if (!ok) {
                lastError = "hev 터널 시작 실패"
                AppLog.e("vpn", "TProxyStartService 실패")
                stopTunnel()
                stopSelf()
                return
            }
            started = true
            running = true
            directLocalActive = xrayDirect
            currentActiveMode = mode
            activeHost = host
            lastError = ""
            // 상태 표시줄(알림)에 직결 여부를 반영한다.
            promoteForeground(mode)
            AppLog.i(
                "vpn",
                "터널 시작: host=$targetHost:$targetPort mode=$mode 직결=$xrayDirect mtu=1420 " +
                    "fw=${FirewallManager.summaryText(this)}"
            )
            startStats(host, mode)
            // 이후 Wi-Fi 가 끊겼다 다시 붙거나 다른 망으로 바뀌면 자동으로 다시 붙인다.
            registerNetworkWatch()
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            AppLog.e("vpn", "터널 시작 실패", t)
            stopTunnel()
            stopSelf()
        }
    }

    /**
     * 화면이 꺼지면 안드로이드가 VPN 프로세스를 절전(Doze·App Standby)으로 재우면서
     * hev 의 3초 통계 스레드가 1~2분씩 통째로 멈추고(2026-12-16 로그: 08:15:51 → 08:17:48 = 117초),
     * 깨어난 뒤 서버로 나가던 TCP 소켓이 이미 끊겨 "잘 되다가 끊기는" 현상이 생긴다.
     * VPN 이 켜져 있는 동안 CPU(PARTIAL_WAKE_LOCK)와 Wi-Fi(WifiLock)를 깨워 두고,
     * stopTunnel()/onDestroy() 에서 반드시 풀어준다.
     */
    @Suppress("DEPRECATION")
    private fun acquireKeepAwake() {
        if (wakeLock == null) {
            try {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyInternet:vpn")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (t: Throwable) {
                AppLog.e("vpn", "CPU wake lock 획득 실패: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        if (wifiLock == null) {
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val wifiMode = if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(wifiMode, "MyInternet:vpn")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (t: Throwable) {
                AppLog.e("vpn", "Wi-Fi lock 획득 실패: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        AppLog.i(
            "vpn",
            "절전 방지: CPU=${wakeLock?.isHeld == true} Wi-Fi=${wifiLock?.isHeld == true}"
        )
    }

    private fun releaseKeepAwake() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wakeLock = null
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wifiLock = null
    }

    /**
     * 기반 네트워크(Wi-Fi·모바일) 변경·재연결 감지.
     *  · VPN 이 켜져 있으면 ConnectivityManager 의 '기본 망'은 VPN 자신이라 쓸 수 없다.
     *    그래서 NET_CAPABILITY_NOT_VPN 조건으로 실제 기반 망만 골라 그 집합을 감시한다.
     *  · 최초 등록 직후의 콜백은 기준값으로만 삼키고, 3초 이내 연속 이벤트는 무시한다.
     *  · 진짜 망이 바뀌었을 때만 2.5초 더 기다렸다가 복구한다(호텔 Wi-Fi 재접속처럼 이벤트가 몰릴 때 한 번만).
     */
    private fun registerNetworkWatch() {
        unregisterNetworkWatch()
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                baseNets.add(network)
                if (!netBaselineSet) {
                    // 등록 직후의 현재 망은 '기준'으로만 기록하고 복구를 트리거하지 않는다.
                    netBaselineSet = true
                    return
                }
                if (SystemClock.elapsedRealtime() - netWatchRegisteredAt < 3000) return
                scheduleNetworkRecovery("기반 네트워크 등장(${describeNetwork(network)})")
            }

            override fun onLost(network: Network) {
                val had = baseNets.remove(network)
                if (SystemClock.elapsedRealtime() - netWatchRegisteredAt < 3000) return
                if (!had) return
                if (baseNets.isEmpty()) {
                    AppLog.i("vpn", "기반 네트워크가 모두 끊겼습니다(${describeNetwork(network)}) → 새 망이 올라오면 다시 붙입니다")
                    return
                }
                scheduleNetworkRecovery("기반 네트워크 끊김(${describeNetwork(network)})")
            }
        }
        netWatchRegisteredAt = SystemClock.elapsedRealtime()
        netBaselineSet = false
        baseNets.clear()
        try {
            cm.registerNetworkCallback(request, cb)
            netCallback = cb
            AppLog.i("vpn", "네트워크 감시 시작(기반 망 변경 시 자동 복구)")
        } catch (t: Throwable) {
            AppLog.e("vpn", "네트워크 감시 등록 실패", t)
        }
    }

    private fun describeNetwork(network: Network): String {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(network)
            when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "모바일"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "이더넷"
                else -> network.toString()
            }
        } catch (_: Throwable) {
            network.toString()
        }
    }

    private fun unregisterNetworkWatch() {
        pendingNetRecovery?.let { runnable ->
            try { mainHandler.removeCallbacks(runnable) } catch (_: Throwable) {}
        }
        pendingNetRecovery = null
        val cb = netCallback
        netCallback = null
        netBaselineSet = false
        baseNets.clear()
        if (cb != null) {
            try {
                (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {}
        }
    }

    private fun scheduleNetworkRecovery(reason: String) {
        if (!running) return
        pendingNetRecovery?.let { runnable ->
            try { mainHandler.removeCallbacks(runnable) } catch (_: Throwable) {}
        }
        val runnable = Runnable {
            pendingNetRecovery = null
            if (!running) return@Runnable
            if (baseNets.isEmpty()) {
                AppLog.i("vpn", "$reason → 쓸 수 있는 기반 망이 아직 없어 복구를 미릅니다")
                return@Runnable
            }
            recoverAfterNetworkChange(reason)
        }
        pendingNetRecovery = runnable
        mainHandler.postDelayed(runnable, 2500)
    }

    /**
     * 망이 바뀌면 서버로 나가던 TCP 소켓은 모두 죽은 상태다. 코어를 새로 띄워 새 소켓으로 다시 붙이고,
     * 코어를 쓸 수 없는 구성(프로필 없음)이면 터널을 다시 만든다. 30초 쿨다운으로 연쇄 재시작을 막는다.
     */
    private fun recoverAfterNetworkChange(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAt < 30_000) {
            AppLog.i("vpn", "$reason → 최근 복구 직후라 건너뜁니다")
            return
        }
        lastRecoveryAt = now
        val mode = currentActiveMode.ifEmpty { "local" }
        val host = activeHost.ifEmpty { "127.0.0.1" }
        AppLog.i("vpn", "$reason → 자동 복구(mode=$mode 직결=$directLocalActive)")
        // 로컬 모드는 hev 가 127.0.0.1:10808(내장 코어)에 붙어 있어 망이 바뀌어도 지역 소켓은 건재하다.
        // 그래서 코어만 새로 띄우면 된다. 핫스팟 클라이언트 모드는 hev 가 데이터 폰 주소로 직접 붙으므로
        // 터널을 다시 만들어 새 주소·새 망으로 붙여야 한다.
        if (mode == "local" && EmbeddedXrayManager.getActiveProfile(this) != null) {
            ServerService.serverInstance?.clearDnsCache()
            localSocks?.clearDnsCache()
            if (XrayService.restartCore(this)) {
                AppLog.i("vpn", "내장 코어를 새 소켓으로 다시 시작했습니다")
                return
            }
        }
        startTunnel(host, mode)
    }

    private fun startStats(host: String, mode: String) {
        statsThread = thread(isDaemon = true) {
            var coreMissCount = 0
            try {
                while (!Thread.currentThread().isInterrupted && running) {
                    val sleptAt = SystemClock.elapsedRealtime()
                    Thread.sleep(3000)
                    if (!running) break
                    // 3초 주기인데 더 크게 벌어졌다면 프로세스가 절전으로 멈췄다가 깨어난 것이다.
                    // 그동안 서버 쪽 소켓이 죽었을 수 있으므로 새 소켓으로 다시 붙인다.
                    val frozenMs = SystemClock.elapsedRealtime() - sleptAt
                    if (frozenMs > 15_000) {
                        AppLog.e("vpn", "절전으로 ${frozenMs / 1000}초 멈췄습니다(3초 주기) → 네트워크를 다시 붙입니다")
                        mainHandler.post {
                            if (running) scheduleNetworkRecovery("절전 정지 ${frozenMs / 1000}초")
                        }
                    }
                    val bridgeDead = tunBridge?.let { !it.isAlive() } ?: false
                    val socksDead = mode == "local" && (localSocks?.isHealthy() == false)
                    // 직결 모드는 내장 코어에 직접 붙기 때문에, 코어가 죽으면 새 연결이 모두 막힌다.
                    // 단 프로필 전환·재시작 중(transitioning/starting)은 정상 구간이므로 기다린다.
                    val coreDown = directLocalActive &&
                        !XrayService.isCoreAlive() &&
                        !XrayService.starting &&
                        !XrayService.transitioning
                    coreMissCount = if (coreDown) coreMissCount + 1 else 0

                    if (bridgeDead || socksDead) {
                        AppLog.e(
                            "vpn",
                            "터널 이상 감지 (bridgeDead=$bridgeDead socksDead=$socksDead) → 자동 복구 시도"
                        )
                        android.os.Handler(Looper.getMainLooper()).post {
                            if (running) startTunnel(host, mode)
                        }
                        break
                    }

                    if (coreMissCount == 2 || (coreMissCount > 2 && coreMissCount % 20 == 0)) {
                        AppLog.e("vpn", "내장 코어 응답 없음(coreMiss=$coreMissCount) → 코어 재시작 요청")
                        if (!XrayService.requestRestart(this@BraveVPNService)) {
                            lastError = "내장 코어를 다시 켜지 못했습니다. [로그]에서 xray.log를 확인하세요."
                        }
                    }

                    val s = getStatsSafe() ?: continue
                    if (s.size >= 4) AppLog.i("hev", "통계 tx=${s[1]}B rx=${s[3]}B")
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {}
        }
    }

    private fun stopTunnel() {
        unregisterNetworkWatch()
        releaseKeepAwake()
        statsThread?.interrupt()
        statsThread = null
        running = false
        directLocalActive = false
        currentActiveMode = ""
        if (started) {
            started = false
            synchronized(jniLock) {
                try { TProxyService.TProxyStopService() } catch (_: Throwable) {}
            }
            try { Thread.sleep(200) } catch (_: Exception) {}
        }
        try { tunBridge?.stop() } catch (_: Throwable) {}
        tunBridge = null
        activeBridge = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        try { localSocks?.stop() } catch (_: Throwable) {}
        localSocks = null
        localSocksInstance = null
        LocalDnsMap.reset()
    }

    override fun onRevoke() {
        stopTunnel()
        stopSelf()
    }

    override fun onDestroy() {
        stopTunnel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private val jniLock = Any()
        @Volatile var running = false
        @Volatile var currentActiveMode = ""
        @Volatile var lastError = ""
        @Volatile var localSocksInstance: Socks5Server? = null
        @Volatile var activeBridge: TunFirewallBridge? = null
        @Volatile private var instance: BraveVPNService? = null

        /** 이 폰 보호 VPN 이 브리지·자바 SOCKS5 없이 hev → 127.0.0.1:10808 로 직결 중인지. */
        @Volatile var directLocalActive = false

        /**
         * 내장 코어가 새로 살아났을 때 호출된다(XrayService.startCore 성공 직후).
         *  · 로컬 VPN 이 직결이면 그대로 둔다(hev 가 새 연결마다 10808 로 다시 붙는다).
         *  · 코어가 없을 때 시작되어 브리지로 떨어진 경우에는 직결 경로로 다시 붙인다.
         */
        fun recheckLocalAttachment(ctx: Context) {
            val svc = instance
            if (svc == null || !running) return
            val needsReattach = currentActiveMode == "local" && !directLocalActive &&
                !FirewallManager.isEnabled(ctx) &&
                !FeatureFlags.isEnabled(ctx, FeatureFlags.ADBLOCK_ENABLED) &&
                EmbeddedXrayManager.getActiveProfile(ctx) != null &&
                XrayService.isCoreAlive()
            if (!needsReattach) {
                try {
                    ctx.startService(Intent(ctx, BraveVPNService::class.java).setAction("update_notif"))
                } catch (_: Throwable) {}
                return
            }
            Handler(Looper.getMainLooper()).post {
                if (running && currentActiveMode == "local" && !directLocalActive && svc.activeHost.isNotEmpty()) {
                    AppLog.i("vpn", "내장 코어 준비됨 → 직결(tun→10808) 경로로 다시 붙입니다")
                    svc.startTunnel(svc.activeHost, "local")
                }
            }
        }

        fun getStatsSafe(): LongArray? {
            if (!running) return null
            return synchronized(jniLock) {
                if (!running) return@synchronized null
                try {
                    TProxyService.TProxyGetStats()
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }
}
