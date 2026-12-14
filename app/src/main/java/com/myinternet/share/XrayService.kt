package com.myinternet.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

class XrayService : Service() {
    @Volatile private var controller: Any? = null
    @Volatile private var coreThread: Thread? = null
    @Volatile private var stopRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            stopCore()
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }

        val profileId = intent?.getStringExtra("profileId")
        val profile = if (!profileId.isNullOrEmpty()) {
            EmbeddedXrayManager.getProfiles(this).firstOrNull { it.id == profileId }
                ?: EmbeddedXrayManager.getActiveProfile(this)
        } else {
            EmbeddedXrayManager.getActiveProfile(this)
        }

        if (profile == null) {
            lastError = "저장된 VLESS 또는 Hysteria2 프로필이 없습니다."
            AppLog.e("xray", lastError)
            stopSelf()
            return START_NOT_STICKY
        }

        promoteForeground("내장 우회 시작 중 (${profile.name})")
        startCore(profile)
        return START_STICKY
    }

    private fun promoteForeground(statusText: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel("xray", "MyInternet 내장 우회", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val n = Notification.Builder(this, "xray")
                .setContentTitle("MyInternet 내장 중국 우회")
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(4, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(4, n)
            }
        } catch (t: Throwable) {
            AppLog.e("xray", "promoteForeground 실패", t)
        }
    }

    private fun startCore(profile: EmbeddedXrayManager.XrayProfile) {
        stopCore(disableUpstream = false)
        stopRequested = false
        starting = true
        running = false
        lastError = ""
        activeProfileName = profile.name

        val configJson = try {
            EmbeddedXrayManager.buildXrayConfigJson(profile.uri, EmbeddedXrayManager.DEFAULT_SOCKS_PORT)
        } catch (t: Throwable) {
            lastError = t.message ?: "설정 JSON 생성 실패"
            AppLog.e("xray", "설정 생성 실패", t)
            starting = false
            stopSelf()
            return
        }

        coreThread = thread(isDaemon = true, name = "xray-core") {
            try {
                val libCls = Class.forName("libv2ray.Libv2ray")
                val handlerCls = Class.forName("libv2ray.CoreCallbackHandler")

                // initCoreEnv(envPath, key) - 시그니처가 버전별로 달라도 안전하게 호출
                for (m in libCls.methods) {
                    if (m.name == "initCoreEnv") {
                        when (m.parameterTypes.size) {
                            2 -> m.invoke(null, filesDir.absolutePath, "")
                            1 -> m.invoke(null, filesDir.absolutePath)
                        }
                        break
                    }
                }

                val callbackProxy = Proxy.newProxyInstance(
                    handlerCls.classLoader,
                    arrayOf(handlerCls)
                ) { _, method, args ->
                    if (method.name == "onEmitStatus" && args != null && args.size >= 2) {
                        val msg = args[1]?.toString()
                        if (!msg.isNullOrBlank()) {
                            AppLog.i("xray", "core: $msg")
                        }
                    }
                    when (method.returnType) {
                        java.lang.Long.TYPE -> java.lang.Long.valueOf(0L)
                        java.lang.Integer.TYPE -> java.lang.Integer.valueOf(0)
                        java.lang.Boolean.TYPE -> java.lang.Boolean.FALSE
                        else -> null
                    }
                }

                val newCtrlMethod = libCls.methods.firstOrNull {
                    it.name == "newCoreController" && it.parameterTypes.size == 1
                } ?: throw IllegalStateException("Libv2ray.newCoreController 메서드를 찾을 수 없습니다.")

                val ctrl = newCtrlMethod.invoke(null, callbackProxy)
                    ?: throw IllegalStateException("CoreController 생성 실패")
                controller = ctrl

                val startLoop2 = ctrl.javaClass.methods.firstOrNull {
                    it.name == "startLoop" && it.parameterTypes.size == 2
                }
                val startLoop1 = ctrl.javaClass.methods.firstOrNull {
                    it.name == "startLoop" && it.parameterTypes.size == 1
                }

                if (startLoop2 != null) {
                    val p1Type = startLoop2.parameterTypes[1]
                    val zeroArg: Any = if (p1Type == java.lang.Long.TYPE) {
                        java.lang.Long.valueOf(0L)
                    } else {
                        java.lang.Integer.valueOf(0)
                    }
                    startLoop2.invoke(ctrl, configJson, zeroArg)
                } else if (startLoop1 != null) {
                    startLoop1.invoke(ctrl, configJson)
                } else {
                    throw IllegalStateException("CoreController.startLoop 메서드를 찾을 수 없습니다.")
                }

                val ready = waitForSocksPort(EmbeddedXrayManager.DEFAULT_SOCKS_HOST, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, 4000)
                if (stopRequested) return@thread

                if (!ready) {
                    lastError = "내장 코어 로컬 SOCKS5(10808) 포트가 열리지 않았습니다."
                    AppLog.e("xray", lastError)
                    starting = false
                    running = false
                    stopCore(disableUpstream = false)
                    stopSelf()
                    return@thread
                }

                socksPort = EmbeddedXrayManager.DEFAULT_SOCKS_PORT
                UpstreamProxyManager.setEndpoint(
                    this,
                    "${EmbeddedXrayManager.DEFAULT_SOCKS_HOST}:${EmbeddedXrayManager.DEFAULT_SOCKS_PORT}"
                )
                UpstreamProxyManager.setEnabled(this, true)
                ServerService.serverInstance?.clearDnsCache()
                BraveVPNService.localSocksInstance?.clearDnsCache()

                running = true
                starting = false
                lastError = ""
                promoteForeground("${profile.name} 실행 중 (127.0.0.1:$socksPort)")
                if (BraveVPNService.running) {
                    try {
                        startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                    } catch (_: Throwable) {}
                }
                AppLog.i("xray", "내장 코어 시작 완료: ${profile.summary}")
            } catch (t: Throwable) {
                val root = if (t is InvocationTargetException) t.targetException ?: t else t
                val msg = when (root) {
                    is ClassNotFoundException -> "libv2ray.aar 라이브러리가 빌드에 포함되지 않았습니다."
                    else -> root.message ?: root.javaClass.simpleName
                }
                if (!stopRequested) {
                    lastError = msg
                    AppLog.e("xray", "내장 코어 실행 실패: $msg", root)
                }
                running = false
                starting = false
                controller = null
                stopSelf()
            }
        }
    }

    private fun waitForSocksPort(host: String, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!stopRequested && System.currentTimeMillis() < deadline) {
            var s: Socket? = null
            try {
                s = Socket()
                s.connect(InetSocketAddress(host, port), 250)
                return true
            } catch (_: Throwable) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { return false }
            } finally {
                try { s?.close() } catch (_: Throwable) {}
            }
        }
        return false
    }

    private fun stopCore(disableUpstream: Boolean = true) {
        stopRequested = true
        running = false
        starting = false
        val c = controller
        controller = null
        if (c != null) {
            try {
                c.javaClass.methods.firstOrNull { it.name == "stopLoop" && it.parameterTypes.isEmpty() }?.invoke(c)
            } catch (t: Throwable) {
                AppLog.e("xray", "stopLoop 오류", t)
            }
        }
        coreThread?.interrupt()
        coreThread = null

        if (disableUpstream &&
            UpstreamProxyManager.getHost(this) == EmbeddedXrayManager.DEFAULT_SOCKS_HOST &&
            UpstreamProxyManager.getPort(this) == socksPort
        ) {
            UpstreamProxyManager.setEnabled(this, false)
            ServerService.serverInstance?.clearDnsCache()
            BraveVPNService.localSocksInstance?.clearDnsCache()
            if (BraveVPNService.running) {
                try {
                    startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onDestroy() {
        stopCore()
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        @Volatile var starting = false
        @Volatile var lastError = ""
        @Volatile var activeProfileName = ""
        @Volatile var socksPort = EmbeddedXrayManager.DEFAULT_SOCKS_PORT
    }
}
