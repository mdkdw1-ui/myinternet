package com.myinternet.share

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.IOpenVPNServiceInternal
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import de.blinkt.openvpn.core.VpnStatus
import java.io.StringReader
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 차단 우회용 "임시 OpenVPN" 엔진 제어기 (v1.24).
 *
 * ics-openvpn(0.7.55, library repack) AAR 의 OpenVPNService 를 앱 안에서 직접 구동한다.
 * - connect(): VPNGate .ovpn(무료 vpn/vpn 계정 포함)을 ConfigParser 로 프로파일로 바꿔 임시 프로파일로 등록하고
 *   VPNLaunchHelper.startOpenVpn 으로 시작한다. (VpnService.prepare 동의는 MainActivity 가 먼저 받는다)
 * - disconnect(): 실행 중인 OpenVPNService 에 바인드해 stopVPN(false) 을 호출하고, 실패 시 강제 정리한다.
 * - 상태는 VpnStatus.StateListener 로 받아 UI 에 알린다.
 */
object OpenVpnController : VpnStatus.StateListener, VpnStatus.ByteCountListener {

    enum class State { IDLE, CONNECTING, CONNECTED, DISCONNECTING, FAILED }

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var statusDetail: String = ""
        private set
    @Volatile var activeLabel: String = ""
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var totalIn: Long = 0L
        private set
    @Volatile var totalOut: Long = 0L
        private set
    @Volatile var connectedAtMs: Long = 0L
        private set

    @Volatile private var connectStartedAtMs: Long = 0L
    @Volatile private var lastLoggedLevel: ConnectionStatus? = null
    @Volatile private var lastLoggedRawState: String = ""
    @Volatile private var lastLoggedMessage: String = ""
    @Volatile private var disconnectSeq: Int = 0
    @Volatile private var initialized = false
    private var appContext: Context? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefsName = "temp_openvpn"
    private val prefLabel = "active_label"

    private val connectTimeoutRunnable = Runnable {
        val ctx = appContext ?: return@Runnable
        if (state == State.CONNECTING) {
            lastError = "연결 시간 초과 (30초) — 서버 응답 없음"
            AppLog.e("openvpn", lastError)
            setState(State.FAILED)
            try {
                ctx.stopService(Intent(ctx, OpenVPNService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            appContext = context.applicationContext
            VpnStatus.addStateListener(this)
            VpnStatus.addByteCountListener(this)
            initialized = true
            if (VpnStatus.isVPNActive() && state == State.IDLE) {
                connectedAtMs = System.currentTimeMillis()
                activeLabel = prefs().getString(prefLabel, "").orEmpty()
                state = State.CONNECTED
                AppLog.i("openvpn", "실행 중인 OpenVPN 감지: $activeLabel")
            }
        }
    }

    fun addStateListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyState() {
        for (l in listeners) {
            try {
                l()
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    private fun setState(newState: State) {
        if (state == newState) return
        val prev = state
        state = newState
        if (newState == State.CONNECTED) {
            mainHandler.removeCallbacks(connectTimeoutRunnable)
        }
        val detail = statusDetail.trim()
        val line = "상태 전이: $prev → $newState" + (if (detail.isNotEmpty()) " ($detail)" else "")
        if (newState == State.FAILED) AppLog.e("openvpn", line) else AppLog.i("openvpn", line)
        if (newState == State.IDLE) {
            activeLabel = ""
            connectedAtMs = 0L
            totalIn = 0L
            totalOut = 0L
            connectStartedAtMs = 0L
            prefs().edit().remove(prefLabel).apply()
        }
        notifyState()
    }

    fun isConnected(): Boolean = state == State.CONNECTED

    fun isActive(): Boolean {
        if (state == State.CONNECTING || state == State.CONNECTED || state == State.DISCONNECTING) return true
        return try {
            VpnStatus.isVPNActive()
        } catch (_: Throwable) {
            false
        }
    }

    fun isConnecting(): Boolean = state == State.CONNECTING

    fun connectedMillis(): Long {
        val at = connectedAtMs
        if (at <= 0L || state != State.CONNECTED) return 0L
        return (System.currentTimeMillis() - at).coerceAtLeast(0L)
    }

    private fun needsKeystoreCertificate(profile: VpnProfile): Boolean =
        when (profile.mAuthenticationType) {
            VpnProfile.TYPE_KEYSTORE,
            VpnProfile.TYPE_USERPASS_KEYSTORE,
            VpnProfile.TYPE_EXTERNAL_APP -> profile.mAlias == null
            else -> false
        }

    private fun prefs() = appContext!!.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    /**
     * 임시 OpenVPN 연결 시작. 호출 전에 VpnService.prepare(ctx) == null 이어야 하고,
     * 다른 VPN(BraveVPN/WireGuard)은 꺼져 있어야 한다.
     */
    fun connect(context: Context, server: VpnGateServer): Boolean {
        init(context)
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        lastError = ""
        statusDetail = "OpenVPN 설정 준비 중"
        totalIn = 0L
        totalOut = 0L
        connectedAtMs = 0L
        connectStartedAtMs = System.currentTimeMillis()
        return try {
            val prepared = OvpnConfigParser.prepareForEngine(server.ovpn.raw)
            val profile: VpnProfile = ConfigParser().run {
                parseConfig(StringReader(prepared))
                convertProfile()
            }
            if (needsKeystoreCertificate(profile)) {
                throw IllegalArgumentException("OpenVPN 설정에 클라이언트 인증서가 없습니다(외부 키스토어 필요).")
            }
            profile.mName = ("MyInternet 임시 OpenVPN " + server.country + " " + server.ip).take(60)
            if (profile.mUsername.isNullOrBlank()) profile.mUsername = OvpnConfigParser.VPNGATE_USER
            if (profile.mPassword.isNullOrBlank()) profile.mPassword = OvpnConfigParser.VPNGATE_PASS
            // 끊기는 순간에도 누출되지 않게 터널 인터페이스를 유지하고 안 쓰는 주소체계를 막는다.
            profile.mPersistTun = true
            profile.mBlockUnusedAddressFamilies = true

            ProfileManager.setTemporaryProfile(context.applicationContext, profile)

            activeLabel = "${server.country} · ${server.ip}"
            prefs().edit().putString(prefLabel, activeLabel).apply()
            // 새 연결을 시작하면 이전 disconnect() 가 예약한 강제 정리(2.6초)를 무효화한다.
            disconnectSeq++
            val prevState = state
            setState(State.CONNECTING)
            if (prevState == State.CONNECTING) {
                // 이미 CONNECTING 이던 경우에도 UI 에 새 라벨을 반영한다.
                notifyState()
            }

            VPNLaunchHelper.startOpenVpn(profile, context.applicationContext, "myinternet", false)
            mainHandler.postDelayed(connectTimeoutRunnable, 30_000L)
            AppLog.i("openvpn", "임시 OpenVPN 시작 요청: ${server.ip} ${server.ovpn.endpointLabel()} (${server.country})")
            true
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            AppLog.e("openvpn", "임시 OpenVPN 시작 실패", t)
            connectStartedAtMs = 0L
            setState(State.FAILED)
            notifyState()
            false
        }
    }

    /** 실행 중인 OpenVPN 터널을 끈다. 서비스가 없으면 정리만 한다. */
    fun disconnect(context: Context) {
        init(context)
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        val ctx = context.applicationContext
        val alive = isActive()
        if (!alive && state == State.IDLE) {
            resetInternal(ctx)
            return
        }
        if (state != State.DISCONNECTING) {
            statusDetail = "OpenVPN 해제 중"
            setState(State.DISCONNECTING)
        }
        val intent = Intent(ctx, OpenVPNService::class.java).apply {
            action = OpenVPNService.START_SERVICE
        }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                try {
                    val service = IOpenVPNServiceInternal.Stub.asInterface(binder)
                    service?.stopVPN(false)
                    AppLog.i("openvpn", "stopVPN 요청 전달")
                } catch (t: Throwable) {
                    AppLog.e("openvpn", "stopVPN 실패", t)
                } finally {
                    try {
                        ctx.unbindService(this)
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val bound = try {
            ctx.bindService(intent, conn, 0)
        } catch (t: Throwable) {
            AppLog.e("openvpn", "OpenVPNService 바인드 실패", t)
            false
        }
        if (!bound) {
            try {
                ctx.unbindService(conn)
            } catch (_: Throwable) {
            }
            try {
                ctx.stopService(Intent(ctx, OpenVPNService::class.java))
            } catch (_: Throwable) {
            }
            resetInternal(ctx)
            return
        }
        // 엔진이 상태를 보내지 않고 남아 있는 경우를 대비한 강제 정리.
        // (그 사이 새 연결이 시작되면 disconnectSeq 가 바뀌어 이 정리는 건너뛴다.)
        val seq = ++disconnectSeq
        mainHandler.postDelayed({
            if (seq == disconnectSeq && state != State.IDLE) {
                try {
                    ctx.stopService(Intent(ctx, OpenVPNService::class.java))
                } catch (_: Throwable) {
                }
                resetInternal(ctx)
            }
        }, 2600L)
    }

    @Synchronized
    fun resetInternal(ctx: Context? = appContext) {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        state = State.IDLE
        statusDetail = ""
        lastError = ""
        activeLabel = ""
        connectedAtMs = 0L
        connectStartedAtMs = 0L
        totalIn = 0L
        totalOut = 0L
        try {
            ctx?.getSharedPreferences(prefsName, Context.MODE_PRIVATE)?.edit()?.remove(prefLabel)?.apply()
        } catch (_: Throwable) {
        }
        notifyState()
    }

    // ── VpnStatus callbacks ────────────────────────────────────────────

    override fun updateState(
        newState: String?,
        logmessage: String?,
        localizedResId: Int,
        level: ConnectionStatus?,
        intent: Intent?
    ) {
        val msg = logmessage?.trim().orEmpty()
        val rawState = newState?.trim().orEmpty()
        if (msg.isNotEmpty()) statusDetail = msg

        // v1.26: 엔진 콜백 상태를 AppLog 에 명확히 남긴다(CONNECTED / AUTH_FAILED / EXITING·NOPROCESS / 주요 에러).
        val changed = level != lastLoggedLevel || rawState != lastLoggedRawState
        if (changed) {
            lastLoggedLevel = level
            lastLoggedRawState = rawState
            lastLoggedMessage = msg
            val detail = buildString {
                append("state=").append(rawState.ifEmpty { "?" })
                append(" level=").append(level?.name ?: "null")
                if (msg.isNotEmpty()) append(" msg=").append(msg.take(160))
            }
            when (level) {
                ConnectionStatus.LEVEL_CONNECTED -> AppLog.i("openvpn", "CONNECTED — $detail")
                ConnectionStatus.LEVEL_AUTH_FAILED -> AppLog.e("openvpn", "AUTH_FAILED — $detail")
                ConnectionStatus.LEVEL_NONETWORK -> AppLog.e("openvpn", "NONETWORK — $detail")
                ConnectionStatus.LEVEL_NOTCONNECTED -> AppLog.i("openvpn", "EXITING/NOPROCESS(NOTCONNECTED) — $detail")
                ConnectionStatus.LEVEL_START -> AppLog.i("openvpn", "START — $detail")
                ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED -> AppLog.i("openvpn", "CONNECTING_SERVER_REPLIED — $detail")
                ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET -> AppLog.i("openvpn", "CONNECTING_NO_SERVER_REPLY_YET — $detail")
                ConnectionStatus.LEVEL_VPNPAUSED -> AppLog.i("openvpn", "VPNPAUSED — $detail")
                ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT -> AppLog.e("openvpn", "WAITING_FOR_USER_INPUT — $detail")
                else -> AppLog.i("openvpn", "STATE — $detail")
            }
        } else if (msg.isNotEmpty() && msg != lastLoggedMessage) {
            lastLoggedMessage = msg
            val isExit = rawState.equals("EXITING", true) || rawState.equals("NOPROCESS", true)
            if (isExit) AppLog.i("openvpn", "EXITING/NOPROCESS — state=$rawState msg=${msg.take(160)}")
            else AppLog.i("openvpn", "상세(state=$rawState level=${level?.name ?: "null"}): ${msg.take(160)}")
        }

        when (level) {
            ConnectionStatus.LEVEL_CONNECTED -> {
                // 끊는 중에 엔진이 뒤늦게 CONNECTED 를 보내도 다시 연결됨으로 되돌리지 않는다.
                if (state != State.DISCONNECTING) {
                    lastError = ""
                    if (connectedAtMs <= 0L) connectedAtMs = System.currentTimeMillis()
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    setState(State.CONNECTED)
                }
            }
            ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED,
            ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET,
            ConnectionStatus.LEVEL_START -> {
                if (state != State.DISCONNECTING) setState(State.CONNECTING)
            }
            ConnectionStatus.LEVEL_AUTH_FAILED -> {
                if (state != State.DISCONNECTING) {
                    lastError = msg.ifEmpty { "OpenVPN 인증 실패" }
                    setState(State.FAILED)
                }
            }
            ConnectionStatus.LEVEL_NONETWORK -> {
                if (state != State.DISCONNECTING) {
                    lastError = msg.ifEmpty { "네트워크 연결 없음" }
                    setState(State.FAILED)
                }
            }
            ConnectionStatus.LEVEL_VPNPAUSED -> {
                if (state == State.CONNECTED) setState(State.CONNECTING)
            }
            ConnectionStatus.LEVEL_NOTCONNECTED -> {
                when (state) {
                    State.CONNECTED, State.DISCONNECTING -> setState(State.IDLE)
                    State.CONNECTING -> {
                        // 연결 시작 직후 엔진이 보내는 초기 NOTCONNECTED 는 무시.
                        if (connectStartedAtMs > 0L && System.currentTimeMillis() - connectStartedAtMs > 2000L) {
                            lastError = msg.ifEmpty { "OpenVPN 서버가 연결을 끊었습니다" }
                            setState(State.FAILED)
                        }
                    }
                    else -> {}
                }
            }
            else -> {}
        }
    }

    override fun setConnectedVPN(uuid: String?) {}

    override fun updateByteCount(inBytes: Long, outBytes: Long, diffIn: Long, diffOut: Long) {
        totalIn = inBytes
        totalOut = outBytes
    }
}
