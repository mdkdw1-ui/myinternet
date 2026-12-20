package com.myinternet.share

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper

object LocalHotspot {
    @Volatile var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile var ssid = ""
    @Volatile var pass = ""
    @Volatile var sec = "WPA"
    @Volatile var state = "중지"
    @Volatile private var isStarting = false
    @Volatile private var stopRequested = false
    @Volatile private var onStoppedCallback: (() -> Unit)? = null

    /** v1.32: 로컬 핫스팟이 켜져 있거나 켜지는 중인가(연결 끊기 대상 판정). */
    fun isActive(): Boolean = reservation != null || state == "실행 중" || state == "시작 중"

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun start(context: Context, onStoppedUi: (() -> Unit)? = null, onDone: (Boolean) -> Unit) {
        onStoppedCallback = onStoppedUi
        val ctx = context.applicationContext
        if (reservation != null) {
            onDone(true)
            return
        }
        if (isStarting) {
            onDone(false)
            return
        }
        // v1.35: 핫스팟 서버를 켜는 폰은 원격 클라이언트(udp/tcp) VPN 을 동시에 쓰지 않는다.
        //   원격 클라이언트가 프로세스 기본 망을 Wi-Fi 로 고정하면 서버 SOCKS5 업스트림이
        //   ENETUNREACH 로 죽기 때문이다. 켜져 있으면 먼저 끄고 망 고정을 해제한다.
        //   (local 보호 VPN 은 핫스팟 서버와 독립이므로 유지)
        try {
            val decision = ServerClientGuardPolicy.evaluateServerStart(
                BraveVPNService.running, BraveVPNService.currentActiveMode
            )
            if (decision.stopRemoteClient) {
                AppLog.i("hotspot", ServerClientGuardPolicy.serverStartStopLog(BraveVPNService.currentActiveMode))
                try { ctx.stopService(android.content.Intent(ctx, BraveVPNService::class.java)) } catch (_: Throwable) {}
            }
            (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager)
                ?.bindProcessToNetwork(null)
            AppLog.i("hotspot", ServerClientGuardPolicy.SERVER_UNBIND_LOG)
        } catch (t: Throwable) {
            AppLog.e("hotspot", "로컬 핫스팟 시작 전 원격 클라이언트 정리 실패", t)
        }
        isStarting = true
        stopRequested = false
        val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        state = "시작 중"
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    isStarting = false
                    if (stopRequested) {
                        try { r.close() } catch (_: Throwable) {}
                        state = "중지"
                        Handler(Looper.getMainLooper()).post { onDone(false) }
                        return
                    }
                    reservation = r
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            val c = r.softApConfiguration
                            ssid = c.ssid ?: ""
                            pass = c.passphrase ?: ""
                            sec = if (c.securityType == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE) "SAE" else "WPA"
                        } else {
                            val c = r.wifiConfiguration
                            ssid = c?.SSID ?: ""
                            pass = c?.preSharedKey ?: ""
                        }
                    } catch (t: Throwable) {
                        AppLog.e("hotspot", "설정 읽기 실패", t)
                    }
                    state = "실행 중"
                    AppLog.i("hotspot", "로컬 핫스팟 시작 ssid=$ssid")
                    Handler(Looper.getMainLooper()).post { onDone(true) }
                }

                override fun onStopped() {
                    isStarting = false
                    reservation = null
                    state = "중지"
                    ssid = ""
                    pass = ""
                    AppLog.i("hotspot", "로컬 핫스팟 중지됨")
                    Handler(Looper.getMainLooper()).post { onStoppedCallback?.invoke() }
                }

                override fun onFailed(reason: Int) {
                    isStarting = false
                    reservation = null
                    state = "실패(코드 $reason)"
                    AppLog.e("hotspot", "로컬 핫스팟 실패 reason=$reason")
                    Handler(Looper.getMainLooper()).post { onDone(false) }
                }
            }, Handler(Looper.getMainLooper()))
        } catch (t: Throwable) {
            isStarting = false
            state = "예외: ${t.javaClass.simpleName}"
            AppLog.e("hotspot", "startLocalOnlyHotspot 예외", t)
            Handler(Looper.getMainLooper()).post { onDone(false) }
        }
    }

    fun stop() {
        stopRequested = true
        isStarting = false
        onStoppedCallback = null
        try { reservation?.close() } catch (_: Throwable) {}
        reservation = null
        ssid = ""
        pass = ""
        state = "중지"
        AppLog.i("hotspot", "로컬 핫스팟 중지 요청")
    }
}
