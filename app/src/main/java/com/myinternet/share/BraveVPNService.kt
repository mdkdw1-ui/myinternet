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
import android.widget.Toast
import hev.htproxy.TProxyService
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicInteger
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
    /**
     * 터널 생성/정리 진입을 한 줄로 세운다. (v1.23)
     *  · 망 복구·코어 재시작·사용자 조작이 동시에 겹치면 같은 pfd·hev 핸들에 두 번
     *    TProxyStartService 가 들어가거나 이미 닫힌 fd 를 넘기는 일이 생긴다.
     */
    private val tunnelLock = Any()
    /** 상태 표시줄 알림에 쓰는 속도 계산용 마지막 샘플. */
    @Volatile private var lastStatsTx = 0L
    @Volatile private var lastStatsRx = 0L
    @Volatile private var lastStatsAt = 0L
    @Volatile private var lastDownRate = 0L
    @Volatile private var lastUpRate = 0L
    /** 포그라운드 전환에 성공했는가 — 실패하면 터널을 만들지 않고 정리한다. */
    @Volatile private var foregroundOk = false
    /** 연결된 지 시각(화면의 유지 시간 표시용). */
    @Volatile private var connectedAtElapsed = 0L
    /** v1.31: 연결 끊김 감지 워치독 (연속 무응답 시 자동 재연결). */
    private val healthWatchdog = ConnectionHealthWatchdog(failThreshold = 4, recoverCooldownMs = 60_000L)
    private val healthProbeInFlightEpoch = AtomicInteger(-1)
    @Volatile private var lastRxProgressAt = 0L
    @Volatile private var statsTick = 0
    /** v1.42: 자동 복구 백오프 — 연속 복구 실패 시 간격을 늘리고 정상 확인 시 초기화. */
    private val recoveryBackoff = RecoveryBackoff()
    /** v1.42: hev 통계 호출이 연속 실패한 횟수(stats 스레드 전용). */
    private var statsNullCount = 0
    /** v1.42: 절전 방지 잠금 재획득 로그 스로틀(60초). */
    private var lastKeepAwakeRetryLogAt = 0L
    /** v1.31: 터널 세대 번호 — 지연된 복구 Runnable 이 새 터널/종료 후 뒤늦게 실행되지 않게 막는다. */
    @Volatile private var tunnelEpoch = 0
    /** 다시 붙일 때 쓰는 마지막 접속 호스트(로컬 모드는 항상 127.0.0.1). */
    private var activeHost = "127.0.0.1"
    /** v1.32: 원격 클라이언트 모드에서 프로세스 기본 망으로 고정한 Wi-Fi 네트워크. */
    @Volatile private var boundWifiNetwork: Network? = null
    /** v1.40: 이번 터널에서 선언한 기반 망 방식(진단·폴백 판단용). */
    @Volatile private var underlyingMode: ClientNetworkPolicy.UnderlyingNetworksMode =
        ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT
    /** v1.40: Wi-Fi 기반 망 선언 뒤 VPN 이 인터넷 불가로 관찰돼 빈 배열로 폴백했는지. */
    @Volatile private var underlyingFallbackApplied = false
    /** v1.40: capabilities 확인 연속 '인터넷 불가' 횟수/stats 스레드에서만 접근. */
    private var capabilityBadChecks = 0
    /** v1.40: 정상 capabilities / 미과금 아님 진단 로그를 한 번만 남기기 위한 플래그. */
    @Volatile private var capabilityHealthyLogged = false
    @Volatile private var capabilityMeteredWarnLogged = false
    private val PREFS_NAME = "vpn_prefs"
    private val KEY_HOST = "last_host"
    private val KEY_MODE = "last_mode"

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannels()
    }

    private fun createChannels() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_VPN, "VPN 상태", NotificationManager.IMPORTANCE_LOW).apply {
                description = "연결 상태·실시간 속도·지연시간"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        } catch (_: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            AppLog.i("vpn", DisconnectLog.cause(DisconnectLog.TUNNEL_ENDED, "사용자 요청으로 VPN 종료"))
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

        // v1.35: 핫스팟 서버(ServerService·LocalHotspot)가 실행 중이면 원격 클라이언트(udp/tcp)는
        //   절대 시작하지 않는다. 같은 프로세스에서 서버 SOCKS5 와 클라이언트 VPN 이 함께 돌면
        //   bindProcessToNetwork(wifiNet) 이 서버 업스트림까지 Wi-Fi 로 묶어 ENETUNREACH 가 난다.
        //   로컬 보호 VPN(mode=local)은 핫스팟 서버와 독립이므로 그대로 허용한다.
        val blockDecision = ServerClientGuardPolicy.evaluateClientStart(
            mode, ServerService.running, LocalHotspot.isActive()
        )
        if (!blockDecision.allowed) {
            blockRemoteClientStart(mode, blockDecision)
            return START_NOT_STICKY
        }

        promoteForeground(mode)
        if (!foregroundOk) {
            // Android 12+ 백그라운드 제한 등으로 상태 표시줄을 못 잡으면, 터널을 만들지 않고 바로 정리한다.
            lastError = "상태 표시줄 알림을 띄울 수 없어 연결을 시작하지 못했습니다. 앱을 열어 다시 시도하세요."
            AppLog.e("vpn", lastError)
            stopTunnel()
            stopSelf()
            return START_NOT_STICKY
        }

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

    /**
     * v1.35: 서버 실행 중 원격 클라이언트 시작을 막고, 토스트·AppLog·lastError 로 안내한다.
     * 터널 락을 이미 잡은 곳(startTunnelLocked)에서도 부르지 않도록 락은 stopTunnel() 안에서만 잡는다.
     */
    private fun blockRemoteClientStart(mode: String, decision: ClientStartDecision) {
        val message = decision.message ?: ServerClientGuardPolicy.BLOCK_MESSAGE
        lastError = message
        AppLog.e("vpn", ServerClientGuardPolicy.clientBlockLog(mode, decision.blockedBy))
        mainHandler.post {
            try {
                Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {}
        }
        stopTunnel()
        try {
            // startForegroundService() 로 들어온 경우 5초 안에 startForeground() 를 부르지 않으면
            // 시스템이 앱을 죽일 수 있어(특히 삼성 기기), 잠깐 포그라운드를 잡았다가 즉시 내린다.
            promoteForeground(mode)
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Throwable) {}
        // promoteForeground 가 실패하며 lastError 를 덮어써도 차단 안내는 그대로 남긴다.
        lastError = message
        stopSelf()
    }

    private fun promoteForeground(mode: String = currentActiveMode) {
        val n = buildNotification(mode)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            foregroundOk = true
        } catch (t: Throwable) {
            // Android 12+ 백그라운드 FGS 제한에 걸리면 여기서 예외가 나고, 예전에는 그대로 앱이 죽었다.
            // 이제는 기록만 남기고 터널 시작 쪽에서 실패로 처리한다.
            foregroundOk = false
            lastError = "상태 표시줄 알림을 띄울 수 없습니다(${t.javaClass.simpleName})"
            AppLog.e("vpn", lastError, t)
        }
    }

    /** 상태 표시줄 알림: 연결 상태 + 실시간 속도 + 지연시간 + [연결 끄기]. */
    private fun buildNotification(mode: String): Notification {
        val flags = StringBuilder()
        if (FeatureFlags.isEnabled(this, FeatureFlags.DNS_ENABLED)) flags.append("DNS ")
        if (FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)) flags.append("광고차단 ")
        if (FirewallManager.isEnabled(this)) flags.append("방화벽 ")
        if (XrayService.isCoreAlive()) flags.append("내장우회 ")
        if (directLocalActive) flags.append("직결 ")

        val title = if (mode == "local") "MyInternet · 이 폰 보호 VPN" else "MyInternet VPN"
        val latency = LatencyMonitor.last
        val content = HudFormat.notificationLine(lastDownRate, lastUpRate, latency.ms, lastStatsRx, lastStatsTx)
        val healthBadge = HealthText.badge(healthWatchdog.health, ConnectionSettings.isAutoReconnect(this))
        val subText = "활성: ${flags.toString().trim().ifEmpty { "기본" }}" +
            if (running) " · $healthBadge" else ""

        val stopIntent = Intent(this, BraveVPNService::class.java).setAction("stop")
        val stopPending = PendingIntent.getService(
            this, 11, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPending = PendingIntent.getActivity(
            this, 12, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "연결 끄기",
            stopPending
        ).build()

        val builder = Notification.Builder(this, CHANNEL_VPN)
            .setContentTitle(title)
            .setContentText(content)
            .setSubText(subText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openPending)
            .addAction(stopAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    /** 통계 스레드에서 3초마다 알림 속도·지연을 갱신한다(깜박임 없이 조용히). */
    private fun refreshNotification() {
        if (!running) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(currentActiveMode.ifEmpty { "udp" }))
        } catch (_: Throwable) {
        }
    }

    /** 누적 바이트에서 초당 속도를 계산한다. */
    private fun updateRates(tx: Long, rx: Long) {
        val now = SystemClock.elapsedRealtime()
        if (lastStatsAt > 0L && now > lastStatsAt) {
            val deltaMs = now - lastStatsAt
            val downDelta = (rx - lastStatsRx).coerceAtLeast(0L)
            val upDelta = (tx - lastStatsTx).coerceAtLeast(0L)
            lastDownRate = downDelta * 1000L / deltaMs
            lastUpRate = upDelta * 1000L / deltaMs
            if (downDelta > 0L) lastRxProgressAt = now
        }
        lastStatsTx = tx
        lastStatsRx = rx
        lastStatsAt = now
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

    /**
     * 터널 생성 입구. 생성·정리가 엇갈리지 않도록 직렬화한다(v1.23).
     */
    private fun startTunnel(host: String, mode: String) {
        synchronized(tunnelLock) { startTunnelLocked(host, mode) }
    }

    private fun startTunnelLocked(host: String, mode: String) {
        stopTunnelLocked()
        LocalDnsMap.reset()
        // v1.35: 망 복구·재부착 등 onStartCommand 를 거치지 않는 경로에서도 서버 실행 중이면
        //   원격 클라이언트 터널을 만들지 않는다.
        val guard = ServerClientGuardPolicy.evaluateClientStart(
            mode, ServerService.running, LocalHotspot.isActive()
        )
        if (!guard.allowed) {
            lastError = guard.message ?: ServerClientGuardPolicy.BLOCK_MESSAGE
            AppLog.e("vpn", ServerClientGuardPolicy.clientBlockLog(mode, guard.blockedBy))
            mainHandler.post {
                try {
                    Toast.makeText(applicationContext, lastError, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {}
            }
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
            stopSelf()
            return
        }
        try {
            System.setProperty("java.io.tmpdir", filesDir.absolutePath)
            Class.forName("hev.htproxy.TProxyService")

            // v1.32: 원격 핫스팟 클라이언트(udp/tcp, host != 127.0.0.1)에서는 서버와 같은
            //   Wi-Fi 네트워크를 찾아 둔다. 핫스팟 Wi-Fi 는 인터넷 capability 가 없어
            //   Android 기본 망이 셀룰러로 잡히기 때문에, 이 Wi-Fi 로 프로세스 소켓을 묶지
            //   않으면 hev 네이티브 소켓과 LatencyProbe 가 10.x/192.168.x 서버에 닿지 못한다.
            val needWifiBind = ClientNetworkPolicy.shouldBindWifi(mode, host)
            val wifiNet = if (needWifiBind) NetUtil.findWifiNetwork(this, host) else null
            if (needWifiBind) {
                if (wifiNet != null) {
                    AppLog.i("vpn", "원격 클라이언트: 서버($host)와 같은 Wi-Fi 네트워크를 기반 망으로 고정합니다")
                } else {
                    AppLog.i("vpn", "원격 클라이언트: 서버($host)로 가는 Wi-Fi 를 찾지 못했습니다(기본 망 사용)")
                }
            }

            val builder = Builder()
                .setSession(if (mode == "local") "MyInternet-Guard" else "MyInternet")
                .setMtu(1420)
                .addAddress("198.18.0.1", 32)
            // v1.42: 원격 클라이언트는 로컬 기기 앱·앱의 명시적 네트워크 바인딩을 막지 않도록 allowBypass() 를 허용한다.
            //   기반 핫스팟 Wi-Fi 에는 인터넷이 없어 우회해도 인터넷으로 새지 않고, local(이 폰 보호 VPN)은
            //   광고차단·방화벽을 우회하지 못하도록 허용하지 않는다.
            if (ClientNetworkPolicy.shouldAllowBypass(mode)) {
                builder.allowBypass()
                AppLog.i("vpn", "원격 클라이언트: allowBypass 허용(로컬 기기·앱이 지정한 소켓은 VPN 밖으로 나갈 수 있음)")
            }
            // v1.38: 원격 클라이언트(mode != local)는 VPN DNS 로 공인 리졸버 1.1.1.1·8.8.8.8 을 쓴다.
            //   hev.yml 에서 mapdns 를 제거하면 hev 가 DNS UDP 53 패킷을 그대로 SOCKS5 UDP 로
            //   로컬 릴레이(127.0.0.1)에 넘기고, Socks5Server 가 TCP DNS-over-SOCKS5 로 포워딩한다.
            //   local(이 폰 보호 VPN)은 기존처럼 mapdns 가상 DNS(198.18.0.2)를 유지한다.
            val dnsServers = ClientNetworkPolicy.dnsServersForMode(mode)
            for (dns in dnsServers) {
                builder.addDnsServer(dns)
            }
            // v1.33 이 “핫스팟 Wi-Fi 를 기반 망으로 알리면 VPN 이 인터넷 불가로 판정된다”며 뺐던
            //   setUnderlyingNetworks(arrayOf(wifiNet)) 을 v1.40 에서 다시 넣는다(아래 참고).
            //   v1.33~v1.36 의 인터넷 차단은 기반 망 선언 때문이 아니라 그때 아직 고치지 못한
            //   DNS(mapdns)·QUIC/로컬 릴레이 문제 때문이었다(v1.38 DNS-over-TCP 후 정상화).
            //
            // v1.40: 원격 클라이언트(udp/tcp)의 기반 망 선언은 두 단계다.
            //   (1) 핫스팟 Wi-Fi(wifiNet)를 찾았으면 그 Wi-Fi 를 기반 망으로 선언(arrayOf(wifiNet)).
            //       Android 10~15 ConnectivityService.applyUnderlyingCapabilities 는 기반 망이 '있어야'
            //       그 망의 NET_CAPABILITY_NOT_METERED·TRANSPORT_WIFI 를 VPN capabilities 에 합쳐 준다.
            //       Play Store·DownloadManager 는 이 NOT_METERED(와 Wi-Fi 전송)를 보고 업데이트를 시작한다.
            //   (2) 빈 배열(emptyArray)만 선언하면 Android 가 "기반 망 없음 → 과금(metered)" 기본값을
            //       적용해 builder.setMetered(false) 가 무시된다(v1.39 가 그래서 효과가 없었다 —
            //       Play Store 는 여전히 '대기 중...').
            //   앱 VPN 은 requiresInternetValidation=false 라 VPN 의 VALIDATED/INTERNET 은 기반 망과
            //   무관하게 연결 직후 부여된다. 그래도 만약을 대비해 stats 스레드가 VPN capabilities 를
            //   확인해 INTERNET/VALIDATED 를 잃으면 빈 배열로 자동 폴백한다(checkUnderlyingCapabilityGuard).
            //   핫스팟 Wi-Fi 를 못 찾았을 때만 v1.37 처럼 emptyArray 로 상속을 끊는다.
            //   local(이 폰 보호 VPN)은 기존처럼 호출하지 않는다(기본 null → 실제 Wi-Fi/셀룰러를 따름).
            val underlyingPolicy = ClientNetworkPolicy.underlyingNetworksMode(mode, wifiNet != null)
            underlyingMode = underlyingPolicy
            underlyingFallbackApplied = false
            capabilityBadChecks = 0
            capabilityHealthyLogged = false
            capabilityMeteredWarnLogged = false
            if (underlyingPolicy != ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1
            ) {
                when (underlyingPolicy) {
                    ClientNetworkPolicy.UnderlyingNetworksMode.WIFI -> {
                        val wn = wifiNet
                        if (wn != null) {
                            builder.setUnderlyingNetworks(arrayOf(wn))
                            AppLog.i(
                                "vpn",
                                "원격 클라이언트: 기반 망을 핫스팟 Wi-Fi 로 선언(arrayOf(wifiNet)) — NOT_METERED·Wi-Fi 전송 상속으로 Play Store 업데이트 허용"
                            )
                        } else {
                            builder.setUnderlyingNetworks(emptyArray())
                        }
                    }
                    ClientNetworkPolicy.UnderlyingNetworksMode.EMPTY -> {
                        builder.setUnderlyingNetworks(emptyArray())
                        AppLog.i(
                            "vpn",
                            "원격 클라이언트: 모바일 데이터 없는 기기 대응 — 기반 망 독립(emptyArray)으로 설정해 자체 인터넷 검증 허용"
                        )
                    }
                    else -> {}
                }
            }
            // v1.39: 원격 클라이언트(udp/tcp) VPN 을 비과금(unmetered) 망으로 선언한다(v1.40 에서도 유지).
            //   targetSdk Q+ VpnConfig.isMetered 기본값이 true 라 setMetered(false) 를 호출해야
            //   agentCapabilities 에 NOT_METERED 가 들어가고, 그 위에 기반 Wi-Fi 의 NOT_METERED 가
            //   합산돼 VPN 이 비과금이 된다(둘 다 있어야 함).
            //   local(이 폰 보호 VPN)은 호출하지 않아 실제 기반 망(Wi-Fi/셀룰러)의 과금 상태를 따른다.
            if (ClientNetworkPolicy.shouldSetUnmetered(mode)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    builder.setMetered(false)
                    AppLog.i(
                        "vpn",
                        "원격 클라이언트: 비과금(unmetered) 망 선언(setMetered=false) — Play Store·DownloadManager 업데이트 대기 해소"
                    )
                }
            }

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
            val routingPlan: AppRoutingPlan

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
                // v1.31: 방화벽 + 분할 터널링(앱별 우회 제외/선택 앱만) 정책을 한 번에 적용한다.
                routingPlan = SplitTunnelManager.applyToVpnBuilder(this, builder, localOrBridge = true)
            } else {
                // 핫스팟 클라이언트 정적 모드(항상 차단/허용)에서는 VpnService.Builder로 적용
                // v1.31: 방화벽 + 분할 터널링을 합친 계획을 적용한다.
                routingPlan = SplitTunnelManager.applyToVpnBuilder(this, builder, localOrBridge = false)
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

            // v1.32: 원격 클라이언트 모드에서는 이 프로세스의 Java 소켓(LatencyProbe 등)과
            //   hev-socks5-tunnel 네이티브 소켓이 모두 서버가 있는 Wi-Fi 로 나가도록
            //   프로세스 기본 망을 고정한다. 로컬 모드·Wi-Fi 없음이면 기본 망(null)으로 원복.
            if (needWifiBind) {
                // v1.35: Wi-Fi 에 묶기 직전에 한 번 더 확인한다 — 그 사이 핫스팟 서버가 켜졌으면
                //   절대 bindProcessToNetwork(wifiNet) 을 하지 않고 터널을 정리한다.
                val lateGuard = ServerClientGuardPolicy.evaluateClientStart(
                    mode, ServerService.running, LocalHotspot.isActive()
                )
                if (!lateGuard.allowed) {
                    lastError = lateGuard.message ?: ServerClientGuardPolicy.BLOCK_MESSAGE
                    AppLog.e("vpn", ServerClientGuardPolicy.clientBlockLog(mode, lateGuard.blockedBy))
                    mainHandler.post {
                        try {
                            Toast.makeText(applicationContext, lastError, Toast.LENGTH_LONG).show()
                        } catch (_: Throwable) {}
                    }
                    stopTunnelLocked()
                    try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
                    stopSelf()
                    return
                }
                val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (wifiNet != null && cm != null) {
                    try {
                        cm.bindProcessToNetwork(wifiNet)
                        boundWifiNetwork = wifiNet
                        AppLog.i("vpn", "프로세스 기본 망을 Wi-Fi(${describeNetwork(wifiNet)})로 고정했습니다")
                    } catch (t: Throwable) {
                        AppLog.e("vpn", "Wi-Fi 네트워크 고정 실패", t)
                    }
                } else {
                    try { cm?.bindProcessToNetwork(null) } catch (_: Throwable) {}
                    boundWifiNetwork = null
                }
            } else {
                try {
                    (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                        ?.bindProcessToNetwork(null)
                } catch (_: Throwable) {}
                boundWifiNetwork = null
            }

            var targetHost = host
            var targetPort = ServerService.PORT
            if (mode != "local") {
                // v1.36: 원격 클라이언트는 hev -> 127.0.0.1 로컬 릴레이 -> 핫스팟 서버 경로로 간다.
                //  hev 네이티브 소켓은 bindProcessToNetwork(Wi-Fi) 로 묶이지 않아 기본 망(셀룰러)으로
                //  나가 10.x 서버에 닿지 못하는 경우가 있었다(서버 로그에 CONNECT/UDP 기록 없음, rx 정체).
                //  릴레이의 Java 소켓만 Wi-Fi 망에 묶으면 TCP·UDP 모두 서버로 확실히 나간다.
                val ls = Socks5Server(
                    0, "127.0.0.1",
                    relayUpstreamHost = host,
                    relayUpstreamPort = ServerService.PORT,
                    relayNetwork = wifiNet
                )
                ls.start()
                localSocks = ls
                localSocksInstance = ls
                targetHost = "127.0.0.1"
                targetPort = ls.boundPort
                AppLog.i("vpn", "로컬 릴레이 시작 127.0.0.1:${ls.boundPort} -> $host:${ServerService.PORT} wifi=${if (wifiNet != null) "bound" else "none"}")
            }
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
            // v1.38: 원격 클라이언트는 tcp 모드여도 로컬 릴레이(127.0.0.1)와 통신하므로 항상 'udp' 를 써서
            //   hev 가 Socks5Server 의 UDP_ASSOCIATE 경로(DNS-over-TCP 포워딩 포함)를 타게 한다.
            val udpMode = ClientNetworkPolicy.hevUdpMode(mode)

            // v1.38: mapdns 는 local 모드에서만 쓴다. 원격 클라이언트(mode != local)는 mapdns 블록을 제거해
            //   hev 가 DNS UDP 53 패킷을 mapdns 로 먹지 않고 SOCKS5 UDP 로 로컬 릴레이에 그대로 넘기게 한다.
            val useMapDns = ClientNetworkPolicy.useMapDns(mode)

            // misc.read-write-timeout: hev 가 한 연결을 유휴 상태로 끊어버리는 시간(ms).
            //  기존 60초는 유튜브·메신저 장기 폴링이 잠깐 쉴 때도 끊겨 "잘 되다가 끊기는" 데 한몫했다
            //  → 300초(5분)로 늘려 실제로 죽은 연결만 정리되게 한다.
            val cfgLines = mutableListOf(
                "tunnel:",
                "  mtu: 1420",
                "  ipv4: 198.18.0.1",
                "socks5:",
                "  address: $targetHost",
                "  port: $targetPort",
                "  udp: '$udpMode'",
                "  pipeline: true"
            )
            if (useMapDns) {
                val dnsLine = "    address: 198.18.0.2\n    port: 53\n    network: 100.64.0.0\n    netmask: 255.192.0.0\n    cache-size: 20000"
                cfgLines += "mapdns:"
                cfgLines += dnsLine
            }
            cfgLines += "misc:"
            cfgLines += "  log-file: ${logFile.absolutePath}"
            cfgLines += "  log-level: warn"
            cfgLines += "  read-write-timeout: 300000"
            cfg.writeText(cfgLines.joinToString("\n") + "\n")
            AppLog.i(
                "vpn",
                "DNS 설정(mode=$mode): servers=${dnsServers.joinToString(",")} mapdns=$useMapDns hev.udp=$udpMode"
            )

            val ok = synchronized(jniLock) {
                TProxyService.TProxyStartService(cfg.absolutePath, hevTunFd)
            }
            if (!ok) {
                lastError = "hev 터널 시작 실패"
                AppLog.e("vpn", DisconnectLog.cause(DisconnectLog.START_FAIL, "TProxyStartService 실패"))
                stopTunnel()
                stopSelf()
                return
            }
            started = true
            running = true
            tunnelEpoch++
            directLocalActive = xrayDirect
            currentActiveMode = mode
            activeHost = host
            activeHostText = if (mode == "local") "127.0.0.1" else host
            connectedAtElapsed = SystemClock.elapsedRealtime()
            lastStatsTx = 0L
            lastStatsRx = 0L
            lastStatsAt = 0L
            lastDownRate = 0L
            lastUpRate = 0L
            LatencyMonitor.reset()
            lastError = ""
            // 상태 표시줄(알림)에 직결 여부를 반영한다.
            promoteForeground(mode)
            if (!foregroundOk) {
                lastError = "상태 표시줄 알림을 띄울 수 없어 연결을 중단했습니다."
                AppLog.e("vpn", lastError)
                stopTunnel()
                stopSelf()
                return
            }
            AppLog.i(
                "vpn",
                "터널 시작: host=$targetHost:$targetPort mode=$mode 직결=$xrayDirect mtu=1420 " +
                    "wifi=${if (needWifiBind) (if (wifiNet != null) "bound" else "none") else "-"} " +
                    "fw=${FirewallManager.summaryText(this)} split=${routingPlan.summary()}"
            )
            startStats(host, mode)
            // 이후 Wi-Fi 가 끊겼다 다시 붙거나 다른 망으로 바뀌면 자동으로 다시 붙인다.
            registerNetworkWatch()
            // v1.31: 연결 끊김 감지를 위한 워치독 상태 초기화(첫 15초 뒤 첫 헬스 프로브).
            healthWatchdog.reset(keepCooldown = true)
            healthProbeInFlightEpoch.set(-1)
            lastRxProgressAt = 0L
            statsTick = 0
            health(LinkHealth.UNKNOWN)
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            AppLog.e("vpn", DisconnectLog.cause(DisconnectLog.START_FAIL, "터널 시작 실패"), t)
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
    private fun acquireKeepAwake(log: Boolean = true) {
        if (wakeLock == null) {
            try {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyInternet:vpn")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (t: Throwable) {
                if (log) AppLog.e("vpn", "CPU wake lock 획득 실패: ${t.javaClass.simpleName} ${t.message}")
            }
        } else if (wakeLock?.isHeld != true) {
            try { wakeLock?.acquire() } catch (t: Throwable) {
                if (log) AppLog.e("vpn", "CPU wake lock 재획득 실패: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        if (wifiLock == null) {
            wifiLock = createWifiLock(log)
        } else if (wifiLock?.isHeld != true) {
            try { wifiLock?.acquire() } catch (t: Throwable) {
                if (log) AppLog.e("vpn", "Wi-Fi lock 재획득 실패: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        if (log) {
            AppLog.i(
                "vpn",
                "절전 방지: CPU=${wakeLock?.isHeld == true} Wi-Fi=${wifiLock?.isHeld == true}"
            )
        }
    }

    /**
     * v1.42: Wi-Fi lock 생성. API 29+ 의 LOW_LATENCY 가 거부·무시되는 기기에서는 HIGH_PERF 로 폴백한다.
     */
    @Suppress("DEPRECATION")
    private fun createWifiLock(log: Boolean = true): WifiManager.WifiLock? {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MyInternet:vpn")
                l.setReferenceCounted(false)
                l.acquire()
                if (l.isHeld) return l
                try { l.release() } catch (_: Throwable) {}
            } catch (t: Throwable) {
                if (log) AppLog.e("vpn", "Wi-Fi lock LOW_LATENCY 획득 실패 → HIGH_PERF 폴백: ${t.javaClass.simpleName}")
            }
        }
        return try {
            val l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MyInternet:vpn")
            l.setReferenceCounted(false)
            l.acquire()
            l
        } catch (t: Throwable) {
            if (log) AppLog.e("vpn", "Wi-Fi lock 획득 실패: ${t.javaClass.simpleName} ${t.message}")
            null
        }
    }

    /** v1.42: 3초 통계 루프에서 wake lock 이 풀렸는지 확인해 다시 잡는다(절전·OEM 정책으로 풀리는 경우 대비). */
    private fun ensureKeepAwake() {
        if (wakeLock?.isHeld == true && wifiLock?.isHeld == true) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeepAwakeRetryLogAt >= 60_000L) {
            lastKeepAwakeRetryLogAt = now
            AppLog.i(
                "vpn",
                "절전 방지 잠금이 풀려 다시 잡습니다 (CPU=${wakeLock?.isHeld == true} Wi-Fi=${wifiLock?.isHeld == true})"
            )
        }
        acquireKeepAwake(log = false)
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
        val sb = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        if (ClientNetworkPolicy.isRemoteClientMode(currentActiveMode)) {
            // v1.32: 원격 클라이언트는 인터넷 capability 가 없는 핫스팟 Wi-Fi 에 붙으므로
            //   INTERNET 을 요구하지 않고 Wi-Fi 망 자체의 등장/소실만 감시한다.
            //   (셀룰러 등장/변경 때문에 불필요한 재연결이 돌지 않는 부수 효과도 있다)
            sb.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        } else {
            sb.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        val request = sb.build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                baseNets.add(network)
                val remote = ClientNetworkPolicy.isRemoteClientMode(currentActiveMode)
                if (remote) {
                    // v1.42: 원격 클라이언트는 '서버로 가는 핫스팟 Wi-Fi'가 실제로 바뀌었을 때만 다시 붙는다.
                    //   다른 Wi-Fi(집 Wi-Fi 등)가 같이 보이거나 늦게 등장해도 불필요하게 터널을 재생성하지 않는다.
                    //   또 시작 직후 3초 안에 Wi-Fi 가 등장한 경우도 놓치지 않는다(예전엔 3초 창에서 버려졌다).
                    val desired = NetUtil.findWifiNetwork(this@BraveVPNService, activeHost)
                    val changed = when {
                        desired == null -> false
                        boundWifiNetwork == null -> true
                        desired != boundWifiNetwork -> true
                        else -> false
                    }
                    if (!netBaselineSet) netBaselineSet = true
                    if (changed) {
                        lastRecoveryAt = 0L
                        scheduleNetworkRecovery(
                            if (boundWifiNetwork == null) {
                                "원격 클라이언트: Wi-Fi 등장(${describeNetwork(desired!!)})"
                            } else {
                                "원격 클라이언트: 기반 Wi-Fi 변경(${describeNetwork(desired!!)})"
                            }
                        )
                    }
                    return
                }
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
                val remote = ClientNetworkPolicy.isRemoteClientMode(currentActiveMode)
                if (remote) {
                    // v1.42: 서버로 가는 Wi-Fi(기반 망)가 끊겼을 때만 복구한다.
                    val bound = boundWifiNetwork
                    if (bound != null && bound != network) return
                    if (baseNets.isEmpty()) {
                        AppLog.i(
                            "vpn",
                            DisconnectLog.cause(
                                DisconnectLog.UNDERLYING_LOST,
                                "원격 클라이언트: 기반 Wi-Fi 가 끊겼습니다(${describeNetwork(network)}) → 새 Wi-Fi 가 올라오면 다시 붙입니다"
                            )
                        )
                        return
                    }
                    scheduleNetworkRecovery("원격 클라이언트: 기반 Wi-Fi 끊김(${describeNetwork(network)})")
                    return
                }
                if (baseNets.isEmpty()) {
                    AppLog.i(
                        "vpn",
                        DisconnectLog.cause(
                            DisconnectLog.UNDERLYING_LOST,
                            "기반 네트워크가 모두 끊겼습니다(${describeNetwork(network)}) → 새 망이 올라오면 다시 붙입니다"
                        )
                    )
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
            // 복구는 코어 재시작·터널 재생성(파일 쓰기·JNI·소켓)을 포함한다.
            // 예전에는 메인 스레드에서 돌려 화면이 멈출(ANR) 수 있었다 → 작업 스레드로 보낸다.
            thread(isDaemon = true, name = "vpn-recover") { recoverAfterNetworkChange(reason) }
        }
        pendingNetRecovery = runnable
        mainHandler.postDelayed(runnable, 2500)
    }

    /**
     * 망이 바뀌면 서버로 나가던 TCP 소켓은 모두 죽은 상태다. 코어를 새로 띄워 새 소켓으로 다시 붙이고,
     * 코어를 쓸 수 없는 구성(프로필 없음)이면 터널을 다시 만든다. 30초 쿨다운으로 연쇄 재시작을 막는다.
     */
    private fun recoverAfterNetworkChange(
        reason: String,
        category: String = DisconnectLog.NETWORK_CHANGE
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAt < 30_000) {
            AppLog.i("vpn", "$reason → 최근 복구 직후라 건너뜁니다")
            return
        }
        lastRecoveryAt = now
        val mode = currentActiveMode.ifEmpty { "local" }
        val host = activeHost.ifEmpty { "127.0.0.1" }
        val logLine = if (category == DisconnectLog.NETWORK_CHANGE) {
            DisconnectLog.cause(DisconnectLog.NETWORK_CHANGE, "$reason → 자동 복구(mode=$mode 직결=$directLocalActive)")
        } else {
            DisconnectLog.cause(category, "$reason → 자동 복구(mode=$mode 직결=$directLocalActive)")
        }
        AppLog.i("vpn", logLine)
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
                    statsTick++
                    // v1.40: Wi-Fi 기반 망 선언 후 VPN 이 INTERNET/VALIDATED 를 잃으면 빈 배열로 폴백한다.
                    try { checkUnderlyingCapabilityGuard() } catch (_: Throwable) {}
                    // v1.42: 절전·OEM 정책으로 풀린 wake lock 을 3초마다 확인해 다시 잡는다.
                    try { ensureKeepAwake() } catch (_: Throwable) {}
                    // 3초 주기인데 더 크게 벌어졌다면 프로세스가 절전으로 멈췄다가 깨어난 것이다.
                    // 그동안 서버 쪽 소켓이 죽었을 수 있으므로 새 소켓으로 다시 붙인다.
                    val frozenMs = SystemClock.elapsedRealtime() - sleptAt
                    if (frozenMs > 15_000) {
                        AppLog.e(
                            "vpn",
                            DisconnectLog.cause(
                                DisconnectLog.SLEEP_FREEZE,
                                "절전으로 ${frozenMs / 1000}초 멈췄습니다(3초 주기) → 네트워크를 다시 붙입니다"
                            )
                        )
                        mainHandler.post {
                            if (running) scheduleNetworkRecovery("절전 정지 ${frozenMs / 1000}초")
                        }
                    }
                    // v1.42: hev 네이티브 터널 스레드가 살아 있는지(TProxyIsRunning) 직접 확인한다.
                    //   통계·헬스 프로브는 릴레이·코어 쪽만 보기 때문에 hev 가 죽어도 '정상'으로 보일 수 있었다.
                    val nativeDead = started && !isNativeHevRunning()
                    val bridgeDead = tunBridge?.let { !it.isAlive() } ?: false
                    val socksDead = localSocks != null && (localSocks?.isHealthy() == false)
                    // 직결 모드는 내장 코어에 직접 붙기 때문에, 코어가 죽으면 새 연결이 모두 막힌다.
                    // 단 프로필 전환·재시작 중(transitioning/starting)은 정상 구간이므로 기다린다.
                    val coreDown = directLocalActive &&
                        !XrayService.isCoreAlive() &&
                        !XrayService.starting &&
                        !XrayService.transitioning
                    coreMissCount = if (coreDown) coreMissCount + 1 else 0

                    if (bridgeDead || socksDead || nativeDead) {
                        val why = when {
                            nativeDead -> "hev 네이티브 터널 종료(TProxyIsRunning=false)"
                            bridgeDead -> "브리지 스레드 종료"
                            else -> "릴레이 서버 종료"
                        }
                        AppLog.e(
                            "vpn",
                            "터널 이상 감지 ($why, bridgeDead=$bridgeDead socksDead=$socksDead) → 자동 복구 예약"
                        )
                        scheduleTunnelRebuild(why)
                        break
                    }

                    if (coreMissCount == 2 || (coreMissCount > 2 && coreMissCount % 20 == 0)) {
                        AppLog.e("vpn", "내장 코어 응답 없음(coreMiss=$coreMissCount) → 코어 재시작 요청")
                        if (!XrayService.requestRestart(this@BraveVPNService)) {
                            lastError = "내장 코어를 다시 켜지 못했습니다. [로그]에서 xray.log를 확인하세요."
                        }
                    }

                    val s = getStatsSafe()
                    if (s == null) {
                        // v1.42: hev 통계 호출이 연속으로 실패하면 네이티브 터널이 멈췄다고 보고 재생성한다.
                        statsNullCount++
                        if (statsNullCount >= 3) {
                            AppLog.e("vpn", "hev 통계 응답 없음 ${statsNullCount}회 연속 → 자동 복구 예약")
                            scheduleTunnelRebuild("hev 통계 응답 없음 ${statsNullCount}회 연속")
                            break
                        }
                        continue
                    }
                    statsNullCount = 0
                    if (s.size >= 4) {
                        updateRates(s[1], s[3])
                        // 알림의 속도·지연시간을 함께 갱신한다(3초 주기).
                        refreshNotification()
                        AppLog.i("hev", "통계 tx=${s[1]}B rx=${s[3]}B")
                    }

                    // v1.31: 15초(3초×5틱)마다 실제 SOCKS 경로로 지연 헬스 프로브를 돌린다.
                    //   연속 2회 무응답이면 '끊김 의심' → 자동 재연결(코어 재시작 또는 터널 재생성).
                    //   프로브는 별도 스레드에서 돌려 통계·알림 갱신을 막지 않는다.
                    val probeEpoch = tunnelEpoch
                    if (statsTick % 5 == 0 && healthProbeInFlightEpoch.compareAndSet(-1, probeEpoch)) {
                        thread(isDaemon = true, name = "vpn-health") healthLoop@{
                            try {
                                if (!running || probeEpoch != tunnelEpoch) return@healthLoop
                                val target = healthProbeTarget(host, mode)
                                // v1.32: 원격 클라이언트면 항상 서버와 같은 Wi-Fi 로 프로브한다.
                                val probeFactory = if (ClientNetworkPolicy.shouldBindWifi(mode, target.first)) {
                                    NetUtil.findWifiSocketFactory(this@BraveVPNService, target.first)
                                } else null
                                val probeTimeout = if (mode == "local") {
                                    HEALTH_PROBE_TIMEOUT_MS
                                } else {
                                    REMOTE_HEALTH_PROBE_TIMEOUT_MS
                                }
                                val sample = LatencyProbe.viaSocks(
                                    target.first, target.second,
                                    timeoutMs = probeTimeout,
                                    socketFactory = probeFactory
                                )
                                if (!running || probeEpoch != tunnelEpoch) return@healthLoop
                                val now = SystemClock.elapsedRealtime()
                                val rxAlive = lastRxProgressAt > 0L && (now - lastRxProgressAt) <= RX_ACTIVE_GRACE_MS
                                if (sample.ms <= 0 && rxAlive) {
                                    healthWatchdog.onTrafficAlive(now)
                                    health(LinkHealth.HEALTHY)
                                    AppLog.i(
                                        "vpn",
                                        "헬스 프로브 지연(${target.first}:${target.second}) ${sample.detail} " +
                                            "이나 수신(rx) 활성 중 → 재연결 보류"
                                    )
                                    return@healthLoop
                                }
                                val decision = healthWatchdog.onProbe(sample.ms > 0, sample.ms, now)
                                health(decision.health)
                                if (sample.ms > 0) {
                                    LatencyMonitor.report(sample)
                                    // v1.42: 정상 확인(연속 기준 충족 시) → 자동 복구 백오프를 처음으로 되돌린다.
                                    recoveryBackoff.onHealthy()
                                }
                                if (decision.consecutiveFailures > 0) {
                                    AppLog.i(
                                        "vpn",
                                        "헬스 프로브 실패(${target.first}:${target.second}) ${sample.detail} " +
                                            "→ ${decision.health.label} (연속 ${decision.consecutiveFailures}회)"
                                    )
                                }
                                if (decision.shouldRecover) {
                                    if (ConnectionSettings.isAutoReconnect(this@BraveVPNService)) {
                                        AppLog.e("vpn", DisconnectLog.cause(DisconnectLog.HEALTH_PROBE, decision.reason))
                                        mainHandler.post {
                                            if (running && probeEpoch == tunnelEpoch) {
                                                scheduleHealthRecovery(decision.reason)
                                            }
                                        }
                                    } else {
                                        AppLog.i("vpn", "끊김 의심이지만 자동 재연결 설정이 꺼져 있어 기다립니다")
                                    }
                                }
                            } catch (t: Throwable) {
                                AppLog.e("vpn", "헬스 프로브 예외", t)
                            } finally {
                                healthProbeInFlightEpoch.compareAndSet(probeEpoch, -1)
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {}
        }
    }

    /**
     * v1.40: VPN capabilities 관찰(ConnectivityManager).
     * 이 앱은 VPN 예외(addDisallowedApplication(packageName))라 프로세스 기본 망에는 VPN 이 없지만,
     * allNetworks 를 돌면 TRANSPORT_VPN 인 네트워크(우리 VPN)가 보인다.
     */
    private fun observeVpnCapabilities(): ClientNetworkPolicy.VpnCapabilitySnapshot? {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                return ClientNetworkPolicy.VpnCapabilitySnapshot(
                    hasVpn = true,
                    hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    wifiTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                )
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v1.40: Wi-Fi 기반 망을 선언한 VPN 이 실제로 인터넷 가능(INTERNET+VALIDATED) 상태인지 확인한다.
     *  - 정상이면 한 번 로그를 남기고, NOT_METERED 가 없으면(핫스팟 Wi-Fi 자체가 과금으로 표시 등) 진단 로그만 남긴다.
     *  - INTERNET 또는 VALIDATED 가 연속 2회(유예 5초 후) 관찰되지 않으면 setUnderlyingNetworks(emptyArray()) 로 폴백해
     *    v1.37~v1.39 방식(터널 독립)으로 되돌려 크롬·일반 앱 인터넷을 보호한다.
     */
    private fun checkUnderlyingCapabilityGuard() {
        if (!running) return
        if (underlyingMode != ClientNetworkPolicy.UnderlyingNetworksMode.WIFI) return
        if (underlyingFallbackApplied) return
        if (!ClientNetworkPolicy.shouldEvaluateCapabilityGuard(SystemClock.elapsedRealtime(), connectedAtElapsed)) return
        val snap = observeVpnCapabilities() ?: return
        if (!snap.hasVpn) return
        if (ClientNetworkPolicy.isVpnInternetHealthy(snap)) {
            capabilityBadChecks = 0
            if (!capabilityHealthyLogged) {
                capabilityHealthyLogged = true
                AppLog.i(
                    "vpn",
                    "VPN capabilities 정상(${ClientNetworkPolicy.capabilitySummary(snap)}) — " +
                        if (ClientNetworkPolicy.isPlayStoreReady(snap)) "비과금·인터넷 가능: Play Store 업데이트 가능 상태"
                        else "인터넷 가능(진단: NOT_METERED 없음 — 기반 Wi-Fi 가 과금으로 표시될 수 있음)"
                )
            }
            if (!snap.notMetered && !capabilityMeteredWarnLogged) {
                capabilityMeteredWarnLogged = true
                AppLog.i(
                    "vpn",
                    "진단: VPN 에 NET_CAPABILITY_NOT_METERED 가 없습니다(${ClientNetworkPolicy.capabilitySummary(snap)}) — " +
                        "Play Store 가 Wi-Fi(비과금) 연결을 기다릴 수 있습니다"
                )
            }
            return
        }
        capabilityBadChecks++
        val decision = ClientNetworkPolicy.capabilityFallback(underlyingMode, snap, capabilityBadChecks)
        if (decision == ClientNetworkPolicy.CapabilityFallback.EMPTY_UNDERLYING) {
            try {
                val ok = setUnderlyingNetworks(emptyArray())
                underlyingFallbackApplied = true
                underlyingMode = ClientNetworkPolicy.UnderlyingNetworksMode.EMPTY
                AppLog.e(
                    "vpn",
                    "기반 망 Wi-Fi 선언 후 VPN 이 인터넷 가능으로 확인되지 않아(${ClientNetworkPolicy.capabilitySummary(snap)}) " +
                        "빈 배열로 폴백합니다(ok=$ok) — 크롬·일반 인터넷 보호"
                )
            } catch (t: Throwable) {
                AppLog.e("vpn", "기반 망 빈 배열 폴백 실패", t)
            }
        }
    }

    /** 헬스 프로브가 거쳐 갈 SOCKS5 주소: 지금 실제 경로. */
    private fun healthProbeTarget(host: String, mode: String): Pair<String, Int> {
        // v1.36: 로컬·원격 모두 실제 경로인 로컬 릴레이(127.0.0.1)를 거쳐 프로브한다.
        val ls = localSocks
        if (ls != null && ls.isHealthy() && ls.boundPort > 0) return "127.0.0.1" to ls.boundPort
        if (mode == "local") {
            return EmbeddedXrayManager.DEFAULT_SOCKS_HOST to EmbeddedXrayManager.DEFAULT_SOCKS_PORT
        }
        return host to ServerService.PORT
    }

    /**
     * v1.42: hev 네이티브 터널 스레드가 살아 있는지(JNI TProxyIsRunning).
     *  예외가 나면 판단을 보류(true)해 잘못된 재생성 루프를 막는다.
     */
    private fun isNativeHevRunning(): Boolean = try {
        TProxyService.TProxyIsRunning()
    } catch (_: Throwable) {
        true
    }

    /**
     * v1.42: 터널 재생성을 백오프와 함께 예약한다.
     *  연속 복구 실패 시 0 → 5 → 15 → 30 → 60초로 간격을 늘려 잦은 재생성(소켓 끊김·배터리 소모)을 막는다.
     *  헬스 프로브가 정상이 되면 [recoveryBackoff] 가 초기화된다.
     */
    private fun scheduleTunnelRebuild(reason: String) {
        if (!running) return
        val epoch = tunnelEpoch
        val delay = recoveryBackoff.nextDelayMs().coerceAtLeast(500L)
        AppLog.e("vpn", DisconnectLog.cause(DisconnectLog.TUNNEL_STALL, "$reason → ${delay}ms 뒤 터널 재생성"))
        mainHandler.postDelayed({
            if (!running || epoch != tunnelEpoch) return@postDelayed
            val host = activeHost.ifEmpty { "127.0.0.1" }
            val mode = currentActiveMode.ifEmpty { "local" }
            // 터널 재생성은 블로킹 작업(establish·JNI·파일) — 메인 스레드 대신 작업 스레드에서.
            thread(isDaemon = true, name = "vpn-rebuild") {
                if (running && epoch == tunnelEpoch) startTunnel(host, mode)
            }
        }, delay)
    }

    /** 워치독이 끊김을 감지했을 때: 기반 망 집합과 무관하게 작업 스레드에서 복구한다. */
    private fun scheduleHealthRecovery(reason: String) {
        if (!running) return
        val epoch = tunnelEpoch
        // v1.42: 연속 복구 실패 시 간격을 늘린다(첫 복구는 기존처럼 1.2초 뒤).
        val delay = recoveryBackoff.nextDelayMs().coerceAtLeast(1200L)
        mainHandler.postDelayed({
            if (!running || epoch != tunnelEpoch) return@postDelayed
            thread(isDaemon = true, name = "vpn-health-recover") {
                if (running && epoch == tunnelEpoch) recoverAfterNetworkChange(reason, DisconnectLog.HEALTH_PROBE)
            }
        }, delay)
    }

    /**
     * v1.30: 종료도 시작과 같은 lock 으로 직렬화한다.
     * onRevoke/onDestroy(메인 스레드)와 망 복구·재부착 스레드가 동시에 들어오면
     * startTunnelLocked 도중 stop 이 끼어들어 새 터널을 바로 내리는 경쟁을 막는다.
     */
    private fun stopTunnel() {
        synchronized(tunnelLock) { stopTunnelLocked() }
        // v1.42: 진짜 종료일 때만 복구 백오프를 초기화한다(startTunnelLocked 안의 stopTunnelLocked 는 건드리지 않음).
        recoveryBackoff.reset()
        healthWatchdog.reset(keepCooldown = false)
    }

    private fun stopTunnelLocked() {
        unregisterNetworkWatch()
        releaseKeepAwake()
        // v1.32: 원격 클라이언트에서 고정한 프로세스 기본 망을 원래대로 되돌린다.
        try {
            (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                ?.bindProcessToNetwork(null)
        } catch (_: Throwable) {}
        boundWifiNetwork = null
        underlyingMode = ClientNetworkPolicy.UnderlyingNetworksMode.DEFAULT
        underlyingFallbackApplied = false
        capabilityBadChecks = 0
        capabilityHealthyLogged = false
        capabilityMeteredWarnLogged = false
        statsThread?.interrupt()
        statsThread = null
        running = false
        tunnelEpoch++
        directLocalActive = false
        currentActiveMode = ""
        activeHostText = ""
        connectedAtElapsed = 0L
        lastDownRate = 0L
        lastUpRate = 0L
        lastStatsAt = 0L
        lastStatsTx = 0L
        lastStatsRx = 0L
        healthProbeInFlightEpoch.set(-1)
        lastRxProgressAt = 0L
        statsTick = 0
        statsNullCount = 0
        healthWatchdog.reset(keepCooldown = true)
        health(LinkHealth.UNKNOWN)
        LatencyMonitor.reset()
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
        AppLog.i("vpn", DisconnectLog.cause(DisconnectLog.REVOKED, "VpnService.onRevoke — 다른 VPN 앱·시스템이 터널을 회수"))
        stopTunnel()
        stopSelf()
    }

    /**
     * v1.42: 최근 목록에서 앱을 쓸어 닫아도 VPN 서비스는 살아 있어야 한다.
     *  (START_STICKY + 포그라운드 알림 유지. 일부 제조사는 태스크 제거 시 FGS 를 건드리므로 알림을 한 번 다시 잡는다.)
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        AppLog.i("vpn", "onTaskRemoved — VPN 은 백그라운드에서 계속 유지합니다(mode=${currentActiveMode.ifEmpty { "-" }})")
        if (running) {
            try { promoteForeground(currentActiveMode.ifEmpty { "udp" }) } catch (_: Throwable) {}
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        AppLog.i("vpn", DisconnectLog.cause(DisconnectLog.TUNNEL_ENDED, "BraveVPNService.onDestroy — 서비스 종료"))
        stopTunnel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private val jniLock = Any()
        const val CHANNEL_VPN = "vpn"
        const val NOTIF_ID = 2
        @Volatile var running = false
        @Volatile var currentActiveMode = ""
        @Volatile var lastError = ""
        @Volatile var localSocksInstance: Socks5Server? = null
        @Volatile var activeBridge: TunFirewallBridge? = null
        @Volatile private var instance: BraveVPNService? = null

        /** 이 폰 보호 VPN 이 브리지·자바 SOCKS5 없이 hev → 127.0.0.1:10808 로 직결 중인지. */
        @Volatile var directLocalActive = false

        /** v1.31: 연결 헬스 상태(화면 HUD 표시용). */
        @Volatile var linkHealth: LinkHealth = LinkHealth.UNKNOWN
            private set

        private fun health(value: LinkHealth) {
            linkHealth = value
        }

        /** v1.31: 마지막 헬스 프로브 지연(ms). 0 이하 = 실패/측정 전. */
        fun healthLatencyMs(): Int = instance?.healthWatchdog?.lastLatencyMs ?: 0

        /** v1.31: 누적 전송량 (rxBytes, txBytes) — HUD 표시용. */
        fun totals(): Pair<Long, Long> {
            val s = getStatsSafe() ?: return 0L to 0L
            return if (s.size >= 4) s[3].coerceAtLeast(0L) to s[1].coerceAtLeast(0L) else 0L to 0L
        }

        /** v1.31: 연결 끊김 감지 워치독 상태 요약(진단·로그용). */
        fun healthSummary(): String {
            val svc = instance ?: return "vpn=off"
            val wd = svc.healthWatchdog
            val wifi = if (svc.boundWifiNetwork != null) "wifi=bound" else "wifi=default"
            return "health=${wd.health.name} fail=${wd.consecutiveFailures} latency=${wd.lastLatencyMs}ms $wifi"
        }

        private const val HEALTH_PROBE_TIMEOUT_MS = 3500
        private const val REMOTE_HEALTH_PROBE_TIMEOUT_MS = 8000
        private const val RX_ACTIVE_GRACE_MS = 20_000L

        /** 화면표시용: 현재 연결 상대(로컬 모드는 127.0.0.1). */
        @Volatile var activeHostText: String = ""
            private set

        /** 화면표시용: 연결 유지 시간(ms). 끊기면 0. */
        fun connectedMillis(): Long {
            val svc = instance ?: return 0L
            val startedAt = svc.connectedAtElapsed
            if (startedAt <= 0L || !running) return 0L
            return (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
        }

        /** 화면·알림 표시용 초당 속도(byte/s). */
        fun rates(): Pair<Long, Long> {
            val svc = instance ?: return 0L to 0L
            return svc.lastDownRate to svc.lastUpRate
        }

        /**
         * 터널을 지금 상태로 다시 만든다(자가 진단·복구용).
         * @return 실제로 요청했으면 true
         */
        fun requestReattach(ctx: Context): Boolean {
            val svc = instance
            if (svc == null || !running) return false
            val mode = currentActiveMode.ifEmpty { "local" }
            val host = svc.activeHost.ifEmpty { "127.0.0.1" }
            // 재부착 전에 코어가 죽어 있으면 먼저 깨운다(죽은 10808 로 붙으면 모든 연결이 막힌다).
            if (mode == "local" && !XrayService.isCoreAlive()) {
                XrayService.requestRestart(ctx)
            }
            val weak = java.lang.ref.WeakReference(svc)
            thread(isDaemon = true, name = "vpn-reattach") {
                val target = weak.get() ?: return@thread
                if (!running) return@thread
                AppLog.i("vpn", "요청에 의해 터널을 다시 만듭니다(mode=$mode host=$host)")
                target.startTunnel(host, mode)
            }
            return true
        }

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
            // 터널 재생성은 블로킹이므로 작업 스레드에서(예전: 메인 스레드 → UI 멈췄).
            val weak = java.lang.ref.WeakReference(svc)
            thread(isDaemon = true, name = "vpn-reattach") {
                val target = weak.get() ?: return@thread
                if (running && currentActiveMode == "local" && !directLocalActive && target.activeHost.isNotEmpty()) {
                    AppLog.i("vpn", "내장 코어 준비됨 → 직결(tun→10808) 경로로 다시 붙입니다")
                    target.startTunnel(target.activeHost, "local")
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
