package com.myinternet.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Executors

class WireGuardService : Service() {
    private var backend: Backend? = null
    private var tunnel: Tunnel? = null
    @Volatile private var started = false
    @Volatile private var starting = false
    @Volatile private var stopping = false
    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "start" -> {
                lastError = ""
                val confPath = intent.getStringExtra("confPath")
                if (confPath.isNullOrEmpty() || VpnService.prepare(this) != null) {
                    lastError = "VPN 권한 또는 설정 파일이 없습니다."
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                promoteForeground()
                startWg(confPath, startId)
            }
            "stop" -> stopWg(startId)
            else -> {
                if (!running) stopSelf(startId)
            }
        }
        return START_STICKY
    }

    private fun promoteForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel("wg_channel", "WireGuard 상태", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val fwHint = if (FirewallManager.isEnabled(this) && FirewallManager.isApplyToWireGuard(this))
                " · 방화벽 활성" else ""
            val n = Notification.Builder(this, "wg_channel")
                .setContentTitle("MyInternet WireGuard 실행 중")
                .setContentText("외부 IP 우회 터널 유지 중$fwHint")
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(3, n)
            }
            AppLog.i("wg", "promoteForeground 완료")
        } catch (t: Throwable) {
            AppLog.e("wg", "promoteForeground 실패", t)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (running) {
            val f = File(filesDir, "wg.conf")
            if (f.exists()) {
                val restartIntent = Intent(applicationContext, WireGuardService::class.java).apply {
                    action = "start"
                    putExtra("confPath", f.absolutePath)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(restartIntent)
                else startService(restartIntent)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun startWg(confPath: String, startId: Int) {
        if (started || starting || stopping) return
        starting = true
        try {
            executor.execute {
                try {
                    val f = File(confPath)
                    if (!f.exists()) {
                        lastError = "wg.conf 파일을 찾을 수 없습니다."
                        starting = false
                        stopSelf(startId)
                        return@execute
                    }
                    val rawConf = f.readText()
                    val finalConf = SplitTunnelManager.applyToWireGuardConfig(this, rawConf)
                    val cfg = ByteArrayInputStream(finalConf.toByteArray(Charsets.UTF_8)).use {
                        Config.parse(it)
                    }
                    val newBackend = GoBackend(this)
                    val newTunnel = object : Tunnel {
                        override fun getName() = "myinternet-wg"
                        override fun onStateChange(newState: Tunnel.State) {
                            running = newState == Tunnel.State.UP
                            started = running
                        }
                    }
                    backend = newBackend
                    tunnel = newTunnel
                    newBackend.setState(newTunnel, Tunnel.State.UP, cfg)
                    running = true
                    started = true
                    starting = false
                    lastError = ""
                    AppLog.i("wg", "WireGuard 시작 완료")
                } catch (t: Throwable) {
                    lastError = t.message ?: t.javaClass.simpleName
                    AppLog.e("wg", "WireGuard 시작 실패", t)
                    running = false
                    started = false
                    starting = false
                    backend = null
                    tunnel = null
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                    else @Suppress("DEPRECATION") stopForeground(true)
                    stopSelf(startId)
                }
            }
        } catch (t: Throwable) {
            starting = false
            AppLog.e("wg", "executor 실행 실패", t)
            stopSelf(startId)
        }
    }

    private fun stopWg(startId: Int) {
        if (stopping) return
        stopping = true
        try {
            executor.execute {
                try {
                    val b = backend
                    val t = tunnel
                    if (b != null && t != null) b.setState(t, Tunnel.State.DOWN, null)
                } catch (t: Throwable) {
                    AppLog.e("wg", "WireGuard 중지 중 오류", t)
                } finally {
                    running = false
                    started = false
                    starting = false
                    stopping = false
                    backend = null
                    tunnel = null
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                    else @Suppress("DEPRECATION") stopForeground(true)
                    stopSelf(startId)
                }
            }
        } catch (_: Throwable) {
            running = false
            started = false
            stopping = false
            stopSelf(startId)
        }
    }

    override fun onDestroy() {
        val b = backend
        val t = tunnel
        if (b != null && t != null && (started || running)) {
            try {
                b.setState(t, Tunnel.State.DOWN, null)
            } catch (_: Throwable) {}
        }
        backend = null
        tunnel = null
        running = false
        started = false
        starting = false
        stopping = false
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        @Volatile var lastError = ""
    }
}
