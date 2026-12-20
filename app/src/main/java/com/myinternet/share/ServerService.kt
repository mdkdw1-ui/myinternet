package com.myinternet.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

class ServerService : Service() {
    private var server: Socks5Server? = null
    private var wl: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            stopServerInternal()
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        AppLog.i("srv", "ServerService onStartCommand")
        try {
            // v1.35: Socks5Server 를 띄우기 전에 원격 클라이언트 VPN(udp/tcp)이 켜져 있으면 먼저 끄고
            //   프로세스 기본 망 고정을 해제한다. 같은 프로세스에 남은 bindProcessToNetwork(wifi) 때문에
            //   서버 업스트림이 ENETUNREACH 로 쫄지 않게 한다. (local 보호 VPN 은 그대로 둠)
            val decision = ServerClientGuardPolicy.evaluateServerStart(
                BraveVPNService.running, BraveVPNService.currentActiveMode
            )
            if (decision.stopRemoteClient) {
                AppLog.i("srv", ServerClientGuardPolicy.serverStartStopLog(BraveVPNService.currentActiveMode))
                try { stopService(Intent(this, BraveVPNService::class.java)) } catch (_: Throwable) {}
            }
            (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)?.bindProcessToNetwork(null)
            AppLog.i("srv", ServerClientGuardPolicy.SERVER_UNBIND_LOG)
        } catch (t: Throwable) {
            AppLog.e("srv", "서버 시작 전 원격 클라이언트 정리 실패", t)
        }
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("srv", "Server", NotificationManager.IMPORTANCE_LOW)
            )
            val n = Notification.Builder(this, "srv")
                .setContentTitle("MyInternet 서버 실행 중")
                .setContentText("SOCKS5 포트 $PORT (백그라운드 유지)")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1, n)
            }
            if (wl == null) {
                wl = (getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myinternet:server")
                    .apply { setReferenceCounted(false); acquire() }
            }
            if (server == null) {
                server = Socks5Server(PORT).also { it.start() }
                running = true
                serverInstance = server
            }
        } catch (t: Throwable) {
            AppLog.e("srv", "서버 시작 실패", t)
            running = false
            server = null
            stopSelf()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AppLog.i("srv", "onTaskRemoved - 서버 백그라운드 유지")
        if (running) {
            // Android 12+ 에서는 백그라운드에서 FGS 를 시작하면 예외가 나고, 예전에는 그대로 크래시했다.
            // 실패해도 이미 떠 있는 이 서비스는 살아 있으므로 삼키고 기록만 남긴다.
            try {
                val restartIntent = Intent(applicationContext, ServerService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(restartIntent)
                } else {
                    startService(restartIntent)
                }
            } catch (t: Throwable) {
                AppLog.e("srv", "onTaskRemoved 재시작 거부: ${t.javaClass.simpleName}", t)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun stopServerInternal() {
        server?.stop()
        server = null
        serverInstance = null
        running = false
        try { wl?.release() } catch (_: Exception) {}
        wl = null
    }

    override fun onDestroy() {
        AppLog.i("srv", "ServerService onDestroy")
        stopServerInternal()
        super.onDestroy()
    }

    companion object {
        const val PORT = 1080
        @Volatile var running = false
        @Volatile var serverInstance: Socks5Server? = null
        val activeClientCount: Int get() = serverInstance?.activeConnections?.get() ?: 0
    }
}
