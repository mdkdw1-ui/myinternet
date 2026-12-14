package com.myinternet.share

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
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
    private val PREFS_NAME = "vpn_prefs"
    private val KEY_HOST = "last_host"
    private val KEY_MODE = "last_mode"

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
        if (UpstreamProxyManager.isEnabled(this)) {
            flags.append(if (XrayService.running) "내장우회 " else "외부프록시 ")
        }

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
                .setMtu(1280)
                .addAddress("198.18.0.1", 32)
                .addDnsServer("198.18.0.2")

            val useBridge = (mode == "local") || (FirewallManager.isEnabled(this) &&
                FirewallManager.getMode(this) == FirewallManager.Mode.FOREGROUND_ONLY)

            if (useBridge) {
                // 로컬 보호/동적 백그라운드 차단 모드에서는 본 앱만 제외하고 모든 앱을 TunFirewallBridge로 필터링
                builder.addDisallowedApplication(packageName)
            } else {
                // 핫스팟 클라이언트 정적 모드(항상 차단/허용)에서는 VpnService.Builder로 적용
                FirewallManager.applyToVpnBuilder(this, builder)
            }

            if (UpstreamProxyManager.isEnabled(this) &&
                (useBridge || !FirewallManager.isEnabled(this) || FirewallManager.getMode(this) != FirewallManager.Mode.WHITELIST)
            ) {
                val bypassPkgs = UpstreamProxyManager.getBypassPackages(this)
                for (pkg in bypassPkgs) {
                    if (pkg == packageName) continue
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (_: Throwable) {}
                }
                AppLog.i("vpn", "외부 프록시 루프 방지 예외 ${bypassPkgs.size}개 앱 적용 (${UpstreamProxyManager.summaryText(this)})")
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

            var targetHost = host
            var targetPort = ServerService.PORT
            if (mode == "local") {
                val ls = Socks5Server(0, "127.0.0.1")
                ls.start()
                localSocks = ls
                localSocksInstance = ls
                targetHost = "127.0.0.1"
                targetPort = ls.boundPort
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

            cfg.writeText(
                """
                tunnel:
                  mtu: 1280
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
                  read-write-timeout: 60000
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
            currentActiveMode = mode
            lastError = ""
            AppLog.i("vpn", "터널 시작: host=$targetHost:$targetPort mode=$mode fw=${FirewallManager.summaryText(this)}")
            startStats(host, mode)
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            AppLog.e("vpn", "터널 시작 실패", t)
            stopTunnel()
            stopSelf()
        }
    }

    private fun startStats(host: String, mode: String) {
        statsThread = thread(isDaemon = true) {
            var recoverCount = 0
            try {
                while (!Thread.currentThread().isInterrupted && running) {
                    Thread.sleep(3000)
                    if (!running) break
                    val bridgeDead = tunBridge?.let { !it.isAlive() } ?: false
                    val socksDead = mode == "local" && (localSocks?.isHealthy() == false)
                    if (bridgeDead || socksDead) {
                        AppLog.e("vpn", "터널 이상 감지 (bridgeDead=$bridgeDead socksDead=$socksDead) → 자동 복구 시도")
                        if (recoverCount < 3) {
                            recoverCount++
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                if (running) startTunnel(host, mode)
                            }
                        } else {
                            lastError = "로컬 터널이 중단되어 자동 중지됨"
                            stopTunnel()
                            stopSelf()
                        }
                        break
                    }
                    val s = getStatsSafe() ?: continue
                    if (s.size >= 4) AppLog.i("hev", "통계 tx=${s[1]}B rx=${s[3]}B")
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {}
        }
    }

    private fun stopTunnel() {
        statsThread?.interrupt()
        statsThread = null
        running = false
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
        super.onDestroy()
    }

    companion object {
        private val jniLock = Any()
        @Volatile var running = false
        @Volatile var currentActiveMode = ""
        @Volatile var lastError = ""
        @Volatile var localSocksInstance: Socks5Server? = null
        @Volatile var activeBridge: TunFirewallBridge? = null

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
