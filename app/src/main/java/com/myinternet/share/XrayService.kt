package com.myinternet.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

class XrayService : Service() {
    @Volatile private var controller: Any? = null
    @Volatile private var coreThread: Thread? = null
    @Volatile private var stopRequested = false

    /**
     * v1.30: 코어 세대 번호. 프로필 전환·재시작으로 이전 코어 스레드를 깨운 직후에도 그 스레드가
     * 잠깐 더 살아 있어 새 코어의 상태(running/controllerRef/UpstreamProxy)를 덮어쓰거나 stopSelf 로
     * 서비스를 내려버리는 경쟁(race)을 막는다. 자기 세대가 아니면 아무 상태도 건드리지 않는다.
     */
    @Volatile private var coreGeneration = 0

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
        val gen = coreGeneration
        stopRequested = false
        transitioning = true
        starting = true
        running = false
        lastError = ""
        activeProfileName = profile.name

        // 이전 실행의 Xray 로그가 너무 커졌으면 비운다(코어가 직접 append 한다).
        //  주의: Xray 는 log.error/access 경로의 디렉터리/파일이 없으면 아예 뜨지 않는다
        //  ("failed to initialize access logger") → 시작 전에 파일을 만들어 둔다.
        prepareLogFile(File(filesDir, EmbeddedXrayManager.XRAY_LOG), 1_500_000L)
        prepareLogFile(File(filesDir, EmbeddedXrayManager.XRAY_ACCESS_LOG), 1_500_000L)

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

                // 인증서 지문(pinSHA256)이 없는 자체 서명 링크는 코어를 띄우기 전에 지문을 받아온다.
                val effectiveUri = try {
                    ensurePin(profile, libCls)
                } catch (t: Throwable) {
                    AppLog.e("xray", "인증서 지문 확보 실패", t)
                    profile.uri
                }

                if (gen != coreGeneration) return@thread
                val configJson = try {
                    EmbeddedXrayManager.buildXrayConfigJson(
                        effectiveUri,
                        EmbeddedXrayManager.DEFAULT_SOCKS_PORT,
                        filesDir,
                        DohSettings.xrayServers(this@XrayService)
                    )
                } catch (t: Throwable) {
                    AppLog.e("xray", "설정 생성 실패", t)
                    if (gen == coreGeneration) {
                        lastError = t.message ?: "설정 JSON 생성 실패"
                        transitioning = false
                        starting = false
                        clearUpstream()
                        stopSelf()
                    }
                    return@thread
                }

                val callbackProxy = Proxy.newProxyInstance(
                    handlerCls.classLoader,
                    arrayOf(handlerCls)
                ) { _, method, args ->
                    if (method.name == "onEmitStatus" && args != null && args.size >= 2) {
                        val msg = args[1]?.toString()
                        if (!msg.isNullOrBlank()) {
                            AppLog.i("xray", "core: $msg")
                            // 설정 오류·시작 실패는 사용자가 [로그]에서 바로 볼 수 있게 오류로도 남긴다.
                            val low = msg.lowercase()
                            if (!running && (low.contains("fail") || low.contains("error") || msg.contains("실패"))) {
                                lastError = msg.take(300)
                            }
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
                if (gen != coreGeneration) {
                    // 그 사이 새 코어가 시작됐다 — 이 컨트롤러는 조용히 내린다.
                    try {
                        ctrl.javaClass.methods.firstOrNull { it.name == "stopLoop" && it.parameterTypes.isEmpty() }
                            ?.invoke(ctrl)
                    } catch (_: Throwable) {
                    }
                    return@thread
                }
                controller = ctrl
                controllerRef = ctrl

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

                val ready = waitForSocksPort(EmbeddedXrayManager.DEFAULT_SOCKS_HOST, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, 6000)
                if (stopRequested || gen != coreGeneration) {
                    // 이 스레드가 컨트롤러를 잡은 직후 새 세대로 넘어간 경합이라면
                    // 예전 코어 루프가 포트를 붙잡고 남지 않도록 조용히 내린다.
                    if (gen != coreGeneration) {
                        try {
                            ctrl.javaClass.methods.firstOrNull { it.name == "stopLoop" && it.parameterTypes.isEmpty() }?.invoke(ctrl)
                        } catch (_: Throwable) {
                        }
                    }
                    return@thread
                }

                if (!ready) {
                    val tail = AppLog.readTail(this, EmbeddedXrayManager.XRAY_LOG, 25)
                    lastError = if (lastError.isNotEmpty()) lastError
                    else "내장 코어 로컬 SOCKS5(10808) 포트가 열리지 않았습니다."
                    AppLog.e("xray", "$lastError\n--- xray.log ---\n$tail")
                    starting = false
                    running = false
                    transitioning = false
                    stopCore(disableUpstream = false)
                    clearUpstream()
                    stopSelf()
                    return@thread
                }
                if (gen != coreGeneration) return@thread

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
                transitioning = false
                lastError = ""
                promoteForeground("${profile.name} 실행 중 (127.0.0.1:$socksPort)")
                AppLog.i("xray", "내장 코어 시작 완료: ${profile.summary}")
                // 프로필 전환·재시작 중에 VPN 이 예전 경로(브리지/직결)에 머물러 있으면 붙여준다.
                BraveVPNService.recheckLocalAttachment(this)
            } catch (t: Throwable) {
                // 이미 새 코어(다른 세대)로 넘어갔으면 이 예전 스레드는 아무것도 건드리지 않는다.
                if (gen != coreGeneration) return@thread
                val root = if (t is InvocationTargetException) t.targetException ?: t else t
                val msg = when (root) {
                    is ClassNotFoundException -> "libv2ray.aar 라이브러리가 빌드에 포함되지 않았습니다."
                    else -> root.message ?: root.javaClass.simpleName
                }
                if (!stopRequested) {
                    lastError = msg
                    val tail = AppLog.readTail(this, EmbeddedXrayManager.XRAY_LOG, 25)
                    AppLog.e("xray", "내장 코어 실행 실패: $msg\n--- xray.log ---\n$tail", root)
                }
                running = false
                starting = false
                transitioning = false
                controller = null
                controllerRef = null
                clearUpstream()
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
        coreGeneration++
        transitioning = true
        running = false
        starting = false
        val oldThread = coreThread
        val c = controller
        controller = null
        controllerRef = null
        if (c != null) {
            try {
                c.javaClass.methods.firstOrNull { it.name == "stopLoop" && it.parameterTypes.isEmpty() }?.invoke(c)
            } catch (t: Throwable) {
                AppLog.e("xray", "stopLoop 오류", t)
            }
        }
        oldThread?.interrupt()
        // 예전 스레드가 상태를 정리할 틈을 잠깐 준다(스스로를 join 하지는 않는다).
        if (oldThread != null && oldThread !== Thread.currentThread()) {
            try {
                oldThread.join(250L)
            } catch (_: InterruptedException) {
            }
        }
        coreThread = null

        if (disableUpstream) clearUpstream()
        transitioning = false
    }

    private fun prepareLogFile(f: File, limit: Long) {
        try {
            f.parentFile?.mkdirs()
            if (!f.exists()) f.createNewFile()
            else if (f.length() > limit) f.writeText("")
        } catch (_: Throwable) {}
    }

    /**
     * 자체 서명 인증서(Hysteria2, insecure VLESS+TLS)에서 쓸 pinSHA256 을 번들 libv2ray 에서 받아온다.
     *
     * app/libs/libv2ray.aar 의 libv2ray.Libv2ray 에는 v2rayNG 와 같은 지문 조회 API 가 들어 있다:
     *   fetchQuicCertSha256(String requestJson) / fetchTlsCertSha256(String requestJson)
     *   request = {"address":"193.123.167.118","port":8443,"serverName":"bing.com","timeoutMs":6000}
     *   response = {"sha256":"<64자리 hex>","error":""}
     * (코어의 allowInsecure 는 v26.11.9 에서 제거되어, 자체 서명은 이 핀으로만 통과한다)
     */
    private fun ensurePin(profile: EmbeddedXrayManager.XrayProfile, libCls: Class<*>): String {
        val uri = profile.uri
        if (!EmbeddedXrayManager.needsPin(uri)) return uri
        val probe = EmbeddedXrayManager.tlsProbeOf(uri) ?: return uri
        val prefs = getSharedPreferences("embedded_xray_prefs", MODE_PRIVATE)
        val pinKey = "pin_${profile.id}"
        val targetKey = "pin_${profile.id}_target"
        val target = "${probe.host}:${probe.port}|${probe.serverName}"
        val cachedPin = EmbeddedXrayManager.normalizedPin(prefs.getString(pinKey, "") ?: "")
        if ((prefs.getString(targetKey, "") ?: "") == target && cachedPin.length == 64) {
            AppLog.i("xray", "저장된 인증서 지문 사용 ($target)")
            return EmbeddedXrayManager.withPin(uri, cachedPin)
        }

        val methodName = if (probe.quic) "fetchQuicCertSha256" else "fetchTlsCertSha256"
        val request = JSONObject()
            .put("address", probe.host)
            .put("port", probe.port)
            .put("serverName", probe.serverName)
            .put("timeoutMs", 6000)
            .toString()
        return try {
            val m = libCls.methods.firstOrNull {
                it.name == methodName && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            } ?: throw NoSuchMethodException(methodName)
            val raw = m.invoke(null, request) as? String ?: ""
            val obj = JSONObject(raw)
            val sha = EmbeddedXrayManager.normalizedPin(obj.optString("sha256", ""))
            if (sha.length == 64) {
                prefs.edit().putString(pinKey, sha).putString(targetKey, target).apply()
                AppLog.i("xray", "인증서 지문 확보($methodName · $target)")
                return EmbeddedXrayManager.withPin(uri, sha)
            }
            val err = obj.optString("error", "").ifEmpty { raw.take(200) }
            AppLog.e("xray", "인증서 지문 확보 실패($methodName · $target): $err")
            uri
        } catch (t: Throwable) {
            val root = if (t is InvocationTargetException) t.targetException ?: t else t
            AppLog.e("xray", "인증서 지문 확보 예외($methodName · $target): ${root.javaClass.simpleName} ${root.message}", root)
            uri
        }
    }

    /** 내장 우회 주소로된 업스트림 설정을 해제하고 DNS 캐시를 비운다. */
    private fun clearUpstream() {
        UpstreamProxyManager.clearOwnEndpoint(this)
        ServerService.serverInstance?.clearDnsCache()
        BraveVPNService.localSocksInstance?.clearDnsCache()
        if (BraveVPNService.running) {
            try {
                startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
            } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() {
        stopCore()
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        @Volatile var starting = false

        /** 프로필 전환·재시작 중(코어를 내리고 다시 올리는 구간). */
        @Volatile var transitioning = false
        @Volatile var lastError = ""
        @Volatile var activeProfileName = ""
        @Volatile var socksPort = EmbeddedXrayManager.DEFAULT_SOCKS_PORT

        /** 코어가 살아 있지 않고, 곧 살아날 예정도 아닌 상태 = 진짜로 멈춤. */
        fun isCoreDown(): Boolean = !running && !starting && !transitioning && !isCoreAlive()

        fun hasProfiles(ctx: android.content.Context): Boolean =
            EmbeddedXrayManager.getActiveProfile(ctx) != null

        /** 꺼져 있으면 활성 프로필로 조용히 다시 켠다(VPN 자동 복구에서 호출). */
        fun requestRestart(ctx: android.content.Context): Boolean {
            if (running || starting || transitioning) return false
            val active = EmbeddedXrayManager.getActiveProfile(ctx) ?: return false
            return sendStart(ctx, active, "코어 자동 재시작 요청")
        }

        /**
         * 네트워크가 바뀌어 서버로 나가던 소켓이 모두 죽었을 때 코어를 새 소켓으로 다시 띄운다.
         * (XrayService.startCore 가 먼저 stopCore 를 부르므로 그대로 재시작이 된다.)
         */
        fun restartCore(ctx: android.content.Context): Boolean {
            val active = EmbeddedXrayManager.getActiveProfile(ctx) ?: return false
            return sendStart(ctx, active, "네트워크 변경 → 코어 재시작 요청")
        }

        private fun sendStart(
            ctx: android.content.Context,
            active: EmbeddedXrayManager.XrayProfile,
            logText: String
        ): Boolean {
            return try {
                val intent = Intent(ctx, XrayService::class.java)
                    .setAction("start")
                    .putExtra("profileId", active.id)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
                    else ctx.startService(intent)
                } catch (e: Throwable) {
                    // Android 12+ 백그라운드 FGS 제한에 걸리면 일반 서비스 시작으로 한 번 더 시도한다.
                    AppLog.e("xray", "startForegroundService 거부 → startService 재시도: ${e.javaClass.simpleName}")
                    ctx.startService(intent)
                }
                AppLog.i("xray", "$logText: ${active.name}")
                true
            } catch (t: Throwable) {
                AppLog.e("xray", "$logText 실패", t)
                false
            }
        }

        @Volatile private var controllerRef: Any? = null
        @Volatile private var isRunningMethod: java.lang.reflect.Method? = null
        @Volatile private var isRunningLookupDone = false

        /**
         * 코어가 "진짜" 살아 있는지. libv2ray 의 isRunning(getIsRunning) 까지 확인해서,
         * 비정상 종료 후 running 플래그만 남은 경우를 걸러낸다.
         */
        fun isCoreAlive(): Boolean {
            if (!running) return false
            val c = controllerRef ?: return false
            try {
                if (!isRunningLookupDone) {
                    isRunningMethod = c.javaClass.methods.firstOrNull {
                        it.name == "getIsRunning" && it.parameterTypes.isEmpty()
                    }
                    isRunningLookupDone = true
                }
                val m = isRunningMethod ?: return true
                return (m.invoke(c) as? Boolean) ?: true
            } catch (_: Throwable) {
                return true
            }
        }
    }
}
