package com.myinternet.share

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.TransitionDrawable
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.integration.android.IntentResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class MainActivity : LifecycleActivity() {
    private lateinit var hostEt: EditText
    // v1.34: 서버 IP 자동 찾기 버튼·중복 실행 방지
    private lateinit var btnFindHost: Button
    private val findingHost = java.util.concurrent.atomic.AtomicBoolean(false)
    private lateinit var btnServer: Button
    private lateinit var btnClientUdp: Button
    private lateinit var btnClientTcp: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnHeaderDisconnect: Button
    private lateinit var btnScan: Button

    // ── 차단 우회용 임시 OpenVPN ─────────────────────────────────────
    private var tvTempVpnStatus: TextView? = null
    private var btnTempVpnAuto: Button? = null
    private var btnTempVpnList: Button? = null
    private var btnTempVpnStop: Button? = null
    private var btnTempVpnNext: Button? = null
    private var tempCheckUrlEt: EditText? = null
    private var swTempExcludeKr: Switch? = null
    private var swTempPreferUs: Switch? = null
    @Volatile private var tempCandidates: List<ServerProbe> = emptyList()
    @Volatile private var tempCandidatesEmptyNote: String = ""
    private val tempAutoRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val tempAutoCancel = java.util.concurrent.atomic.AtomicBoolean(false)
    private val tempManualCheckRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val tempBlockedIps = java.util.concurrent.CopyOnWriteArraySet<String>()
    @Volatile private var tempProgressText = ""
    @Volatile private var tempLastError = ""
    @Volatile private var pendingTempServer: VpnGateServer? = null
    @Volatile private var tempCurrentServerIp: String = ""
    @Volatile private var tempPermissionDenied: Boolean = false
    @Volatile private var tempCheckBadge: String = ""
    @Volatile private var tempCheckBlocked: Boolean = false
    @Volatile private var tempLastCheckConnAt: Long = 0L
    private val openVpnListener: () -> Unit = {
        lifecycleScope.launch(Dispatchers.Main.immediate) {
            if (isFinishing || isDestroyed) return@launch
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                refresh()
                syncTempOpenVpnCard()
                syncOpenVpnHeroOnTransition()
            }
            // VPN 상태 전이에 따른 페일오버·사이트 확인은 화면이 백그라운드여도 이어져야 한다.
            onOpenVpnStateChanged()
        }
    }
    private lateinit var btnExitApp: Button
    private lateinit var btnLocalGuard: Button
    private lateinit var qrView: ImageView

    // ── 히어로(상태) 카드 ──────────────────────────────────────────────
    private lateinit var heroCard: LinearLayout
    private lateinit var heroDot: View
    private lateinit var tvState: TextView
    private lateinit var tvStateSub: TextView
    private lateinit var tvModeChip: TextView
    private lateinit var tvProfileChip: TextView
    private lateinit var tvDown: TextView
    private lateinit var tvUp: TextView
    private lateinit var tvPing: TextView
    private lateinit var tvSession: TextView
    private lateinit var tvRecentEvent: TextView
    private lateinit var tvTotal: TextView
    private var heroBaseDrawable: Drawable? = null
    private var statePulse: ObjectAnimator? = null
    @Volatile private var heroTone: HeroTone = HeroTone.IDLE
    private var advancedBody: LinearLayout? = null
    private var advancedArrow: TextView? = null

    // ── v1.31: 하단 탭 · 다크 글래스 대시보드 · 분할 터널 · DoH · 자동 복구 ──
    private var pageConnect: ScrollView? = null
    private var pageBypass: ScrollView? = null
    private var pageProtect: ScrollView? = null
    private val tabItems = ArrayList<TabItem>()
    private var currentTab = 0
    private var tvDashboardSummary: TextView? = null
    private var tvDashboardFast: TextView? = null
    private var dashboardFavBox: LinearLayout? = null
    private var tvDashboardEmpty: TextView? = null
    private var tvDashboardFavChip: TextView? = null
    private var btnDashboardAction: Button? = null
    private var tvSplitSummary: TextView? = null
    private var tvSplitChip: TextView? = null
    private var tvDohStatus: TextView? = null
    private var swAutoReconnect: Switch? = null
    private var swAutoFailover: Switch? = null
    private var tempWasConnected = false
    private var tempFailoverAttempts = 0
    private var tempLastFailoverAt = 0L
    private var tempSuppressFailover = false
    private var dashboardSignature = ""

    // ── v1.30: 화면 고급화용 칩·토큰 ──────────────────────────────────
    private var tvTempChip: TextView? = null
    private var tvTempGradeCounts: TextView? = null
    private var tvFwChip: TextView? = null
    private var tvXrayChip: TextView? = null
    private val featureChips = HashMap<String, TextView>()
    /** 임시 OpenVPN 예약 연결 취소 토큰(끊기 직후 뒤늦은 연결 방지). */
    private val tempConnectSeq = RequestGate()
    @Volatile private var pendingTempSeq: Int = 0
    @Volatile private var tempConnectPending = false
    /** 모드 전환·방화벽 재적용처럼 잠시 뒤 다시 시작하는 VPN 작업의 취소 토큰. */
    private val vpnStartGate = RequestGate()
    @Volatile private var pendingVpnStart = false
    private var tempDialogFilter: TempGradeFilter = TempGradeFilter.ALL

    private var firewallStatusTv: TextView? = null
    private var swFirewallMain: Switch? = null
    private var btnUsageAccessMain: Button? = null
    private var btnBatteryOptMain: Button? = null
    private var suppressFwSwitch = false
    private var promptedBattery = false
    private var promptedUsage = false
    private var resumeCheckPending = false
    private var adblockStatusTv: TextView? = null
    private var dnsStatusTv: TextView? = null
    private var xrayStatusTv: TextView? = null
    private var xrayGuardTv: TextView? = null
    private var xrayProfileTv: TextView? = null
    private var btnXrayToggle: Button? = null

    private var lastQr = ""
    private var isConnecting = false
    private var selectedMode = "udp"
    private var btnWg: Button? = null
    private var wgConfEt: EditText? = null
    private var btnWgStop: Button? = null
    private var pendingHost = ""
    private var pendingNetwork: android.net.Network? = null

    private var lastTx = 0L
    private var lastRx = 0L
    private var lastLatencyProbeAt = 0L
    private val latencyProbing = java.util.concurrent.atomic.AtomicBoolean(false)
    /** v1.41: 연결 시도 15초 타임아웃 (Handler Runnable 대신 lifecycleScope Job). */
    private var connectTimeoutJob: Job? = null
    /** v1.32: [연결 끊기]→앱 종료 시퀀스가 이미 시작됐는가(중복 예약 방지). */
    @Volatile private var appExitStarted = false

    private fun scheduleConnectTimeout() {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = lifecycleScope.launch(Dispatchers.Main) {
            delay(15_000L)
            if (!isFinishing && !isDestroyed && isConnecting) {
                isConnecting = false
                updateStatus("연결 시간 초과", "다시 시도해 주세요", Color.RED)
                refresh()
            }
        }
    }

    private fun cancelConnectTimeout() {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupSystemBars()
        OpenVpnController.init(this)
        OpenVpnController.addStateListener(openVpnListener)
        SplitTunnelManager.prefetchInstalledAppsAsync(this)
        requestNecessaryPermissions()
        buildPremiumUI()
        // v1.30: 화면 회전 등으로 다시 만들어질 때 사용자가 넣은 값·권한 대기 호스트를 복원한다.
        if (savedInstanceState != null) {
            savedInstanceState.getString("host")?.let { if (it.isNotBlank()) hostEt.setText(it) }
            savedInstanceState.getString("check_url")?.let { if (it.isNotBlank()) tempCheckUrlEt?.setText(it) }
            savedInstanceState.getString("pending_host")?.let { pendingHost = it }
            savedInstanceState.getBoolean("is_connecting").let { if (it) isConnecting = true }
            if (isConnecting) {
                // 회전 직후 결과가 안 돌아와도 '연결 중' 에 갇히지 않게 기존 타임아웃을 다시 건다.
                scheduleConnectTimeout()
            }
        }
        startStatsUpdater()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        try {
            if (this::hostEt.isInitialized) outState.putString("host", hostEt.text?.toString() ?: "")
            tempCheckUrlEt?.text?.toString()?.let { outState.putString("check_url", it) }
            outState.putString("pending_host", pendingHost)
            outState.putBoolean("is_connecting", isConnecting)
        } catch (_: Throwable) {
        }
    }

    /** v1.30: 어두운 헤더·밝은 본문에 맞춘 시스템 바 색·아이콘 명암. */
    @Suppress("DEPRECATION")
    private fun setupSystemBars() {
        try {
            window.statusBarColor = UiTheme.NAV_TOP
            window.navigationBarColor = UiTheme.NAV_BOTTOM
            var flags = window.decorView.systemUiVisibility
            flags = flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            flags = flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            window.decorView.systemUiVisibility = flags
        } catch (_: Throwable) {
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // v1.31: 다른 탭에 있을 때는 뒤로가기로 연결 탭으로 돌아온다.
        if (currentTab != 0) {
            selectTab(0)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onResume() {
        super.onResume()

        if (!BraveVPNService.running) {
            val detected = NetUtil.serverHost(this)
            if (hostEt.text.toString().isBlank() ||
                hostEt.text.toString() == NetUtil.FALLBACK
            ) {
                hostEt.setText(detected)
            }
        }
        syncFirewallCard()
        refresh()
        if (resumeCheckPending) {
            resumeCheckPending = false
            launchUiDelayed(300) { checkAndPromptSystemPermissions() }
        }
    }

    override fun onPause() {
        // 백그라운드에서는 상태 점 점멸을 멈춰 배터리를 아낀다(재개 시 refresh 가 다시 켬).
        try { statePulse?.cancel() } catch (_: Throwable) {}
        if (this::heroDot.isInitialized) heroDot.alpha = 1f
        super.onPause()
    }

    private fun requestNecessaryPermissions() {
        val perms = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= 33) {
            perms += Manifest.permission.POST_NOTIFICATIONS
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }

        perms += Manifest.permission.CAMERA
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
        } else {
            launchUiDelayed(350) { checkAndPromptSystemPermissions() }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            launchUiDelayed(350) { checkAndPromptSystemPermissions() }
        }
    }

    private fun checkAndPromptSystemPermissions() {
        if (isFinishing || isDestroyed) return
        val needBattery = !ForegroundAppTracker.isBatteryOptimizationIgnored(this) && !promptedBattery
        val needUsage = !ForegroundAppTracker.hasUsageAccess(this) && !promptedUsage
        if (!needBattery && !needUsage) return

        val lines = mutableListOf<String>()
        if (needBattery) {
            lines += "• 배터리 최적화 제외(제한 없음): 화면이 꺼지거나 대기 중에도 VPN·핫스팟·DNS가 끊기지 않습니다."
        }
        if (needUsage) {
            lines += "• 사용 정보 접근 권한: 백그라운드 차단(실행 중만 허용) 방화벽이 현재 앱을 판별하는 데 필요합니다."
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("필수 시스템 설정 안내")
            .setMessage(lines.joinToString("\n\n"))

        when {
            needBattery && needUsage -> {
                builder.setPositiveButton("배터리 최적화 설정") { _, _ ->
                    promptedBattery = true
                    resumeCheckPending = true
                    ForegroundAppTracker.openBatteryOptimizationSettings(this)
                }
                builder.setNeutralButton("사용 정보 권한 설정") { _, _ ->
                    promptedUsage = true
                    resumeCheckPending = true
                    ForegroundAppTracker.openUsageAccessSettings(this)
                }
                builder.setNegativeButton("나중에") { _, _ ->
                    promptedBattery = true
                    promptedUsage = true
                }
            }
            needBattery -> {
                builder.setPositiveButton("배터리 최적화 제외 설정") { _, _ ->
                    promptedBattery = true
                    ForegroundAppTracker.openBatteryOptimizationSettings(this)
                }
                builder.setNegativeButton("나중에") { _, _ ->
                    promptedBattery = true
                }
            }
            else -> {
                builder.setPositiveButton("사용 정보 권한 설정") { _, _ ->
                    promptedUsage = true
                    ForegroundAppTracker.openUsageAccessSettings(this)
                }
                builder.setNegativeButton("나중에") { _, _ ->
                    promptedUsage = true
                }
            }
        }
        builder.setOnCancelListener {
            promptedBattery = true
            promptedUsage = true
        }
        builder.show()
    }

    private fun buildPremiumUI() {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG)
        }
        // 다크 글래스 고정 헤더: 스크롤해도 우측 상단 [연결 끊기] 버튼이 항상 보인다.
        val headerWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(UiKit.gradient(this@MainActivity, UiTheme.navGradient(), 0f))
            elevation = UiKit.dp(this@MainActivity, 6f).toFloat()
            setPadding(
                UiKit.dp(this@MainActivity, 16f), UiKit.dp(this@MainActivity, 10f),
                UiKit.dp(this@MainActivity, 16f), UiKit.dp(this@MainActivity, 10f)
            )
        }
        headerWrap.addView(buildHeaderRow())

        fun pageRoot(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG)
            setPadding(
                UiKit.dp(this@MainActivity, 16f), UiKit.dp(this@MainActivity, 8f),
                UiKit.dp(this@MainActivity, 16f), UiKit.dp(this@MainActivity, 28f)
            )
        }

        fun pageScroll(root: LinearLayout): ScrollView = ScrollView(this).apply {
            addView(root)
            isFillViewport = true
            visibility = View.GONE
        }

        // ── 탭 1: 연결 — 히어로 HUD · 이 폰 보호 VPN · 서버 대시보드 · 핫스팟 클라이언트 ──
        val connectRoot = pageRoot()
        connectRoot.addView(buildHeroCard(), LinearLayout.LayoutParams(-1, -2))

        btnLocalGuard = UiKit.gradientButton(
            this, "이 폰 보호 VPN 켜기",
            intArrayOf(UiTheme.ACCENT_DARK, UiTheme.ACCENT),
            heightDp = 56f, sizeSp = 15f, radiusDp = 18f, elevationDp = 4f
        ).apply {
            setOnClickListener { toggleLocalGuard() }
        }
        connectRoot.addView(btnLocalGuard, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 56f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 14f)
        })

        // v1.31: 즐겨찾기 핀 고정 + 국가/속도/핑 실시간 서버 대시보드(다크 글래스)
        connectRoot.addView(buildDashboardCard(), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 14f)
        })

        // ── 핫스팟 클라이언트 연결(데이터 폰을 거쳐 나가기) ────────────────
        connectRoot.addView(
            UiKit.sectionHeader(this, "데이터 폰(핫스팟)을 거쳐 연결", topDp = 20f),
            LinearLayout.LayoutParams(-1, -2)
        )

        hostEt = EditText(this).apply {
            hint = "서버 IP (보통 자동)"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13f
            setSingleLine(true)
            setText(NetUtil.serverHost(this@MainActivity))
            setTextColor(UiKit.INK)
            setHintTextColor(UiKit.INK_FAINT)
            setBackground(UiKit.rounded(this@MainActivity, 14f, UiKit.SURFACE, 1f, UiKit.BORDER))
            elevation = UiKit.dp(this@MainActivity, 1f).toFloat()
            setPadding(UiKit.dp(this@MainActivity, 14f), UiKit.dp(this@MainActivity, 10f),
                UiKit.dp(this@MainActivity, 14f), UiKit.dp(this@MainActivity, 10f))
        }
        // v1.34: 주소 입력칸 옆 [자동 찾기] 버튼 — 매번 바뀌는 핫스팟 서버 IP 를 찾아 채운다.
        val hostRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hostRow.addView(hostEt, LinearLayout.LayoutParams(0, UiKit.dp(this, 46f), 1f))
        btnFindHost = UiKit.button(this, "자동 찾기", 0xFF00838F.toInt(), heightDp = 46f, sizeSp = 13f).apply {
            minWidth = 0
            minimumWidth = 0
            setPadding(UiKit.dp(this@MainActivity, 14f), 0, UiKit.dp(this@MainActivity, 14f), 0)
            setOnClickListener { autoFindServerHost() }
        }
        hostRow.addView(btnFindHost, LinearLayout.LayoutParams(-2, UiKit.dp(this, 46f)).apply {
            leftMargin = UiKit.dp(this@MainActivity, 8f)
        })
        connectRoot.addView(hostRow, LinearLayout.LayoutParams(-1, -2))

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnClientUdp = UiKit.button(this, "UDP · 게임용", UiKit.OK, heightDp = 48f).apply {
            setOnClickListener { connectClientMode("udp") }
        }
        btnClientTcp = UiKit.button(this, "TCP · 웹·쇼핑용", 0xFF00838F.toInt(), heightDp = 48f).apply {
            setOnClickListener { connectClientMode("tcp") }
        }
        modeRow.addView(btnClientUdp, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 48f), 1f).apply {
            rightMargin = UiKit.dp(this@MainActivity, 5f)
        })
        modeRow.addView(btnClientTcp, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 48f), 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 5f)
        })
        connectRoot.addView(modeRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })

        btnDisconnect = UiKit.button(this, "연결 해제", 0xFFF7E9E9.toInt(), UiKit.FAIL, heightDp = 44f, sizeSp = 13f).apply {
            setOnClickListener {
                if (BraveVPNService.running || isConnecting) {
                    stopClientSafely()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "현재 연결된 VPN이 없습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        connectRoot.addView(btnDisconnect, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 44f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })
        val connectScroll = pageScroll(connectRoot)

        // ── 탭 2: 우회 — 내장 우회 · 임시 OpenVPN ──────────────────────────
        val bypassRoot = pageRoot()
        bypassRoot.addView(UiKit.sectionHeader(this, "중국 우회", topDp = 4f), LinearLayout.LayoutParams(-1, -2))
        bypassRoot.addView(buildEmbeddedXrayCard(), LinearLayout.LayoutParams(-1, -2))
        bypassRoot.addView(
            UiKit.sectionHeader(this, "차단 우회용 임시 OPENVPN", topDp = 16f),
            LinearLayout.LayoutParams(-1, -2)
        )
        bypassRoot.addView(buildTempOpenVpnCard(), LinearLayout.LayoutParams(-1, -2))
        val bypassScroll = pageScroll(bypassRoot)

        // ── 탭 3: 보호 — 방화벽 · DNS/DoH · 광고차단 · 분할 터널 · 자동 복구 · 고급 ──
        val protectRoot = pageRoot()
        protectRoot.addView(UiKit.sectionHeader(this, "보호 기능", topDp = 4f), LinearLayout.LayoutParams(-1, -2))
        addProtectionCards(protectRoot)
        addUtilRow(protectRoot)
        addAdvancedSection(protectRoot)
        addHintBlock(protectRoot)
        val protectScroll = pageScroll(protectRoot)

        pageConnect = connectScroll
        pageBypass = bypassScroll
        pageProtect = protectScroll
        val pageHost = FrameLayout(this).apply {
            addView(connectScroll)
            addView(bypassScroll)
            addView(protectScroll)
        }

        outer.addView(headerWrap, LinearLayout.LayoutParams(-1, -2))
        outer.addView(pageHost, LinearLayout.LayoutParams(-1, 0, 1f))
        outer.addView(buildBottomTabBar(), LinearLayout.LayoutParams(-1, -2))
        setContentView(outer)

        selectTab(0, animate = false)
        refresh()
        syncTempOpenVpnCard()
    }

    /** v1.31: 하단 금유리 탭바(연결 · 우회 · 보호). */
    private fun buildBottomTabBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackground(UiKit.gradient(this@MainActivity, UiTheme.navGradient(), 0f, 1f, 0x33FFFFFF))
            elevation = UiKit.dp(this@MainActivity, 12f).toFloat()
            setPadding(UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f))
        }
        val specs = listOf(
            Triple("◉", "연결", 0),
            Triple("✦", "우회", 1),
            Triple("⛨", "보호", 2)
        )
        tabItems.clear()
        for ((glyph, label, index) in specs) {
            val icon = UiKit.text(this, glyph, 18f, UiTheme.NAV_TEXT, bold = true).apply { gravity = Gravity.CENTER }
            val text = UiKit.text(this, label, 11f, UiTheme.NAV_TEXT, bold = true).apply { gravity = Gravity.CENTER }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(UiKit.dp(this@MainActivity, 4f), UiKit.dp(this@MainActivity, 6f), UiKit.dp(this@MainActivity, 4f), UiKit.dp(this@MainActivity, 6f))
                setOnClickListener { selectTab(index) }
            }
            box.addView(icon)
            box.addView(text, LinearLayout.LayoutParams(-2, -2).apply { topMargin = UiKit.dp(this@MainActivity, 2f) })
            tabItems.add(TabItem(box, icon, text))
            val lp = LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 54f), 1f)
            if (index > 0) lp.leftMargin = UiKit.dp(this@MainActivity, 6f)
            if (index < specs.size - 1) lp.rightMargin = UiKit.dp(this@MainActivity, 6f)
            bar.addView(box, lp)
        }
        return bar
    }

    private fun selectTab(index: Int, animate: Boolean = true) {
        currentTab = index
        val pages = listOf(pageConnect, pageBypass, pageProtect)
        for ((i, page) in pages.withIndex()) {
            val p = page ?: continue
            try { p.animate().cancel() } catch (_: Throwable) {}
            if (i == index) {
                p.visibility = View.VISIBLE
                if (animate) {
                    p.alpha = 0f
                    p.animate().alpha(1f).setDuration(180L).start()
                } else {
                    p.alpha = 1f
                }
            } else {
                p.visibility = View.GONE
            }
        }
        for ((i, item) in tabItems.withIndex()) {
            val active = i == index
            if (active) {
                item.box.background = UiKit.withRipple(this, UiKit.gradient(this, UiTheme.navActiveGradient(), 16f, 1f, 0x40FFFFFF))
                item.box.elevation = UiKit.dp(this, 2f).toFloat()
                item.icon.setTextColor(Color.WHITE)
                item.label.setTextColor(Color.WHITE)
            } else {
                item.box.background = UiKit.withRipple(this, UiKit.rounded(this, 16f, 0x00000000))
                item.box.elevation = 0f
                item.icon.setTextColor(UiTheme.NAV_TEXT)
                item.label.setTextColor(UiTheme.NAV_TEXT)
            }
        }
    }

    /** v1.31: 즐겨찾기 핀 고정 + 국가/속도/핑 실시간 대시보드(다크 글래스). */
    private fun buildDashboardCard(): LinearLayout {
        val card = UiKit.glassCard(this, radiusDp = 20f, paddingDp = 15f, elevationDp = 7f)

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            UiKit.text(this, "⚡ 서버 대시보드", 14f, UiTheme.GLASS_TEXT, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        tvDashboardFavChip = UiKit.chip(this, "★ 0", UiTheme.GLASS_TEXT, 0x33000000, 0x40FFFFFF)
        titleRow.addView(tvDashboardFavChip)
        card.addView(titleRow)

        card.addView(UiKit.text(
            this,
            "즐겨찾기 서버는 맨 위에 고정 · 국가·속도·핑을 실시간으로 요약합니다",
            11f, UiTheme.GLASS_TEXT_DIM
        ).apply { setPadding(0, UiKit.dp(this@MainActivity, 5f), 0, UiKit.dp(this@MainActivity, 8f)) })

        // 국가별 요약 + 가장 빠른 후보
        val summaryPanel = UiKit.glassInner(this, 14f).apply {
            setPadding(UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 10f))
        }
        tvDashboardSummary = UiKit.text(this, "국가 —", 12f, UiTheme.GLASS_TEXT, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        tvDashboardFast = UiKit.text(this, "가장 빠른 후보 —", 11f, UiTheme.GLASS_TEXT_DIM, mono = false).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        summaryPanel.addView(tvDashboardSummary)
        summaryPanel.addView(tvDashboardFast)
        card.addView(summaryPanel, LinearLayout.LayoutParams(-1, -2))

        dashboardFavBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiKit.dp(this@MainActivity, 6f), 0, 0)
        }
        card.addView(dashboardFavBox, LinearLayout.LayoutParams(-1, -2))

        tvDashboardEmpty = UiKit.text(
            this,
            "아직 후보가 없습니다 · [우회] 탭에서 열리는 서버를 찾으면 여기에 국가·속도·핑이 표시됩니다.",
            11f, UiTheme.GLASS_TEXT_DIM
        ).apply { setPadding(0, UiKit.dp(this@MainActivity, 6f), 0, 0) }
        card.addView(tvDashboardEmpty, LinearLayout.LayoutParams(-1, -2))

        btnDashboardAction = UiKit.button(
            this, "후보 찾기 · 목록 보기", 0x33000000, Color.WHITE, heightDp = 38f, sizeSp = 12f, bold = false
        ).apply {
            setBackground(UiKit.withRipple(this@MainActivity, UiKit.rounded(this@MainActivity, 12f, 0x33000000, 1f, 0x40FFFFFF)))
            setOnClickListener {
                if (tempCandidates.isEmpty()) startTempVpnAuto() else showTempCandidatesDialog()
            }
        }
        card.addView(btnDashboardAction, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 38f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })
        syncDashboard()
        return card
    }

    private fun syncDashboard() {
        val summaryTv = tvDashboardSummary ?: return
        val excludeKr = loadTempExcludeKr()
        val list = preferredCandidates().filterNot { excludeKr && VpnGateSelector.isKorean(it.server) }
        val favorites = FavoriteServersStore.all(this)
        val sig = list.joinToString(",") { it.server.id } + "|" + favorites.sorted().joinToString(",") + "|" + excludeKr
        if (sig == dashboardSignature) return
        dashboardSignature = sig
        val favProbes = ServerDashboard.favoriteProbes(list, favorites)
        tvDashboardFavChip?.let { chip ->
            UiKit.repaintChip(chip, "★ ${favProbes.size}", UiTheme.GLASS_TEXT, 0x33000000, 0x40FFFFFF)
        }
        if (list.isEmpty()) {
            summaryTv.text = "국가 —"
            tvDashboardFast?.text = "가장 빠른 후보 —"
            dashboardFavBox?.removeAllViews()
            tvDashboardEmpty?.visibility = View.VISIBLE
            btnDashboardAction?.text = "열리는 서버 자동 찾기"
            return
        }
        val dash = ServerDashboard.summary(list, favorites)
        summaryTv.text = "국가 ${dash.countryCount}개국 · 후보 ${dash.total}개 · ${ServerDashboard.countrySummary(list, 4)}"
        tvDashboardFast?.text = dash.fastest?.let { "가장 빠른 후보 · " + ServerDashboard.probeLine(it) } ?: "가장 빠른 후보 —"
        btnDashboardAction?.text = "후보 목록 보기 (${list.size}개)"

        val box = dashboardFavBox
        box?.removeAllViews()
        tvDashboardEmpty?.visibility = if (favProbes.isEmpty()) View.VISIBLE else View.GONE
        if (favProbes.isEmpty()) {
            tvDashboardEmpty?.text = "★ 즐겨찾기한 서버가 없습니다 · 후보 목록에서 ☆ 를 눌러 고정하세요."
        } else {
            tvDashboardEmpty?.text = ""
            for (p in favProbes.take(4)) {
                val row = UiKit.text(this, ServerDashboard.favoriteRow(p), 11f, UiTheme.GLASS_TEXT, mono = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, UiKit.dp(this@MainActivity, 4f))
                    setOnClickListener {
                        tempCheckBadge = ""
                        tempCheckBlocked = false
                        requestTempOpenVpnConnect(p.server)
                    }
                }
                box?.addView(row)
            }
            if (favProbes.size > 4) {
                box?.addView(UiKit.text(this, "+ ${favProbes.size - 4}개 더 · 후보 목록에서 보기", 10f, UiTheme.GLASS_TEXT_DIM))
            }
        }
    }

    private class TabItem(val box: LinearLayout, val icon: TextView, val label: TextView)


    private fun buildHeaderRow(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(UiKit.dot(this@MainActivity, 10f, 0xFF4DD0C8.toInt()), LinearLayout.LayoutParams(
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 10f)
            ).apply { rightMargin = UiKit.dp(this@MainActivity, 8f) })
            addView(UiKit.text(this@MainActivity, "MyInternet", 20f, Color.WHITE, bold = true).apply {
                letterSpacing = 0.01f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            btnHeaderDisconnect = Button(this@MainActivity).apply {
                text = "연결 끊기"
                textSize = 12f
                isAllCaps = false
                setTypeface(null, Typeface.BOLD)
                minHeight = 0
                minimumHeight = 0
                stateListAnimator = null
                setPadding(UiKit.dp(this@MainActivity, 12f), 0, UiKit.dp(this@MainActivity, 12f), 0)
                setBackground(UiKit.withRipple(this@MainActivity, UiKit.rounded(this@MainActivity, 13f, 0x26FFFFFF, 1f, 0x40FFFFFF)))
                setTextColor(0xBFF3FFFFFF.toInt())
                isEnabled = false
                setOnClickListener { disconnectAllConnections() }
            }
            addView(btnHeaderDisconnect, LinearLayout.LayoutParams(-2, UiKit.dp(this@MainActivity, 36f)).apply {
                rightMargin = UiKit.dp(this@MainActivity, 8f)
            })
            addView(UiKit.chip(this@MainActivity, "v" + appVersionName(), Color.WHITE, 0x26FFFFFF, 0x40FFFFFF))
        }
    }

    private fun appVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.44"
        } catch (_: Throwable) {
            "1.44"
        }
    }

    /**
     * 히어로 카드 — 지금 무슨 상태인지(연결/연결 중/꺼짐/오류), 어떤 프로필·모드인지,
     * 실시간 업/다운 속도와 지연시간을 한 장에 모은다.
     */
    private fun buildHeroCard(): LinearLayout {
        val initialGradient = UiKit.gradient(this@MainActivity, UiKit.HERO_COLORS, 22f, 1f, 0x1FFFFFFF)
        heroBaseDrawable = initialGradient
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(initialGradient)
            elevation = UiKit.dp(this@MainActivity, 8f).toFloat()
            setPadding(
                UiKit.dp(this@MainActivity, 20f), UiKit.dp(this@MainActivity, 18f),
                UiKit.dp(this@MainActivity, 20f), UiKit.dp(this@MainActivity, 16f)
            )
        }
        heroCard = card
        // v1.31: TransitionDrawable 로 그라디언트를 바꿔도 입체 그림자가 유지되게 둥근 외곽선을 고정한다.
        try {
            card.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, UiKit.dp(this@MainActivity, 22f).toFloat())
                }
            }
            card.clipToOutline = false
        } catch (_: Throwable) {
        }

        // 상태 점(연결 중엔 깜빡임) + 상태 제목
        val stateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroDot = UiKit.dot(this, 11f, UiTheme.dotColor(HeroTone.IDLE))
        tvState = UiKit.text(this, "○ 대기 중", 20f, Color.WHITE, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        stateRow.addView(heroDot)
        stateRow.addView(tvState, LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 9f)
        })
        tvStateSub = UiKit.text(this, "아래 버튼을 눌러 시작하세요", 12f, UiTheme.ON_GRADIENT_DIM).apply {
            setPadding(UiKit.dp(this@MainActivity, 20f), UiKit.dp(this@MainActivity, 5f), 0, 0)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }

        // 칩 줄 — 작은 화면에서도 잘리지 않게 가로 스크롤
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, UiKit.dp(this@MainActivity, 12f), 0, 0)
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        // 어두운 반투명 배경 + 얇은 흰 보더 — 밝은 그라디언트 끝(초록·주황·파랑) 위에서도 흰 글씨 대비 4.5:1 이상.
        tvModeChip = UiKit.chip(this, "꺼짐", Color.WHITE, UiTheme.HERO_CHIP_BG, 0x40FFFFFF)
        tvProfileChip = UiKit.chip(this, "프로필 없음", Color.WHITE, UiTheme.HERO_CHIP_BG, 0x40FFFFFF)
        tvProfileChip.maxWidth = UiKit.dp(this@MainActivity, 220f)
        chipRow.addView(tvModeChip)
        chipRow.addView(tvProfileChip, LinearLayout.LayoutParams(-2, -2).apply {
            leftMargin = UiKit.dp(this@MainActivity, 6f)
        })
        chipScroll.addView(chipRow, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(this@MainActivity, 2f), 0, 0)
        }
        val (downCol, downValue) = UiKit.metricColumn(this, "다운로드")
        val (upCol, upValue) = UiKit.metricColumn(this, "업로드")
        val (pingCol, pingValue) = UiKit.metricColumn(this, "지연")
        tvDown = downValue
        tvUp = upValue
        tvPing = pingValue
        metrics.addView(downCol, LinearLayout.LayoutParams(0, -2, 1f))
        metrics.addView(upCol, LinearLayout.LayoutParams(0, -2, 1f))
        metrics.addView(pingCol, LinearLayout.LayoutParams(0, -2, 1f))

        tvSession = UiKit.text(this, "세션 —", 10f, UiTheme.ON_GRADIENT_FAINT).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 10f), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        // v1.31: 누적 전송량 + 연결 헬스 HUD 한 줄
        tvTotal = UiKit.text(this, "누적 ↓ 0 B · ↑ 0 B", 10f, UiTheme.ON_GRADIENT_FAINT).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        // v1.30: 최근 성공/실패 이유를 한 줄로 — 상태 배너 아래에 바로 보인다.
        tvRecentEvent = UiKit.text(this, "최근 이벤트 없음", 10f, UiTheme.ON_GRADIENT_FAINT).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 7f), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(this@MainActivity, 14f), 0, 0)
        }
        val logBtn = heroAction("로그") { startActivity(Intent(this@MainActivity, LogActivity::class.java)) }
        val diagBtn = heroAction("진단") { showDiagnosticsDialog() }
        val testBtn = heroAction("연결 테스트") { runTest(hostEt.text.toString().trim()) }
        actionRow.addView(logBtn, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 38f), 1f).apply {
            rightMargin = UiKit.dp(this@MainActivity, 6f)
        })
        actionRow.addView(diagBtn, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 38f), 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 3f)
            rightMargin = UiKit.dp(this@MainActivity, 3f)
        })
        actionRow.addView(testBtn, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 38f), 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 6f)
        })

        // v1.31: 실시간 트래픽 HUD — 반투명 다크 글래스 패널 안에 속도·지연·세션·전송량
        val hudPanel = UiKit.glassInner(this, 16f).apply {
            setPadding(
                UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 9f),
                UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 10f)
            )
            addView(metrics)
            addView(tvSession)
            addView(tvTotal)
        }

        card.addView(stateRow)
        card.addView(tvStateSub)
        card.addView(chipScroll)
        card.addView(hudPanel, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 12f)
        })
        card.addView(tvRecentEvent)
        card.addView(actionRow)
        return card
    }

    private fun heroAction(label: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            stateListAnimator = null
            setBackground(UiKit.withRipple(this@MainActivity, UiKit.rounded(this@MainActivity, 12f, UiTheme.HERO_BUTTON_BG, 1f, 0x33FFFFFF)))
            minHeight = 0
            minimumHeight = 0
            setPadding(UiKit.dp(this@MainActivity, 4f), 0, UiKit.dp(this@MainActivity, 4f), 0)
            setOnClickListener { action() }
        }
    }

    /** 방화벽·광고차단·DNS 카드 묶음. */
    private fun addProtectionCards(root: LinearLayout) {
        val fwCard = UiKit.card(this, fill = UiKit.SURFACE)
        val fwSwitch = Switch(this).apply {
            text = "방화벽 (실행 중인 앱만 허용)"
            textSize = 14f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = FirewallManager.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressFwSwitch) return@setOnCheckedChangeListener
                FirewallManager.setEnabled(this@MainActivity, isChecked)
                syncFirewallCard()
                reapplyFirewallIfActive()
            }
        }
        swFirewallMain = fwSwitch
        tvFwChip = UiKit.chip(this, "꺼짐", UiKit.INK_DIM, UiTheme.CHIP_BG)
        val fwHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fwHeader.addView(fwSwitch, LinearLayout.LayoutParams(0, -2, 1f))
        fwHeader.addView(tvFwChip)
        val fwStatus = UiKit.text(this, FirewallManager.summaryText(this), 11f, UiKit.INK_DIM)
        fwStatus.setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, UiKit.dp(this@MainActivity, 8f))
        firewallStatusTv = fwStatus
        val usageBtn = UiKit.button(
            this, "백그라운드 정밀 차단 → 사용 정보 권한",
            0xFFFFF4E5.toInt(), 0xFF9A4E00.toInt(), sizeSp = 11f, heightDp = 38f, bold = false
        ).apply { setOnClickListener { ForegroundAppTracker.openUsageAccessSettings(this@MainActivity) } }
        btnUsageAccessMain = usageBtn
        val batteryBtn = UiKit.button(
            this, "배터리 최적화 제외 (끊김 방지)",
            0xFFFFF4E5.toInt(), 0xFF9A4E00.toInt(), sizeSp = 11f, heightDp = 38f, bold = false
        ).apply { setOnClickListener { ForegroundAppTracker.openBatteryOptimizationSettings(this@MainActivity) } }
        btnBatteryOptMain = batteryBtn
        val detailBtn = UiKit.button(
            this, "앱별 방화벽 상세 설정", 0xFF2B3A67.toInt(), heightDp = 42f, sizeSp = 12f
        ).apply {
            setOnClickListener {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this@MainActivity, FirewallActivity::class.java), 103)
            }
        }
        fwCard.addView(fwHeader)
        fwCard.addView(fwStatus)
        fwCard.addView(usageBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 38f)).apply {
            bottomMargin = UiKit.dp(this@MainActivity, 6f)
        })
        fwCard.addView(batteryBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 38f)).apply {
            bottomMargin = UiKit.dp(this@MainActivity, 6f)
        })
        fwCard.addView(detailBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 42f)))
        root.addView(fwCard, LinearLayout.LayoutParams(-1, -2))

        root.addView(buildToggleCard("DNS 보호 (DoH 암호화)",
            "켜면 암호화 DNS 로 질의합니다. 아래에서 Cloudflare·Google·AdGuard·Quad9·직접 설정 중 고르세요.", FeatureFlags.DNS_ENABLED),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(this@MainActivity, 10f) })

        // v1.31: DoH 프리셋 선택 카드
        val dohCard = UiKit.card(this, fill = UiKit.SURFACE)
        val dohHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dohHead.addView(
            UiKit.text(this, "DoH 서버 프리셋", 14f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        dohHead.addView(UiKit.chip(this, "커스텀 가능", UiTheme.VIOLET_FG, UiTheme.VIOLET_BG))
        tvDohStatus = UiKit.text(this, getDohStatusLine(), 11f, UiKit.INK_DIM).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 5f), 0, UiKit.dp(this@MainActivity, 8f))
        }
        val dohBtn = UiKit.button(
            this, "DoH 서버 변경 (Cloudflare · Google · AdGuard · Quad9 · 직접)",
            0xFFE7EDF4.toInt(), UiKit.ACCENT_DARK, heightDp = 40f, sizeSp = 11f
        ).apply { setOnClickListener { showDohPresetDialog() } }
        dohCard.addView(dohHead)
        dohCard.addView(tvDohStatus)
        dohCard.addView(dohBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 40f)))
        root.addView(dohCard, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })

        root.addView(buildToggleCard("광고·추적 차단 (AdGuard)",
            "광고/추적 도메인을 막습니다. 게임 도메인은 자동 허용.", FeatureFlags.ADBLOCK_ENABLED),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(this@MainActivity, 10f) })

        // v1.31: 앱별 분할 터널링 카드
        val splitCard = UiKit.card(this, fill = UiKit.SURFACE)
        val splitHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        splitHead.addView(
            UiKit.text(this, "분할 터널링 (앱별 우회 제외)", 14f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        tvSplitChip = UiKit.chip(this, "꺼짐", UiKit.INK_DIM, UiTheme.CHIP_BG)
        splitHead.addView(tvSplitChip)
        tvSplitSummary = UiKit.text(this, SplitTunnelManager.summaryText(this), 11f, UiKit.INK_DIM).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 5f), 0, UiKit.dp(this@MainActivity, 8f))
            maxLines = 3
        }
        val splitBtn = UiKit.button(
            this, "분할 터널링 설정 (앱 고르기 · 금융 앱 자동 제외)",
            0xFF2B3A67.toInt(), heightDp = 42f, sizeSp = 12f
        ).apply {
            setOnClickListener {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this@MainActivity, SplitTunnelActivity::class.java), REQ_SPLIT_TUNNEL)
            }
        }
        splitCard.addView(splitHead)
        splitCard.addView(tvSplitSummary)
        splitCard.addView(splitBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 42f)))
        root.addView(splitCard, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })

        // v1.31: 연결 끊김 자동 복구 · 서버 자동 페일오버 카드
        val autoCard = UiKit.card(this, fill = UiKit.SURFACE)
        autoCard.addView(UiKit.text(this, "연결 끊김 자동 복구", 14f, UiKit.INK, bold = true))
        swAutoReconnect = Switch(this).apply {
            text = "끊김 감지 시 자동 재연결 (이 폰 보호 VPN)"
            textSize = 13f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = ConnectionSettings.isAutoReconnect(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                ConnectionSettings.setAutoReconnect(this@MainActivity, checked)
                Toast.makeText(
                    this@MainActivity,
                    "자동 재연결 ${if (checked) "ON" else "OFF"}", Toast.LENGTH_SHORT
                ).show()
            }
        }
        swAutoFailover = Switch(this).apply {
            text = "끊김 시 다음 빠른 서버로 자동 전환 (임시 OpenVPN)"
            textSize = 13f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = ConnectionSettings.isAutoFailover(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                ConnectionSettings.setAutoFailover(this@MainActivity, checked)
                Toast.makeText(
                    this@MainActivity,
                    "서버 자동 전환 ${if (checked) "ON" else "OFF"}", Toast.LENGTH_SHORT
                ).show()
            }
        }
        val autoDesc = UiKit.text(
            this,
            "15초마다 실제 SOCKS 경로로 헬스 프로브를 보내 연속 2회 무응답이면 끊김으로 보고,\n" +
                "이 폰 보호 VPN 은 코어 재시작·터널 재생성으로, 임시 OpenVPN 은 다음 후보 서버로 자동 전환합니다.",
            11f, UiKit.INK_FAINT
        ).apply { setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, 0) }
        autoCard.addView(swAutoReconnect, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(this@MainActivity, 6f) })
        autoCard.addView(swAutoFailover, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(this@MainActivity, 2f) })
        autoCard.addView(autoDesc)
        root.addView(autoCard, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })

        val statusCard = UiKit.card(this, fill = UiKit.SURFACE_SOFT)
        adblockStatusTv = UiKit.text(this, getAdGuardStatus(), 12f, UiKit.ACCENT_DARK, bold = true)
        dnsStatusTv = UiKit.text(this, getDnsStatus(), 11f, UiKit.INK_DIM).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, 0)
        }
        val refreshBtn = UiKit.button(
            this, "상태 새로고침", 0xFFE3EAF2.toInt(), UiKit.ACCENT_DARK, sizeSp = 11f, heightDp = 38f, bold = false
        ).apply {
            setOnClickListener {
                adblockStatusTv?.text = getAdGuardStatus()
                dnsStatusTv?.text = getDnsStatus()
                syncFirewallCard()
            }
        }
        statusCard.addView(adblockStatusTv)
        statusCard.addView(dnsStatusTv)
        statusCard.addView(refreshBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 38f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        root.addView(statusCard, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })
        syncFirewallCard()
        syncSplitCard()
        syncDohCard()
    }

    private fun addUtilRow(root: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(this@MainActivity, 10f), 0, 0)
        }
        fun util(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(UiKit.ACCENT_DARK)
            setBackground(UiKit.rounded(this@MainActivity, 10f, 0xFFE3EAF2.toInt()))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { action() }
        }
        row.addView(util("VPN 설정") { fallbackToSystemVpnSettings() },
            LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 36f), 1f).apply { rightMargin = UiKit.dp(this@MainActivity, 5f) })
        row.addView(util("와이파이") { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },
            LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 36f), 1f).apply {
                leftMargin = UiKit.dp(this@MainActivity, 2f)
                rightMargin = UiKit.dp(this@MainActivity, 2f)
            })
        row.addView(util("방화벽 상세") {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this@MainActivity, FirewallActivity::class.java), 103)
        }, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 36f), 1f).apply { leftMargin = UiKit.dp(this@MainActivity, 5f) })
        root.addView(row)
    }

    /**
     * 고급: 핫스팟 서버·QR·WireGuard·완전 종료.
     * 매일 쓰는 화면(상태·연결·우회)을 가리지 않도록 기본은 접어 둔다.
     */
    private fun addAdvancedSection(root: LinearLayout) {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(this@MainActivity, 6f), UiKit.dp(this@MainActivity, 24f), 0, UiKit.dp(this@MainActivity, 6f))
        }
        advancedArrow = UiKit.text(this, "고급 · 핫스팟 서버 / WireGuard   ▾", 12f, UiKit.INK_FAINT, bold = true)
        header.addView(advancedArrow)
        header.setOnClickListener { toggleAdvanced() }
        root.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@MainActivity, 2f), 0, 0)
        }
        advancedBody = body

        val serverCard = UiKit.card(this, fill = UiKit.SURFACE)
        val serverTitle = UiKit.text(this, "핫스팟 서버 (데이터 폰 / S24+)", 13f, UiKit.INK, bold = true)
        val serverDesc = UiKit.text(
            this,
            "이 폰의 데이터를 핫스팟으로 나눠 주고, 다른 폰이 이 서버를 거쳐 나갑니다.",
            11f, UiKit.INK_DIM
        ).apply { setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, UiKit.dp(this@MainActivity, 10f)) }
        btnServer = UiKit.button(this, "서버 시작", UiKit.ACCENT_DARK, heightDp = 46f, sizeSp = 13f).apply {
            setOnClickListener { startServerMode() }
        }
        btnScan = UiKit.button(
            this, "와이파이 QR 스캔", 0xFFF1F4F8.toInt(), UiKit.ACCENT_DARK, heightDp = 42f, sizeSp = 12f
        ).apply { setOnClickListener { startQrScanLegacy() } }
        qrView = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        serverCard.addView(serverTitle)
        serverCard.addView(serverDesc)
        serverCard.addView(btnServer, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 46f)))
        serverCard.addView(btnScan, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 42f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        serverCard.addView(qrView, LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 180f), UiKit.dp(this@MainActivity, 180f)).apply {
            gravity = Gravity.CENTER
            topMargin = UiKit.dp(this@MainActivity, 12f)
        })
        body.addView(serverCard, LinearLayout.LayoutParams(-1, -2))

        val wgCard = UiKit.card(this, fill = UiKit.SURFACE)
        wgCard.addView(UiKit.text(this, "WireGuard (외부 IP 변경)", 13f, UiKit.INK, bold = true))
        wgCard.addView(UiKit.text(
            this, "client.conf 를 붙여넣으면 이 폰 전체 트래픽이 WireGuard 로 나갑니다.",
            11f, UiKit.INK_DIM
        ).apply { setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, UiKit.dp(this@MainActivity, 10f)) })
        wgConfEt = EditText(this).apply {
            hint = "[Interface]\nPrivateKey = ...\nAddress = ..."
            textSize = 11f
            gravity = Gravity.START or Gravity.TOP
            setSingleLine(false)
            setLines(5)
            setText(NetUtil.loadWgConf(this@MainActivity))
            setTextColor(UiKit.INK)
            setBackground(UiKit.rounded(this@MainActivity, 12f, UiKit.SURFACE_SOFT, 1f, 0xFFE0E6ED.toInt()))
            setPadding(UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 10f),
                UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 10f))
        }
        val wgFileBtn = UiKit.button(
            this, "client.conf 파일 불러오기", 0xFFF1F4F8.toInt(), UiKit.ACCENT_DARK, heightDp = 40f, sizeSp = 12f
        ).apply {
            setOnClickListener {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(i, 102)
                } catch (t: Throwable) {
                    Toast.makeText(this@MainActivity, "파일 선택기 오류: " + t.message, Toast.LENGTH_LONG).show()
                }
            }
        }
        val wgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnWg = UiKit.button(this, "WireGuard 켜기", 0xFF5B3F91.toInt(), heightDp = 44f, sizeSp = 12f).apply {
            setOnClickListener { startWireGuard() }
        }
        btnWgStop = UiKit.button(
            this, "WireGuard 끄기", 0xFFEFE9F7.toInt(), 0xFF5B3F91.toInt(), heightDp = 44f, sizeSp = 12f
        ).apply { setOnClickListener { stopWireGuard() } }
        wgRow.addView(btnWg, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 44f), 1f).apply {
            rightMargin = UiKit.dp(this@MainActivity, 5f)
        })
        wgRow.addView(btnWgStop, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 44f), 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 5f)
        })
        wgCard.addView(wgConfEt, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 110f)))
        wgCard.addView(wgFileBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 40f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        wgCard.addView(wgRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        body.addView(wgCard, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })

        btnExitApp = UiKit.button(
            this, "모든 연결 끄고 앱 종료", 0xFFE4E8EE.toInt(), UiKit.INK_DIM, heightDp = 44f, sizeSp = 12f
        ).apply { setOnClickListener { exitApplicationCompletely() } }
        body.addView(btnExitApp, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 44f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 12f)
        })

        root.addView(body)
    }

    private fun toggleAdvanced() {
        val body = advancedBody ?: return
        val show = body.visibility != View.VISIBLE
        body.visibility = if (show) View.VISIBLE else View.GONE
        advancedArrow?.text = if (show) "고급 · 핫스팟 서버 / WireGuard   ▴" else "고급 · 핫스팟 서버 / WireGuard   ▾"
    }

    private fun expandAdvanced() {
        val body = advancedBody ?: return
        if (body.visibility != View.VISIBLE) {
            body.visibility = View.VISIBLE
            advancedArrow?.text = "고급 · 핫스팟 서버 / WireGuard   ▴"
        }
    }

    private fun addHintBlock(root: LinearLayout) {
        val hint = UiKit.text(
            this,
            "권장 사용법\n" +
                "· 한국 일반: [이 폰 보호 VPN] 끄고 그대로\n" +
                "· 중국: 링크 한 번 붙여넣고 [중국 전체 켜기]\n" +
                "· 한국 IP 변경: WireGuard 만 켜기 (고급)\n" +
                "· VPN 을 거부하는 앱이 인터넷이 안 되면: [보호] 탭 → 분할 터널링에서 그 앱만 우회(제외)\n" +
                "· VPN 없이 쓰기: Firefox 등 앱 자체 프록시 설정에 SOCKS5 127.0.0.1:10808(내장 우회) 또는 서버 IP:1080",
            10f, UiKit.INK_FAINT
        ).apply { setPadding(UiKit.dp(this@MainActivity, 6f), UiKit.dp(this@MainActivity, 22f), 0, 0) }
        root.addView(hint)
    }

    private fun exitApplicationCompletely() {
        if (appExitStarted) return
        Toast.makeText(
            this,
            "모든 연결을 종료하고 앱을 닫습니다...",
            Toast.LENGTH_SHORT
        ).show()

        try {
            // 예약된 지연 시작·자동 찾기가 종료 직전에 다시 켜지 않게 무효화한다.
            tempAutoCancel.set(true)
            tempConnectSeq.cancel()
            tempSuppressFailover = true
            tempWasConnected = false
            tempConnectPending = false
            vpnStartGate.cancel()
            pendingVpnStart = false
            pendingTempServer = null
            pendingTempSeq = 0
            OpenVpnController.disconnect(this)
            LocalHotspot.stop()
            stopService(Intent(this, ServerService::class.java))
            stopClientSafely(silent = true)
            if (XrayService.running || XrayService.starting) {
                startService(Intent(this, XrayService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, XrayService::class.java))
            }
            if (WireGuardService.running) {
                startService(Intent(this, WireGuardService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, WireGuardService::class.java))
            }
            try {
                (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.bindProcessToNetwork(null)
            } catch (_: Throwable) {}
        } catch (_: Throwable) {}

        beginAppExit()
    }

    /**
     * v1.32: 모든 연결을 끊은 뒤 앱도 완전히 종료한다.
     * 기존 checkAndKill() 패턴 — 300ms 뒤 첫 확인, 250ms 간격 최대 6회까지
     * 활성 서비스가 내려가기를 기다린 뒤 finishAndRemoveTask() + killProcess().
     */
    private fun beginAppExit() {
        if (appExitStarted) return
        appExitStarted = true
        try {
            (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                ?.bindProcessToNetwork(null)
        } catch (_: Throwable) {}
        var tries = 0
        lifecycleScope.launch(Dispatchers.Main) {
            delay(AppExitPolicy.FIRST_CHECK_DELAY_MS)
            while (isActive) {
                val busy = AppExitPolicy.isBusy(
                    braveVpn = BraveVPNService.running,
                    wireGuard = WireGuardService.running,
                    hotspotServer = ServerService.running,
                    embeddedXray = XrayService.running || XrayService.starting || XrayService.transitioning || XrayService.isCoreAlive(),
                    tempOpenVpn = OpenVpnController.isActive()
                )
                if (AppExitPolicy.nextAction(busy, tries) == ExitAction.EXIT) {
                    try {
                        (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                            ?.bindProcessToNetwork(null)
                    } catch (_: Throwable) {}
                    try {
                        finishAndRemoveTask()
                    } catch (_: Throwable) {
                        finish()
                    }
                    android.os.Process.killProcess(android.os.Process.myPid())
                    return@launch
                }
                tries++
                delay(AppExitPolicy.POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * v1.41: 1초 주기 실시간 HUD 갱신을 lifecycleScope + repeatOnLifecycle(STARTED) 로 돌린다.
     * 화면이 STOPPED(백그라운드/꺼짐)가 되면 코루틴이 취소되어 폴링·지연 측정이 멈추고,
     * 다시 STARTED 가 되면 자동으로 재개된다.
     */
    private fun startStatsUpdater() {
        launchStartedPolling(intervalMs = 1000L, initialDelayMs = 800L) {
            refresh()
            updateLiveMetrics()
        }
    }

    /**
     * 1초마다 도는 실시간 표시: 업/다운 속도, 세션 유지 시간, 지연 등급.
     * 지연 측정 자체는 5초에 한 번, Dispatchers.IO 코루틴에서(메인 스레드 블로킹 금지).
     */
    /** 누적 바이트의 차이로 초당 속도를 칠한다. 첫 샘플은 기준값만 잡아 0 B/s 로 시작한다. */
    private fun applyRateSample(tx: Long, rx: Long) {
        if (lastTx == 0L && lastRx == 0L) {
            lastTx = tx
            lastRx = rx
            tvDown.text = SpeedFormat.rate(0L)
            tvUp.text = SpeedFormat.rate(0L)
            return
        }
        val dTx = (tx - lastTx).coerceAtLeast(0L)
        val dRx = (rx - lastRx).coerceAtLeast(0L)
        tvDown.text = SpeedFormat.rate(dRx)
        tvUp.text = SpeedFormat.rate(dTx)
        lastTx = tx
        lastRx = rx
    }

    private fun updateLiveMetrics() {
        val vpnOn = BraveVPNService.running
        if (vpnOn) {
            val stats = BraveVPNService.getStatsSafe()
            if (stats != null && stats.size >= 4) {
                applyRateSample(stats[1], stats[3])
            }
            val (rxTotal, txTotal) = BraveVPNService.totals()
            val uptime = BraveVPNService.connectedMillis()
            val extra = if (ServerService.running) "공유 클라이언트 ${ServerService.activeClientCount}개" else ""
            val autoRe = ConnectionSettings.isAutoReconnect(this)
            val healthBadge = HealthText.badge(BraveVPNService.linkHealth, autoRe)
            tvSession.text = HudFormat.sessionLine(uptime, LatencyMonitor.last.ms, extra) + " · " + healthBadge
            tvTotal.text = HudFormat.totalLine(rxTotal, txTotal)
        } else if (OpenVpnController.isConnected()) {
            val tx = OpenVpnController.totalOut
            val rx = OpenVpnController.totalIn
            applyRateSample(tx, rx)
            tvPing.text = "—"
            val uptime = OpenVpnController.connectedMillis()
            tvTotal.text = HudFormat.totalLine(rx, tx)
            tvSession.text = buildString {
                append("임시 OpenVPN · ")
                append(OpenVpnController.activeLabel.ifEmpty { "연결됨" })
                val activeProbe = tempActiveProbe()
                if (activeProbe != null) {
                    append(" · ")
                    append(OpenVpnProbe.speedGradeOf(activeProbe).label)
                }
                if (uptime > 0L) {
                    append(" · ")
                    append(SpeedFormat.duration(uptime))
                }
            }
        } else {
            tvDown.text = "—"
            tvUp.text = "—"
            tvPing.text = "—"
            tvTotal.text = "누적 —"
            lastTx = 0L
            lastRx = 0L
            tvSession.text = when {
                XrayService.isCoreAlive() -> "내장 우회 준비됨 · VPN 은 꺼짐"
                ServerService.running -> "핫스팟 서버 실행 중 · 연결 대기"
                OpenVpnController.state == OpenVpnController.State.CONNECTING -> "임시 OpenVPN 연결 중…"
                else -> "세션 —"
            }
            if (BraveVPNService.lastError.isNotEmpty() && !isConnecting) {
                updateStatus("VPN 연결 실패", BraveVPNService.lastError, Color.RED)
            }
        }
        maybeProbeLatency()
    }

    /** 지금 실제로 쓰는 경로(내장 코어 / 핫스팟 서버)의 주소. 꺼져 있으면 null. */
    private fun latencyTarget(): Pair<String, Int>? {
        // 임시 OpenVPN(ics-openvpn)이 연결 중이면 내장 코어 SOCKS 를 재는 건 실제 경로가 아니다.
        if (!BraveVPNService.running && OpenVpnController.isActive()) return null
        val coreAlive = XrayService.isCoreAlive() || XrayService.starting
        if (BraveVPNService.running) {
            val mode = BraveVPNService.currentActiveMode
            if (mode == "local" || mode.isEmpty()) {
                return EmbeddedXrayManager.DEFAULT_SOCKS_HOST to EmbeddedXrayManager.DEFAULT_SOCKS_PORT
            }
            val host = BraveVPNService.activeHostText.ifEmpty {
                hostEt.text.toString().trim().ifEmpty { NetUtil.serverHost(this) }
            }
            if (host.isNotEmpty()) return host to ServerService.PORT
            return null
        }
        if (coreAlive) {
            return EmbeddedXrayManager.DEFAULT_SOCKS_HOST to EmbeddedXrayManager.DEFAULT_SOCKS_PORT
        }
        return null
    }

    private fun maybeProbeLatency(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastLatencyProbeAt < 5000L) return
        val target = latencyTarget()
        if (target == null) {
            if (LatencyMonitor.last.ms > 0) LatencyMonitor.reset()
            tvPing.text = "—"
            return
        }
        if (!latencyProbing.compareAndSet(false, true)) return
        lastLatencyProbeAt = now
        lifecycleScope.launch {
            try {
                val sample = withContext(Dispatchers.IO) {
                    // v1.32: 원격 핫스팟 클라이언트(host != 127.0.0.1)면 서버와 같은 Wi-Fi 로
                    //   묶인 소켓으로 프로브해 셀룰러 기본 망으로 새어 '접속 거부/시간 초과'가 나지 않게 한다.
                    val factory = if (ClientNetworkPolicy.shouldBindWifi(BraveVPNService.currentActiveMode, target.first)) {
                        NetUtil.findWifiSocketFactory(this@MainActivity, target.first)
                    } else null
                    LatencyProbe.viaSocks(target.first, target.second, socketFactory = factory)
                }
                LatencyMonitor.report(sample)
                if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    tvPing.text = SpeedFormat.latency(sample.ms)
                }
                if (sample.ms <= 0) {
                    AppLog.i("ui", "지연 측정 실패(${target.first}:${target.second}) ${sample.detail}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.e("ui", "지연 측정 예외", t)
            } finally {
                latencyProbing.set(false)
            }
        }
    }

    /**
     * 잠시 뒤 실행할 VPN 시작 작업을 예약한다. [연결 끊기]·다른 시작 요청이 오면
     * 토큰이 무효화되어 뒤늦게 켜지는 일이 없다(v1.30).
     */
    private fun scheduleVpnStart(delayMs: Long, action: () -> Unit) {
        val token = vpnStartGate.next()
        pendingVpnStart = true
        lifecycleScope.launch(Dispatchers.Main) {
            delay(delayMs)
            if (isFinishing || isDestroyed) return@launch
            if (!vpnStartGate.isCurrent(token)) return@launch
            pendingVpnStart = false
            action()
        }
    }

    private fun toggleLocalGuard() {
        if (WireGuardService.running) {
            Toast.makeText(this, "WireGuard가 실행 중입니다. 먼저 끄세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (BraveVPNService.running) {
            if (BraveVPNService.currentActiveMode == "local") {
                stopClientSafely()
                return
            }
            updateStatus("모드 전환 중...", "이 폰 보호 VPN으로 전환하는 중", Color.parseColor("#F57C00"))
            stopClientSafely(silent = true)
            scheduleVpnStart(700) {
                selectedMode = "local"
                pendingNetwork = null
                requestVpnPermissionAndStart("127.0.0.1")
            }
            return
        }
        selectedMode = "local"
        pendingNetwork = null
        requestVpnPermissionAndStart("127.0.0.1")
    }

    /**
     * v1.35: 핫스팟 서버(ServerService 또는 LocalHotspot)가 실행 중이면 원격 클라이언트(udp/tcp)
     * 연결을 시작하지 않고 토스트·AppLog·상태 문구로 안내한다.
     * 서버 폰에서 클라이언트 VPN 이 함께 켜지면 bindProcessToNetwork(wifiNet) 이 서버 업스트림까지
     * Wi-Fi 에 묶어 ENETUNREACH 가 나므로, 서버 폰에서는 서버만 켜 두게 한다.
     * 로컬 보호 VPN(mode=local)은 서버와 독립이므로 이 가드를 적용하지 않는다.
     */
    private fun blockRemoteClientIfServerActive(mode: String): Boolean {
        val decision = ServerClientGuardPolicy.evaluateClientStart(
            mode, ServerService.running, LocalHotspot.isActive()
        )
        if (decision.allowed) return false
        val message = decision.message ?: ServerClientGuardPolicy.BLOCK_MESSAGE
        AppLog.e("ui", ServerClientGuardPolicy.clientBlockLog(mode, decision.blockedBy))
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        updateStatus("클라이언트 차단", message, Color.RED)
        refresh()
        return true
    }

    private fun connectClientMode(mode: String) {
        if (WireGuardService.running) {
            Toast.makeText(this, "WireGuard를 먼저 끄세요.", Toast.LENGTH_SHORT).show()
            return
        }
        // v1.35: 핫스팟 서버 실행 중에는 원격 클라이언트(udp/tcp) 시작을 막는다.
        if (blockRemoteClientIfServerActive(mode)) return

        val rawHost = hostEt.text.toString().trim()
        // v1.34: 빈칸·FALLBACK 뿐 아니라 핫스팟 서브넷과 다른 사설 IP 도 현재 Wi-Fi 기준으로 교정
        val host = correctClientHost(rawHost)

        if (host.isEmpty()) {
            Toast.makeText(this, "서버 IP를 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }

        if (BraveVPNService.running) {
            updateStatus("모드 전환 중...", "기존 연결을 안전하게 해제하는 중", Color.parseColor("#F57C00"))
            stopClientSafely(silent = true)
            scheduleVpnStart(700) {
                selectedMode = mode
                pendingNetwork = null
                requestVpnPermissionAndStart(host)
            }
            return
        }

        selectedMode = mode
        pendingNetwork = null
        requestVpnPermissionAndStart(host)
    }

    private fun startQrScanLegacy() {
        if (BraveVPNService.running) {
            Toast.makeText(this, "VPN 연결 중에는 QR 스캔 불가. 먼저 연결 해제하세요.", Toast.LENGTH_SHORT).show()
            return
        }

        val integrator = IntentIntegrator(this)
        integrator.setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
        integrator.setPrompt("서버 폰의 Wi-Fi QR 코드를 스캔하세요")
        integrator.setBeepEnabled(false)
        integrator.setOrientationLocked(false)
        integrator.initiateScan()
    }

    private fun handleWifiQr(qrText: String) {
        try {
            if (!qrText.startsWith("WIFI:")) {
                val host = qrText.trim()
                if (host.matches(Regex("^[0-9.]+(:[0-9]+)?$"))) {
                    hostEt.setText(host.substringBefore(":"))
                    connectClientMode("udp")
                    return
                }
                updateStatus("QR 오류", "Wi-Fi QR이 아닙니다.", Color.RED)
                return
            }

            val ssid = Regex("S:([^;]+)")
                .find(qrText)
                ?.groupValues
                ?.get(1)
                ?.replace("\\\\", "\\")
                ?: return

            val pass = Regex("P:([^;]+)")
                .find(qrText)
                ?.groupValues
                ?.get(1)
                ?.replace("\\\\", "\\")
                ?: ""

            updateStatus(
                "와이파이 수동 연결 필요",
                "설정에서 '$ssid' 연결 후 돌아와 UDP 또는 TCP를 누르세요.",
                Color.parseColor("#F57C00")
            )

            Toast.makeText(this, "비밀번호가 클립보드에 복사되었습니다.", Toast.LENGTH_LONG).show()
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("wifi", pass))
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (t: Throwable) {
            updateStatus("QR 오류", t.message ?: "해석 실패", Color.RED)
        }
    }

    private fun startServerMode() {
        if (ServerService.running) {
            LocalHotspot.stop()
            stopService(Intent(this, ServerService::class.java))
            qrView.visibility = View.GONE
            if (BraveVPNService.running) {
                syncStatusSummary()
            } else {
                updateStatus("대기 중", "서버 중지됨", Color.parseColor("#333333"))
            }
        } else {
            // v1.35: 서버를 시작하기 전에 원격 클라이언트 VPN(udp/tcp)이 켜져 있으면 먼저 끄고
            //   프로세스 기본 망 고정을 해제한다(local 보호 VPN 은 그대로 둠).
            prepareServerStart()
            updateStatus("서버 시작 중...", "핫스팟 활성화 중", Color.parseColor("#F57C00"))
            LocalHotspot.start(
                this,
                onStoppedUi = {
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@launch
                        qrView.visibility = View.GONE
                        if (ServerService.running) {
                            stopService(Intent(this@MainActivity, ServerService::class.java))
                        }
                        if (BraveVPNService.running) {
                            syncStatusSummary()
                        } else {
                            updateStatus("대기 중", "핫스팟이 종료되어 서버를 중지했습니다.", Color.parseColor("#666666"))
                        }
                        refresh()
                    }
                }
            ) { ok ->
                if (ok) {
                    try {
                        val srvIntent = Intent(this, ServerService::class.java)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(srvIntent)
                        } else {
                            startService(srvIntent)
                        }
                        syncStatusSummary()
                        showQr()
                    } catch (t: Throwable) {
                        updateStatus("오류", t.message ?: "실패", Color.RED)
                    }
                } else {
                    updateStatus(
                        "실패",
                        "핫스팟 불가 (기존 핫스팟이 켜져 있다면 끄고 시도)",
                        Color.RED
                    )
                }
                refresh()
            }
        }
        refresh()
    }

    /**
     * v1.35: 핫스팟 서버를 시작하기 전 준비.
     *  · 실행 중인 원격 클라이언트 VPN(udp/tcp)은 먼저 중지한다(로컬 보호 VPN local 은 유지).
     *  · 예약·권한 대기 중인 원격 클라이언트 시작도 취소한다.
     *  · 프로세스 기본 망 고정을 해제(bindProcessToNetwork(null))해 서버 SOCKS5 업스트림이
     *    절대 Wi-Fi 에 묶이지 않게 한다.
     */
    private fun prepareServerStart() {
        val decision = ServerClientGuardPolicy.evaluateServerStart(
            BraveVPNService.running, BraveVPNService.currentActiveMode
        )
        if (decision.stopRemoteClient) {
            AppLog.i("ui", ServerClientGuardPolicy.serverStartStopLog(BraveVPNService.currentActiveMode))
            Toast.makeText(this, "클라이언트 VPN을 끄고 핫스팟 서버를 시작합니다.", Toast.LENGTH_SHORT).show()
            stopClientSafely(silent = true)
        }
        if (isConnecting && ServerClientGuardPolicy.isRemoteClientMode(selectedMode)) {
            isConnecting = false
            pendingHost = ""
            pendingNetwork = null
            vpnStartGate.cancel()
            pendingVpnStart = false
            cancelConnectTimeout()
        }
        try {
            (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                ?.bindProcessToNetwork(null)
            AppLog.i("ui", ServerClientGuardPolicy.SERVER_UNBIND_LOG)
        } catch (_: Throwable) {}
    }

    private fun startWireGuard() {
        val conf = wgConfEt?.text?.toString()?.trim() ?: ""

        if (conf.isEmpty() || !conf.contains("[Interface]") || !conf.contains("[Peer]")) {
            Toast.makeText(this, "client.conf 전체를 붙여넣으세요", Toast.LENGTH_SHORT).show()
            return
        }

        if (BraveVPNService.running) {
            Toast.makeText(this, "클라이언트 VPN을 먼저 끄세요", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            NetUtil.saveWgConf(this, conf)
            val f = java.io.File(filesDir, "wg.conf")
            val prep = VpnService.prepare(this)
            if (prep != null) {
                pendingHost = "WG"
                @Suppress("DEPRECATION")
                startActivityForResult(prep, 101)
            } else {
                reallyStartWg(f.absolutePath)
            }
        } catch (t: Throwable) {
            AppLog.e("ui", "WireGuard 시작 준비 실패", t)
            Toast.makeText(this, "오류: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun reallyStartWg(confPath: String) {
        try {
            val f = java.io.File(confPath)
            if (!f.exists() || f.length() < 50) {
                Toast.makeText(this, "conf 파일이 비어있습니다", Toast.LENGTH_LONG).show()
                return
            }

            if (OpenVpnController.state == OpenVpnController.State.CONNECTED ||
                OpenVpnController.state == OpenVpnController.State.CONNECTING) {
                tempSuppressFailover = true
                tempWasConnected = false
                OpenVpnController.disconnect(this)
                scheduleVpnStart(700) { reallyStartWg(confPath) }
                return
            }
            if (XrayService.running || XrayService.starting) {
                startService(Intent(this, XrayService::class.java).setAction("stop"))
            }
            if (UpstreamProxyManager.isEnabled(this)) {
                UpstreamProxyManager.clearOwnEndpoint(this)
            }

            val wgIntent = Intent(this, WireGuardService::class.java)
                .setAction("start")
                .putExtra("confPath", confPath)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(wgIntent)
            } else {
                startService(wgIntent)
            }

            updateStatus("WireGuard 연결 중...", "핸드셰이크 대기", Color.parseColor("#F57C00"))
            refresh()

            launchUiDelayed(3000) {
                if (WireGuardService.running) {
                    updateStatus("WireGuard 연결됨", "S24+ 외부 IP 변경 적용됨", Color.parseColor("#6A1B9A"))
                } else {
                    val err = WireGuardService.lastError.ifEmpty { "로그 확인 필요" }
                    updateStatus("WireGuard 실패", err, Color.RED)
                }
                refresh()
            }
        } catch (t: Throwable) {
            AppLog.e("ui", "WireGuard 서비스 시작 실패", t)
            Toast.makeText(this, "서비스 시작 실패: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopWireGuard() {
        stopWireGuardInternal(silent = false)
    }

    private fun stopWireGuardInternal(silent: Boolean) {
        try {
            if (WireGuardService.running) {
                startService(Intent(this, WireGuardService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, WireGuardService::class.java))
            }
        } catch (_: Throwable) {}

        if (!silent) {
            updateStatus("대기 중", "WireGuard 해제됨", Color.parseColor("#333333"))
        }
        launchUiDelayed(500) { refresh() }
    }

    private fun stopClientSafely(silent: Boolean = false) {
        try {
            isConnecting = false
            cancelConnectTimeout()
            // 해제하는 순간 예약된 지연 시작(모드 전환 등)도 무효화한다.
            vpnStartGate.cancel()
            pendingVpnStart = false

            stopService(Intent(this, BraveVPNService::class.java))

            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            try { cm.bindProcessToNetwork(null) } catch (_: Throwable) {}
            pendingNetwork = null

            getSharedPreferences("ui_state", MODE_PRIVATE)
                .edit()
                .putBoolean("is_client", false)
                .apply()

            lastTx = 0L
            lastRx = 0L

            if (!silent) {
                if (ServerService.running) {
                    syncStatusSummary()
                } else {
                    updateStatus("대기 중", "VPN 연결이 완전히 해제되었습니다.", Color.parseColor("#455A64"))
                }
                Toast.makeText(this, "연결 해제 완료", Toast.LENGTH_SHORT).show()
            }

            launchUiDelayed(350) { refresh() }
        } catch (t: Throwable) {
            AppLog.e("ui", "종료 중 오류", t)
        }
    }

    private fun requestVpnPermissionAndStart(host: String) {
        if (isConnecting) return
        // v1.35: 지연 시작·권한 대기·설정 재적용 등 모든 경로의 중앙 관문 — 서버 실행 중이면 원격 클라이언트 차단.
        if (blockRemoteClientIfServerActive(selectedMode)) return
        vpnStartGate.cancel()
        pendingVpnStart = false
        isConnecting = true

        val label = if (selectedMode == "local") "이 폰 보호 VPN" else "${selectedMode.uppercase()} 모드"
        updateStatus(
            "연결 준비 중...",
            "$label 로 연결 시도",
            Color.parseColor("#F57C00")
        )
        refresh()

        scheduleConnectTimeout()

        val hadTempOpenVpn = OpenVpnController.state == OpenVpnController.State.CONNECTED ||
            OpenVpnController.state == OpenVpnController.State.CONNECTING
        if (hadTempOpenVpn) {
            tempSuppressFailover = true
            tempWasConnected = false
            tempFailoverAttempts = 0
            OpenVpnController.disconnect(this)
        }

        val prep = VpnService.prepare(this)
        if (prep != null) {
            pendingHost = host
            @Suppress("DEPRECATION")
            startActivityForResult(prep, 100)
        } else if (hadTempOpenVpn) {
            scheduleVpnStart(700) { startVpn(host) }
        } else {
            startVpn(host)
        }
    }

    private fun startVpn(host: String) {
        // v1.35: 서비스 시작 최종 관문 — 서버 실행 중이면 원격 클라이언트 VPN 서비스를 시작하지 않는다.
        if (blockRemoteClientIfServerActive(selectedMode)) {
            isConnecting = false
            cancelConnectTimeout()
            return
        }
        try {
            isConnecting = false
            cancelConnectTimeout()

            val intent = Intent(this, BraveVPNService::class.java)
                .putExtra("host", host)
                .putExtra("mode", selectedMode)

            pendingNetwork?.let { intent.putExtra("network", it) }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }

            getSharedPreferences("ui_state", MODE_PRIVATE)
                .edit()
                .putBoolean("is_client", true)
                .apply()

            lastTx = 0L
            lastRx = 0L

            val modeText = when (selectedMode) {
                "local" -> "이 폰 보호 VPN (방화벽·광고차단·DNS)"
                "tcp" -> "TCP 모드 (쇼핑/웹용)"
                else -> "UDP 모드 (게임용)"
            }
            val descText = if (selectedMode == "local") modeText else "서버 $host | $modeText"
            updateStatus("VPN 연결 중...", descText, Color.parseColor("#F57C00"))

            launchUiDelayed(500) {
                if (BraveVPNService.running) {
                    syncStatusSummary()
                } else if (BraveVPNService.lastError.isNotEmpty()) {
                    updateStatus("VPN 연결 실패", BraveVPNService.lastError, Color.RED)
                }
                refresh()
            }
        } catch (t: Throwable) {
            isConnecting = false
            AppLog.e("ui", "startVpn 실패", t)
            updateStatus("연결 오류", t.message ?: "VPN 시작 실패", Color.RED)
            refresh()
        }
    }

    private fun updateStatus(title: String, desc: String, color: Int) {
        if (!this::tvState.isInitialized) return
        // v1.30: 앞의 기호(○/●/◐/✕) 대신 상태 점(heroDot)이 색·점멸로 같은 정보를 준다.
        tvState.text = title
        // 히어로 카드가 진한 그라디언트라 빨간 글씨는 읽히지 않는다 — 밝은 파스텔로 바꿔 준다.
        tvState.setTextColor(
            if (color == Color.RED || color == Color.parseColor("#C62828")) Color.parseColor("#FFD3D3")
            else Color.WHITE
        )
        tvStateSub.text = desc
        if (this::heroCard.isInitialized) applyHeroTone(toneFromStatus(title, color))
    }

    /** 상태 문구·색 → 히어로 그라디언트 톤. */
    private fun toneFromStatus(title: String, color: Int): HeroTone {
        if (title.startsWith("대기")) return HeroTone.IDLE
        return when {
            title.contains("임시 OpenVPN") && title.contains("연결됨") -> HeroTone.TEMP_VPN
            title.contains("실패") || title.contains("오류") || title.contains("거부") ||
                title.contains("초과") || color == Color.RED || color == Color.parseColor("#C62828") -> HeroTone.ERROR
            title.contains("중") || color == Color.parseColor("#F57C00") -> HeroTone.CONNECTING
            title.contains("WireGuard") && title.contains("연결됨") -> HeroTone.WIREGUARD
            title.contains("서버") && title.contains("실행 중") && !title.contains("클라이언트") && !title.contains("보호") && !title.contains("VPN") -> HeroTone.SERVER
            title.contains("연결됨") || title.contains("실행 중") -> HeroTone.CONNECTED
            else -> HeroTone.IDLE
        }
    }

    /** v1.30: 실제 연결 상태로 히어로 톤·최근 이벤트 줄을 매 초 갱신한다. */
    private fun updateHeroVisuals(
        vpnOn: Boolean,
        wgOn: Boolean,
        srvOn: Boolean,
        coreAlive: Boolean,
        ovState: OpenVpnController.State,
        ovOn: Boolean
    ) {
        if (!this::tvRecentEvent.isInitialized) return
        val ovConnecting = ovState == OpenVpnController.State.CONNECTING || ovState == OpenVpnController.State.DISCONNECTING
        val tone = when {
            wgOn -> HeroTone.WIREGUARD
            vpnOn -> HeroTone.CONNECTED
            ovOn -> HeroTone.TEMP_VPN
            ovConnecting || isConnecting || OpenVpnController.isConnecting() -> HeroTone.CONNECTING
            srvOn -> HeroTone.SERVER
            ovState == OpenVpnController.State.FAILED ||
                (BraveVPNService.lastError.isNotEmpty() && !vpnOn && !wgOn && !srvOn && !ovOn) -> HeroTone.ERROR
            else -> HeroTone.IDLE
        }
        applyHeroTone(tone)

        val recent = RecentEventLogic.compose(
            vpnError = BraveVPNService.lastError,
            openVpnError = if (ovState == OpenVpnController.State.FAILED) OpenVpnController.lastError else "",
            tempError = tempLastError,
            vpnConnected = vpnOn,
            tempConnected = ovOn,
            wireGuardOn = wgOn,
            serverOn = srvOn,
            coreAlive = coreAlive
        )
        tvRecentEvent.text = recent.text
        tvRecentEvent.setTextColor(
            when (recent.kind) {
                RecentKind.SUCCESS -> 0xFFD8F8E6.toInt()
                RecentKind.FAILURE -> 0xFFFFD3D3.toInt()
                RecentKind.NONE -> UiTheme.ON_GRADIENT_FAINT
            }
        )
    }

    /** 상태 톤에 맞춰 히어로 카드 그라디언트·점 색·점멸을 바꾼다. */
    private fun applyHeroTone(tone: HeroTone) {
        if (!this::heroCard.isInitialized || !this::heroDot.isInitialized) return
        val toneChanged = tone != heroTone
        if (toneChanged) {
            heroTone = tone
            // v1.31: 상태가 바뀔 때 그라디언트를 320ms 크로스페이드로 부드럽게 바꾼다.
            val next = UiKit.gradient(this, UiTheme.heroGradient(tone), 22f, 1f, 0x1FFFFFFF)
            val prev = heroBaseDrawable
            if (prev != null) {
                try {
                    val td = TransitionDrawable(arrayOf(prev, next))
                    td.isCrossFadeEnabled = true
                    heroCard.background = td
                    td.startTransition(320)
                } catch (_: Throwable) {
                    heroCard.background = next
                }
            } else {
                heroCard.background = next
            }
            heroBaseDrawable = next
            heroCard.elevation = UiKit.dp(this, 8f).toFloat()
            heroDot.background = UiKit.oval(this, UiTheme.dotColor(tone))
        }
        val fastPulse = UiTheme.tonePulses(tone)
        val breathe = UiTheme.toneBreathes(tone)
        if (fastPulse || breathe) {
            val wantDuration = if (fastPulse) 650L else 1900L
            val wantMin = if (fastPulse) 0.25f else 0.55f
            if (statePulse == null || statePulse?.duration != wantDuration) {
                try { statePulse?.cancel() } catch (_: Throwable) {}
                statePulse = ObjectAnimator.ofFloat(heroDot, View.ALPHA, 1f, wantMin).apply {
                    duration = wantDuration
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                }
            }
            if (statePulse?.isRunning != true) statePulse?.start()
        } else {
            try { statePulse?.cancel() } catch (_: Throwable) {}
            heroDot.alpha = 1f
        }
    }

    // ── 자가 진단 / 복구 ────────────────────────────────────────────────

    @Suppress("DEPRECATION")
    private fun showDiagnosticsDialog() {
        val progress = android.app.ProgressDialog(this).apply {
            setMessage("진단 중…")
            setCancelable(false)
            show()
        }
        lifecycleScope.launch {
            var checks: List<DiagCheck> = emptyList()
            try {
                checks = try {
                    withContext(Dispatchers.IO) { SelfDiagnostics.run(this@MainActivity) }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    listOf(DiagCheck("diag", "진단 실행", CheckState.FAIL, t.message ?: t.javaClass.simpleName))
                }
            } finally {
                try { progress.dismiss() } catch (_: Throwable) {}
            }
            if (!isFinishing && !isDestroyed) showDiagnosticsResult(checks)
        }
    }

    private fun showDiagnosticsResult(checks: List<DiagCheck>) {
        val fixes = DiagVerdict.actionable(checks)
        val builder = AlertDialog.Builder(this)
            .setTitle(
                if (DiagVerdict.worst(checks) == CheckState.FAIL) "진단 결과 · 문제 발견"
                else "진단 결과"
            )
            .setMessage(DiagVerdict.report(checks, "MyInternet v${appVersionName()}"))
            .setNeutralButton("공유", null)
        if (fixes.isEmpty()) {
            builder.setPositiveButton("확인", null)
        } else {
            builder.setPositiveButton("자동 복구 (${fixes.size})") { _, _ -> runAutoRepair(checks) }
            builder.setNegativeButton("닫기", null)
        }
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                shareDiagnostics(checks)
            }
        }
        dialog.show()
    }

    /** v1.44: 진단 결과를 공유 시트로 보낸다. 공유 시트를 못 여는 기기에서는 클립보드에 복사한다. */
    private fun shareDiagnostics(checks: List<DiagCheck>) {
        val version = appVersionName()
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.KOREA).format(java.util.Date())
        val device = "${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        val text = DiagVerdict.shareText(checks, version, stamp, device)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, DiagVerdict.shareSubject(version))
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(send, "진단 결과 공유"))
        } catch (t: Throwable) {
            try {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("MyInternet 진단 결과", text))
                Toast.makeText(this, "진단 결과를 클립보드에 복사했습니다", Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }

    /** 진단에서 찾은 문제를 실제로 고치고, 잠시 뒤 다시 진단해 결과를 보여준다. */
    @Suppress("DEPRECATION")
    private fun runAutoRepair(checks: List<DiagCheck>) {
        val progress = android.app.ProgressDialog(this).apply {
            setMessage("복구 중…")
            setCancelable(false)
            show()
        }
        lifecycleScope.launch {
            try {
                val notes = try {
                    withContext(Dispatchers.IO) { SelfDiagnostics.autoFix(this@MainActivity, checks, this@MainActivity) }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    listOf("복구 중 오류: ${t.message ?: t.javaClass.simpleName}")
                }
                val wait = SelfDiagnostics.settleMillis(checks)
                if (wait > 0L) {
                    delay(wait)
                }
                val again = try {
                    withContext(Dispatchers.IO) { SelfDiagnostics.run(this@MainActivity) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList<DiagCheck>()
                }
                if (isFinishing || isDestroyed) return@launch
                refresh()
                val message = buildString {
                    if (notes.isEmpty()) {
                        append("자동으로 할 수 있는 조치가 없습니다.")
                    } else {
                        notes.forEach { append("· ").append(it).append('\n') }
                    }
                    if (again.isNotEmpty()) {
                        append("\n— 복구 후 상태 —\n")
                        append(DiagVerdict.report(again))
                    }
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("자동 복구 결과")
                    .setMessage(message)
                    .setNeutralButton("공유") { _, _ -> if (again.isNotEmpty()) shareDiagnostics(again) }
                    .setPositiveButton("확인", null)
                    .show()
            } finally {
                try { progress.dismiss() } catch (_: Throwable) {}
            }
        }
    }

    private fun showQr() {
        if (LocalHotspot.ssid.isEmpty()) {
            qrView.visibility = View.GONE
            return
        }
        val key = "${LocalHotspot.ssid}|${LocalHotspot.pass}|${LocalHotspot.sec}"
        if (key != lastQr) {
            try {
                qrView.setImageBitmap(QrHelper.wifi(LocalHotspot.ssid, LocalHotspot.pass, LocalHotspot.sec))
                lastQr = key
            } catch (_: Throwable) {}
        }
        qrView.visibility = View.VISIBLE
        // QR 은 '고급' 접힘 영역 안에 있으니, 보여 줄 때는 자동으로 펼친다.
        expandAdvanced()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result: IntentResult? = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)

        if (result != null) {
            if (result.contents == null) {
                updateStatus("스캔 취소", "QR 스캔이 취소되었습니다.", Color.GRAY)
            } else {
                handleWifiQr(result.contents)
            }
        } else if (requestCode == 103) {
            firewallStatusTv?.text = FirewallManager.summaryText(this)
            if (resultCode == Activity.RESULT_OK) {
                reapplyFirewallIfActive()
            }
        } else if (requestCode == REQ_SPLIT_TUNNEL) {
            SplitTunnelManager.invalidate()
            syncSplitCard()
            syncDashboard()
            if (resultCode == Activity.RESULT_OK) {
                reapplyFirewallIfActive()
            }
        } else if (requestCode == 102) {
            if (resultCode == Activity.RESULT_OK && data?.data != null) {
                try {
                    val text = contentResolver.openInputStream(data.data!!)
                        ?.bufferedReader()
                        ?.use { it.readText() } ?: ""
                    if (text.isNotBlank()) {
                        wgConfEt?.setText(text)
                        NetUtil.saveWgConf(this, text)
                        Toast.makeText(this, "client.conf 로드 (" + text.length + "자)", Toast.LENGTH_SHORT).show()
                    }
                } catch (t: Throwable) {
                    Toast.makeText(this, "읽기 실패: " + t.message, Toast.LENGTH_LONG).show()
                }
            }
        } else if (requestCode == 101) {
            if (resultCode == Activity.RESULT_OK) {
                val f = java.io.File(filesDir, "wg.conf")
                reallyStartWg(f.absolutePath)
            } else {
                updateStatus("권한 거부", "WireGuard VPN 권한 필요", Color.RED)
            }
        } else if (requestCode == REQ_TEMP_OPENVPN) {
            val server = pendingTempServer
            val seq = pendingTempSeq
            pendingTempServer = null
            pendingTempSeq = 0
            if (resultCode == Activity.RESULT_OK && server != null && tempConnectSeq.isCurrent(seq)) {
                tempConnectPending = true
                startTempOpenVpnNow(server, seq)
            } else if (resultCode == Activity.RESULT_OK) {
                // 권한 창이 떠 있는 동안 [연결 끊기]로 취소된 경우 — 권한 거부로 오해하지 않게 한다.
                tempConnectPending = false
                updateStatus("대기 중", "임시 OpenVPN 연결이 취소되었습니다", UiKit.IDLE)
                refresh()
                syncTempOpenVpnCard()
            } else {
                tempConnectPending = false
                tempPermissionDenied = true
                tempLastError = "VPN 권한 승인이 필요합니다"
                updateStatus("권한 거부", "임시 OpenVPN VPN 권한 필요", Color.RED)
                refresh()
                syncTempOpenVpnCard()
            }
        } else if (requestCode == 100) {
            isConnecting = false
            cancelConnectTimeout()
            val host = pendingHost
            pendingHost = ""
            if (resultCode == Activity.RESULT_OK && host.isNotBlank()) {
                startVpn(host)
            } else if (resultCode == Activity.RESULT_OK) {
                // 권한 창이 뜬 동안 상단 [연결 끊기]로 취소된 경우
                updateStatus("대기 중", "연결이 취소되었습니다", UiKit.IDLE)
                refresh()
            } else {
                updateStatus("권한 거부", "VPN 권한 승인이 필요합니다", Color.RED)
                refresh()
            }
        } else {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun reapplyFirewallIfActive() {
        if (BraveVPNService.running) {
            Toast.makeText(this, "보호 설정 변경 → VPN 재적용 중...", Toast.LENGTH_SHORT).show()
            val mode = BraveVPNService.currentActiveMode.ifEmpty { "udp" }
            val host = if (mode == "local") "127.0.0.1" else hostEt.text.toString().trim().ifEmpty { NetUtil.serverHost(this) }
            stopClientSafely(silent = true)
            scheduleVpnStart(800) {
                if (host.isNotEmpty()) {
                    selectedMode = mode
                    pendingNetwork = null
                    requestVpnPermissionAndStart(host)
                }
            }
        } else if (WireGuardService.running &&
            (FirewallManager.isApplyToWireGuard(this) || SplitTunnelManager.isEnabled(this))) {
            Toast.makeText(this, "보호 설정 변경 → WireGuard 재적용 중...", Toast.LENGTH_SHORT).show()
            stopWireGuard()
            scheduleVpnStart(900) {
                val f = java.io.File(filesDir, "wg.conf")
                if (f.exists()) reallyStartWg(f.absolutePath)
            }
        }
    }

    private fun runTest(host: String) {
        // 내장 우회가 켜져 있으면 핫스팟(192.168.x.x:1080) 이 아니라 내장 코어(127.0.0.1:10808)를 검사한다.
        // (예전에는 무조건 핫스팟만 검사해서 '내장 우회' 상태에서 늘 실패로 보였다)
        val useEmbedded = XrayService.isCoreAlive() || XrayService.running ||
            XrayService.starting || XrayService.transitioning
        val targetHost: String
        if (useEmbedded) {
            targetHost = EmbeddedXrayManager.DEFAULT_SOCKS_HOST
        } else {
            // v1.34: 테스트 전에도 연결과 같은 규칙으로 서버 IP 를 교정한다.
            targetHost = correctClientHost(host)
            if (targetHost.isEmpty()) {
                Toast.makeText(this, "IP를 입력하세요", Toast.LENGTH_SHORT).show()
                return
            }
        }
        val targetPort = if (useEmbedded) EmbeddedXrayManager.DEFAULT_SOCKS_PORT else ServerService.PORT
        Toast.makeText(this, "테스트 중...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val msgText = withContext(Dispatchers.IO) {
                    val tcpResult = Socks5Test.tcp(this@MainActivity, targetHost, targetPort, bindWifi = !useEmbedded)
                    val udpResult = Socks5Test.udp(this@MainActivity, targetHost, targetPort, bindWifi = !useEmbedded)
                    val msg = StringBuilder()
                    msg.append(if (useEmbedded) "대상: 내장 코어 127.0.0.1:$targetPort" else "대상: $targetHost:$targetPort")
                    msg.append("\nTCP: ").append(tcpResult)
                    msg.append("\nUDP: ").append(udpResult)
                    if (useEmbedded) {
                        msg.append("\n\n활성 프로필: ").append(XrayService.activeProfileName.ifEmpty { "-" })
                        msg.append("\n=== xray.log (끝 20줄) ===\n")
                        msg.append(AppLog.readTail(this@MainActivity, EmbeddedXrayManager.XRAY_LOG, 20))
                    }
                    msg.toString()
                }
                if (!isFinishing && !isDestroyed) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("결과")
                        .setMessage(msgText)
                        .setPositiveButton("확인", null)
                        .show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!isFinishing && !isDestroyed) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("테스트 실패")
                        .setMessage("예외 발생: ${e.message}")
                        .setPositiveButton("확인", null)
                        .show()
                }
            }
        }
    }

    /**
     * v1.34: [hostEt] 값이 비었거나 FALLBACK, 또는 현재 non-VPN Wi-Fi 와 서브넷이 다른
     * 사설 IP 이면 현재 Wi-Fi 의 serverHost 로 교정한다. 변경은 로그에 남긴다.
     */
    private fun correctClientHost(rawInput: String): String {
        val detected = NetUtil.serverHost(this)
        val facts = NetUtil.currentWifiFacts(this)
        val c = ServerHostPolicy.correction(rawInput, facts, detected)
        if (c.changed) {
            AppLog.i("ui", "서버 IP 자동 교정(${c.reason}): '${rawInput.ifEmpty { "(빈칸)" }}' → ${c.host}")
            if (this::hostEt.isInitialized && c.host.isNotEmpty()) hostEt.setText(c.host)
        }
        return c.host
    }

    /** v1.34: [자동 찾기] — 백그라운드에서 1080 이 열린 핫스팟 서버 IP 를 찾아 주소칸에 채운다. */
    private fun autoFindServerHost() {
        if (!findingHost.compareAndSet(false, true)) return
        if (this::btnFindHost.isInitialized) {
            btnFindHost.isEnabled = false
            btnFindHost.text = "찾는 중…"
        }
        Toast.makeText(this, "서버 IP를 찾는 중…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                var result: DiscoverResult? = null
                try {
                    result = withContext(Dispatchers.IO) { NetUtil.discoverServerHostDetailed(this@MainActivity) }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AppLog.e("ui", "자동 찾기 예외", t)
                }
                val r = result ?: DiscoverResult(NetUtil.serverHost(this@MainActivity), false)
                AppLog.i("ui", "자동 찾기: host=${r.host} open=${r.portOpen} probed=${r.probed.joinToString(",")}")
                if (isFinishing || isDestroyed) return@launch
                if (this@MainActivity::btnFindHost.isInitialized) {
                    btnFindHost.isEnabled = true
                    btnFindHost.text = "자동 찾기"
                }
                if (this@MainActivity::hostEt.isInitialized && r.host.isNotEmpty()) hostEt.setText(r.host)
                val msg = if (r.portOpen) {
                    "서버 발견: ${r.host}:${ServerService.PORT} (열림)"
                } else {
                    "포트 ${ServerService.PORT} 응답 없음 — ${r.host} 로 채웠습니다"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                refresh()
            } finally {
                findingHost.set(false)
            }
        }
    }

    /** v1.34: 서버 폰 자신의 핫스팟 IP 한 줄(잡힌 게 없으면 빈 문자열). */
    private fun serverIpLine(): String {
        val ips = NetUtil.localHotspotIps()
        if (ips.isEmpty()) return ""
        return "서버 IP: ${ips.first()}:${ServerService.PORT}"
    }

    private fun syncStatusSummary() {
        if (isConnecting) return
        val srvOn = ServerService.running
        val vpnOn = BraveVPNService.running
        val wgOn = WireGuardService.running
        val activeMode = BraveVPNService.currentActiveMode
        val ipLine = if (srvOn) serverIpLine() else ""
        fun desc(vararg lines: String): String = lines.filter { it.isNotEmpty() }.joinToString("\n")

        when {
            srvOn && vpnOn && activeMode == "local" -> updateStatus(
                "서버 + 이 폰 보호 실행 중",
                desc("SSID: ${LocalHotspot.ssid} | PW: ${LocalHotspot.pass}", ipLine, "이 폰 방화벽·광고차단·DNS 독립 활성"),
                Color.parseColor("#1565C0")
            )
            srvOn && vpnOn -> updateStatus(
                "서버 + 클라이언트 VPN 실행 중",
                desc("SSID: ${LocalHotspot.ssid} | 모드: ${activeMode.uppercase()}", ipLine),
                Color.parseColor("#1565C0")
            )
            srvOn -> updateStatus(
                "서버 실행 중",
                desc("SSID: ${LocalHotspot.ssid}", "PW: ${LocalHotspot.pass}", ipLine),
                Color.parseColor("#1565C0")
            )
            vpnOn && activeMode == "local" -> updateStatus(
                "이 폰 보호 VPN 실행 중",
                "서버 OFF 상태 · 토글 설정(방화벽·광고차단·DNS) 적용 중",
                Color.parseColor("#1B5E20")
            )
            vpnOn -> updateStatus(
                "클라이언트 연결됨",
                "모드: ${activeMode.uppercase()}",
                Color.parseColor("#2E7D32")
            )
            wgOn -> updateStatus(
                "WireGuard 연결됨",
                "S24+ 외부 IP 변경 적용됨",
                Color.parseColor("#6A1B9A")
            )
        }
    }

    private fun refresh() {
        val vpnOn = BraveVPNService.running
        val wgOn = WireGuardService.running
        val srvOn = ServerService.running
        val activeMode = BraveVPNService.currentActiveMode
        val coreAlive = XrayService.isCoreAlive()
        val ovState = OpenVpnController.state
        val ovOn = ovState == OpenVpnController.State.CONNECTED
        val ovActive = OpenVpnController.isActive()

        // v1.30: 상태 배너 그라디언트·인디케이터 점·최근 성공/실패 한 줄
        updateHeroVisuals(vpnOn, wgOn, srvOn, coreAlive, ovState, ovOn)

        // 상단 우측 [연결 끊기] 버튼: 살아 있는 연결이 하나라도 있으면 빨간색 강조 + 활성.
        val headerState = ConnectionStopPolicy.headerState(
            ConnectionFlags(
                braveVpn = vpnOn,
                wireGuard = wgOn,
                hotspotServer = srvOn,
                localHotspot = LocalHotspot.isActive(),
                embeddedXray = XrayService.running || XrayService.starting || XrayService.transitioning || coreAlive,
                tempOpenVpn = ovActive,
                connecting = isConnecting || OpenVpnController.isConnecting() ||
                    tempConnectPending || pendingVpnStart || tempAutoRunning.get()
            )
        )
        btnHeaderDisconnect.text = headerState.label
        btnHeaderDisconnect.isEnabled = headerState.enabled
        btnHeaderDisconnect.alpha = 1f
        if (headerState.highlighted) {
            UiKit.paintGradient(btnHeaderDisconnect, intArrayOf(0xFFD32F2F.toInt(), 0xFF9B1C1C.toInt()), 13f)
            btnHeaderDisconnect.setTextColor(Color.WHITE)
            btnHeaderDisconnect.elevation = UiKit.dp(this, 2f).toFloat()
        } else {
            UiKit.paintGradient(
                btnHeaderDisconnect,
                intArrayOf(0x26FFFFFF, 0x26FFFFFF), 13f, 1f, 0x40FFFFFF
            )
            btnHeaderDisconnect.setTextColor(0xB3FFFFFF.toInt())
            btnHeaderDisconnect.elevation = 0f
        }

        if (srvOn) {
            btnServer.text = "핫스팟 서버 중지 (실행 중)"
            UiKit.paint(btnServer, UiKit.FAIL)
        } else {
            btnServer.text = "핫스팟 서버 시작"
            UiKit.paint(btnServer, UiKit.ACCENT_DARK)
        }

        btnWg?.isEnabled = !vpnOn && !wgOn
        btnWgStop?.isEnabled = wgOn
        btnClientUdp.isEnabled = !wgOn && !isConnecting
        btnClientTcp.isEnabled = !wgOn && !isConnecting
        btnDisconnect.isEnabled = vpnOn || isConnecting
        btnLocalGuard.isEnabled = !wgOn && !isConnecting

        tvModeChip.text = when {
            vpnOn && activeMode == "local" && BraveVPNService.directLocalActive -> "이 폰 보호 · 직결"
            vpnOn && activeMode == "local" -> "이 폰 보호"
            vpnOn -> "핫스팟 ${activeMode.uppercase()}"
            wgOn -> "WireGuard"
            ovOn -> "임시 OpenVPN"
            ovState == OpenVpnController.State.CONNECTING || ovState == OpenVpnController.State.DISCONNECTING -> "임시 OpenVPN 연결 중"
            srvOn -> "핫스팟 서버"
            coreAlive -> "우회 준비됨"
            else -> "꺼짐"
        }
        val activeProfile = EmbeddedXrayManager.getActiveProfile(this)
        tvProfileChip.text = activeProfile?.name?.take(24) ?: "프로필 없음"

        if (wgOn) {
            btnLocalGuard.text = "WireGuard 실행 중 — 먼저 끄세요"
            UiKit.paint(btnLocalGuard, 0xFF9AA6B2.toInt(), 18f)
        } else if (vpnOn && activeMode == "local") {
            btnLocalGuard.text = "이 폰 보호 VPN 끄기"
            UiKit.paintGradient(btnLocalGuard, intArrayOf(0xFF8C2F2F.toInt(), 0xFF6E1F1F.toInt()), 18f)
        } else if (vpnOn) {
            btnLocalGuard.text = "이 폰 보호로 전환"
            UiKit.paintGradient(btnLocalGuard, intArrayOf(0xFF3A4A5A.toInt(), 0xFF2B3947.toInt()), 18f)
        } else {
            btnLocalGuard.text = "이 폰 보호 VPN 켜기"
            UiKit.paintGradient(btnLocalGuard, intArrayOf(UiTheme.ACCENT_DARK, UiTheme.ACCENT), 18f)
        }

        if (vpnOn && activeMode == "tcp") {
            btnClientUdp.text = "UDP 로 전환"
            UiKit.paint(btnClientUdp, 0xFF7C8A97.toInt())
            btnClientTcp.text = "TCP 연결됨"
            UiKit.paint(btnClientTcp, 0xFF00838F.toInt())
        } else if (vpnOn && activeMode == "udp") {
            btnClientUdp.text = "UDP 연결됨"
            UiKit.paint(btnClientUdp, UiKit.OK)
            btnClientTcp.text = "TCP 로 전환"
            UiKit.paint(btnClientTcp, 0xFF7C8A97.toInt())
        } else {
            btnClientUdp.text = "UDP · 게임용"
            UiKit.paint(btnClientUdp, UiKit.OK)
            btnClientTcp.text = "TCP · 웹·쇼핑용"
            UiKit.paint(btnClientTcp, 0xFF00838F.toInt())
        }

        if (!isConnecting && BraveVPNService.lastError.isEmpty() && (srvOn || vpnOn || wgOn)) {
            syncStatusSummary()
        } else if (!isConnecting && !srvOn && !vpnOn && !wgOn && !ovActive && BraveVPNService.lastError.isEmpty()) {
            if (ovState == OpenVpnController.State.FAILED) {
                updateStatus(
                    "임시 OpenVPN 실패",
                    OpenVpnController.lastError.ifEmpty { "서버 응답 없음" },
                    Color.RED
                )
            } else {
                updateStatus(
                    "대기 중",
                    if (coreAlive) "내장 우회 준비됨 · VPN 은 꺼짐" else "아래 버튼을 눌러 시작하세요",
                    UiKit.IDLE
                )
            }
        }

        adblockStatusTv?.text = getAdGuardStatus()
        dnsStatusTv?.text = getDnsStatus()
        syncFirewallCard()
        syncSplitCard()
        syncDohCard()
        syncTempOpenVpnCard()
        syncDashboard()

        // 접혀 있는 고급 영역에서도 핫스팟 서버가 켜졌는지는 보이게 한다.
        advancedArrow?.text = buildString {
            append("고급 · 핫스팟 서버 / WireGuard")
            if (srvOn) append(" · 서버 실행 중")
            append(if (advancedBody?.visibility == View.VISIBLE) "   ▴" else "   ▾")
        }
    }

    private fun syncFirewallCard() {
        val fwOn = FirewallManager.isEnabled(this)
        suppressFwSwitch = true
        swFirewallMain?.isChecked = fwOn
        suppressFwSwitch = false
        tvFwChip?.let { chip ->
            UiKit.repaintChip(
                chip,
                if (fwOn) "켜짐" else "꺼짐",
                if (fwOn) UiTheme.OK_BG else UiTheme.CHIP_BG,
                if (fwOn) UiTheme.OK_FG else UiTheme.INK_DIM
            )
        }
        firewallStatusTv?.text = FirewallManager.summaryText(this)
        val needUsage = FirewallManager.getMode(this) == FirewallManager.Mode.FOREGROUND_ONLY &&
            !ForegroundAppTracker.hasUsageAccess(this)
        btnUsageAccessMain?.visibility = if (needUsage) View.VISIBLE else View.GONE
        val needBattery = !ForegroundAppTracker.isBatteryOptimizationIgnored(this)
        btnBatteryOptMain?.visibility = if (needBattery) View.VISIBLE else View.GONE
        syncXrayCard()
    }

    private fun syncXrayCard() {
        val active = EmbeddedXrayManager.getActiveProfile(this)
        xrayProfileTv?.text = if (active != null) {
            val warn = if (active.warning.isNotEmpty()) "\n⚠ ${active.warning}" else ""
            "활성 프로필: ${active.name}\n${active.summary}$warn"
        } else {
            "저장된 프로필 없음 — [링크 붙여넣기]로 vless:// 또는 hysteria2:// 링크를 추가하세요"
        }

        val btn = btnXrayToggle
        val alive = XrayService.isCoreAlive()
        val offGrad = intArrayOf(UiTheme.ACCENT_DARK, UiTheme.ACCENT)
        val failGrad = intArrayOf(0xFFB3261E.toInt(), 0xFF7F1410.toInt())
        when {
            XrayService.starting || XrayService.transitioning -> {
                xrayStatusTv?.text = "◐ 내장 코어 시작/전환 중 (${XrayService.activeProfileName})…"
                xrayStatusTv?.setTextColor(UiKit.WARN)
                btn?.text = "내장 우회 시작 중…"
                btn?.let { UiKit.paintGradient(it, intArrayOf(0xFF8F5200.toInt(), 0xFFB26A00.toInt()), 16f) }
                tvXrayChip?.let { UiKit.repaintChip(it, "시작 중", UiTheme.WARN_BG, UiTheme.WARN_FG) }
            }
            alive -> {
                xrayStatusTv?.text = "● 내장 우회 실행 중 (127.0.0.1:${XrayService.socksPort})"
                xrayStatusTv?.setTextColor(UiKit.OK)
                btn?.text = "내장 우회 끄기 (실행 중)"
                btn?.let { UiKit.paintGradient(it, failGrad, 16f) }
                tvXrayChip?.let { UiKit.repaintChip(it, "실행 중", UiTheme.OK_BG, UiTheme.OK_FG) }
            }
            XrayService.running -> {
                xrayStatusTv?.text = "✕ 코어 응답 없음 — [내장 우회 끄기] 후 다시 켜거나 [진단]을 실행하세요"
                xrayStatusTv?.setTextColor(UiKit.FAIL)
                btn?.text = "내장 우회 끄기 (정리 필요)"
                btn?.let { UiKit.paintGradient(it, failGrad, 16f) }
                tvXrayChip?.let { UiKit.repaintChip(it, "응답 없음", UiTheme.FAIL_BG, UiTheme.FAIL_FG) }
            }
            XrayService.lastError.isNotEmpty() -> {
                xrayStatusTv?.text = "✕ 오류: ${XrayService.lastError}"
                xrayStatusTv?.setTextColor(UiKit.FAIL)
                btn?.text = "내장 우회 켜기 (VLESS · Hysteria2)"
                btn?.let { UiKit.paintGradient(it, offGrad, 16f) }
                tvXrayChip?.let { UiKit.repaintChip(it, "오류", UiTheme.FAIL_BG, UiTheme.FAIL_FG) }
            }
            else -> {
                xrayStatusTv?.text = "○ 꺼짐 · 링크만 넣어 두면 한 번에 켤 수 있어요"
                xrayStatusTv?.setTextColor(UiKit.INK_DIM)
                btn?.text = "내장 우회 켜기 (VLESS · Hysteria2)"
                btn?.let { UiKit.paintGradient(it, offGrad, 16f) }
                tvXrayChip?.let { UiKit.repaintChip(it, "꺼짐", UiTheme.CHIP_BG, UiTheme.INK_DIM) }
            }
        }

        xrayGuardTv?.text = when {
            BraveVPNService.running && BraveVPNService.directLocalActive && alive ->
                "이 폰 보호 VPN ● 켜짐 · 내장 우회 직결(가장 빠름)"
            BraveVPNService.running && BraveVPNService.directLocalActive ->
                "이 폰 보호 VPN ● 켜짐 · 내장 코어 재시작 대기(직결 유지)"
            BraveVPNService.running && alive ->
                "이 폰 보호 VPN ● 켜짐 · 내장 우회를 타고 모든 앱이 나감"
            BraveVPNService.running ->
                "이 폰 보호 VPN ● 켜짐 · 우회를 켜면 모든 앱에 적용"
            else ->
                "이 폰 보호 VPN ○ 꺼짐 · 핫스팟 공유만 할 땐 그대로 두세요"
        }
        xrayGuardTv?.setTextColor(if (BraveVPNService.running) UiKit.OK else UiKit.INK_FAINT)
    }

    override fun onDestroy() {
        OpenVpnController.removeStateListener(openVpnListener)
        try { statePulse?.cancel() } catch (_: Throwable) {}
        statePulse = null
        // super.onDestroy() → LifecycleActivity 가 ON_DESTROY 를 전파해 lifecycleScope(모든 폴링·예약 작업)를 취소한다.
        super.onDestroy()
    }

    private fun fallbackToSystemVpnSettings() {
        Toast.makeText(this, "시스템 VPN 설정 화면으로 이동합니다.", Toast.LENGTH_SHORT).show()
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun startEmbeddedXrayService(alsoStartLocalVpn: Boolean) {
        val active = EmbeddedXrayManager.getActiveProfile(this)
        if (active == null) {
            showImportXrayDialog(autoStartAfter = true, alsoStartLocalVpn = alsoStartLocalVpn)
            return
        }
        if (WireGuardService.running) {
            stopWireGuard()
        }
        try {
            val intent = Intent(this, XrayService::class.java)
                .setAction("start")
                .putExtra("profileId", active.id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            if (alsoStartLocalVpn && !BraveVPNService.running) {
                scheduleVpnStart(450) {
                    if (!BraveVPNService.running && !WireGuardService.running) {
                        selectedMode = "local"
                        pendingNetwork = null
                        requestVpnPermissionAndStart("127.0.0.1")
                    }
                }
            }
            launchUiDelayed(500) { refresh() }
        } catch (t: Throwable) {
            Toast.makeText(this, "내장 우회 시작 오류: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopEmbeddedXrayService() {
        stopEmbeddedXrayServiceInternal(silent = false)
    }

    private fun stopEmbeddedXrayServiceInternal(silent: Boolean) {
        try {
            if (XrayService.running || XrayService.starting || XrayService.transitioning) {
                startService(Intent(this, XrayService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, XrayService::class.java))
            }
        } catch (_: Throwable) {}
        if (!silent) syncXrayCard()
        launchUiDelayed(400) { refresh() }
    }

    private fun activateKoreaNormalMode() {
        stopEmbeddedXrayService()
        UpstreamProxyManager.setEnabled(this, false)
        ServerService.serverInstance?.clearDnsCache()
        BraveVPNService.localSocksInstance?.clearDnsCache()
        if (WireGuardService.running) {
            stopWireGuard()
        }
        syncXrayCard()
        Toast.makeText(this, "한국 일반 모드: 내장 우회·WireGuard 모두 OFF", Toast.LENGTH_SHORT).show()
    }

    private fun showImportXrayDialog(autoStartAfter: Boolean = false, alsoStartLocalVpn: Boolean = false) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clipText = try {
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        } catch (_: Throwable) { "" }

        val prefill = if (
            clipText.contains("vless://", ignoreCase = true) ||
            clipText.contains("hysteria2://", ignoreCase = true) ||
            clipText.contains("hy2://", ignoreCase = true) ||
            clipText.startsWith("{")
        ) clipText else ""

        val et = EditText(this).apply {
            hint = "vless://... 또는 hysteria2://... 링크(여러 줄 가능)를 붙여넣으세요"
            setSingleLine(false)
            minLines = 4
            maxLines = 8
            textSize = 12f
            setText(prefill)
            setPadding(24, 20, 24, 20)
        }

        AlertDialog.Builder(this)
            .setTitle("VLESS+Reality · Hysteria2 링크 붙여넣기")
            .setMessage("오라클 서버 설치 결과(vless://... 또는 hysteria2://...)를 통째로 붙여넣으면 자동 저장됩니다.")
            .setView(et)
            .setPositiveButton("저장") { _, _ ->
                val res = EmbeddedXrayManager.importLinks(this, et.text.toString())
                syncXrayCard()
                if (res.error.isNotEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("가져오기 실패")
                        .setMessage(res.error)
                        .setPositiveButton("확인", null)
                        .show()
                } else {
                    val activeName = res.activeProfile?.name ?: "프로필"
                    val msg = buildString {
                        append("${res.addedCount}개 프로필 저장 완료\n활성: $activeName")
                        if (res.warnings.isNotEmpty()) {
                            append("\n\n⚠️ 참고:\n").append(res.warnings.joinToString("\n"))
                        }
                    }
                    if (res.warnings.isNotEmpty()) {
                        AlertDialog.Builder(this)
                            .setTitle("프로필 저장됨")
                            .setMessage(msg)
                            .setPositiveButton("확인", null)
                            .show()
                    } else {
                        Toast.makeText(this, "${res.addedCount}개 저장됨 ($activeName)", Toast.LENGTH_SHORT).show()
                    }
                    if (autoStartAfter || XrayService.running) {
                        startEmbeddedXrayService(alsoStartLocalVpn = alsoStartLocalVpn)
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 현재 활성 프로필의 원본 링크(vless:// · hysteria2://)를 클립보드로 복사한다. */
    private fun copyActiveProfileUri() {
        val active = EmbeddedXrayManager.getActiveProfile(this)
        if (active == null) {
            Toast.makeText(this, "복사할 프로필이 없습니다. [📋 링크 붙여넣기]로 먼저 추가하세요.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("myinternet-profile", active.uri))
            Toast.makeText(
                this,
                "링크가 복사되었습니다 (${active.name}) — 다른 폰에서 [📋 링크 붙여넣기]로 붙이세요",
                Toast.LENGTH_LONG
            ).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "복사 실패: ${t.message ?: "클립보드 오류"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showProfilePickerDialog() {
        val list = EmbeddedXrayManager.getProfiles(this)
        if (list.isEmpty()) {
            showImportXrayDialog()
            return
        }
        val activeId = EmbeddedXrayManager.getActiveProfileId(this)
        val labels = list.map { p ->
            val mark = if (p.id == activeId) "● " else "○ "
            "$mark${p.name}\n   ${p.summary}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("저장된 우회 프로필 (${list.size}개)")
            .setItems(labels) { _, idx ->
                val chosen = list[idx]
                EmbeddedXrayManager.setActiveProfileId(this, chosen.id)
                syncXrayCard()
                Toast.makeText(this, "선택됨: ${chosen.name}", Toast.LENGTH_SHORT).show()
                if (XrayService.running || XrayService.starting || XrayService.transitioning) {
                    startEmbeddedXrayService(alsoStartLocalVpn = false)
                }
            }
            .setPositiveButton("📋 활성 링크 복사") { _, _ -> copyActiveProfileUri() }
            .setNeutralButton("선택 프로필 삭제") { _, _ ->
                val current = EmbeddedXrayManager.getActiveProfile(this)
                if (current != null) {
                    EmbeddedXrayManager.deleteProfile(this, current.id)
                    syncXrayCard()
                    Toast.makeText(this, "삭제됨: ${current.name}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun buildEmbeddedXrayCard(): LinearLayout {
        val card = UiKit.card(this, fill = UiKit.SURFACE)

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            UiKit.text(this, "내장 우회 · VLESS / Hysteria2", 14f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        tvXrayChip = UiKit.chip(this, "꺼짐", UiKit.INK_DIM, UiTheme.CHIP_BG)
        titleRow.addView(tvXrayChip)
        val statusTv = UiKit.text(this, "", 12f, UiKit.INK_DIM, bold = true).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 6f), 0, UiKit.dp(this@MainActivity, 2f))
            maxLines = 3
        }
        xrayStatusTv = statusTv
        val guardTv = UiKit.text(this, "", 11f, UiKit.INK_FAINT).apply {
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8f))
        }
        xrayGuardTv = guardTv
        val profileTv = UiKit.text(this, "", 11f, UiKit.INK_DIM).apply {
            setBackground(UiKit.rounded(this@MainActivity, 10f, UiKit.SURFACE_SOFT))
            setPadding(UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f),
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f))
            maxLines = 4
        }
        xrayProfileTv = profileTv

        val manageRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnPaste = UiKit.button(
            this, "링크 붙여넣기", 0xFF37474F.toInt(), heightDp = 42f, sizeSp = 12f
        ).apply { setOnClickListener { showImportXrayDialog() } }
        val btnPick = UiKit.button(
            this, "프로필 선택", 0xFFE7EDF4.toInt(), UiKit.ACCENT_DARK, heightDp = 42f, sizeSp = 12f
        ).apply { setOnClickListener { showProfilePickerDialog() } }
        manageRow.addView(btnPaste, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 42f), 1f).apply {
            rightMargin = UiKit.dp(this@MainActivity, 4f)
        })
        manageRow.addView(btnPick, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 42f), 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 4f)
        })

        val toggleBtn = Button(this).apply {
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            stateListAnimator = null
            elevation = UiKit.dp(this@MainActivity, 2.5f).toFloat()
            setBackground(UiKit.withRipple(this@MainActivity, UiKit.gradient(this@MainActivity, intArrayOf(UiTheme.ACCENT_DARK, UiTheme.ACCENT), 16f)))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                if (XrayService.running || XrayService.starting || XrayService.transitioning) {
                    stopEmbeddedXrayService()
                } else {
                    startEmbeddedXrayService(alsoStartLocalVpn = false)
                }
            }
        }
        btnXrayToggle = toggleBtn

        val oneTapRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnChinaAll = UiKit.gradientButton(
            this, "중국 전체 켜기",
            intArrayOf(0xFFB71C1C.toInt(), 0xFF7F1010.toInt()),
            heightDp = 46f, sizeSp = 12f, elevationDp = 2.5f
        ).apply { setOnClickListener { startEmbeddedXrayService(alsoStartLocalVpn = true) } }
        val btnKoreaNormal = UiKit.button(
            this, "한국 일반 (모두 끄기)", 0xFFE7EDF4.toInt(), UiKit.INK_DIM, heightDp = 46f, sizeSp = 12f
        ).apply { setOnClickListener { activateKoreaNormalMode() } }
        oneTapRow.addView(btnChinaAll, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 46f), 1f).apply {
            rightMargin = UiKit.dp(this@MainActivity, 4f)
        })
        oneTapRow.addView(btnKoreaNormal, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 46f), 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 4f)
        })

        card.addView(titleRow)
        card.addView(statusTv)
        card.addView(guardTv)
        card.addView(profileTv, LinearLayout.LayoutParams(-1, -2))
        card.addView(manageRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        card.addView(toggleBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 46f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        card.addView(oneTapRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        syncXrayCard()
        return card
    }

    // ── 상단 우측 [연결 끊기] · 전체 연결 정리 ─────────────────────────

    private fun currentConnectionFlags(): ConnectionFlags = ConnectionFlags(
        braveVpn = BraveVPNService.running,
        wireGuard = WireGuardService.running,
        hotspotServer = ServerService.running,
        localHotspot = LocalHotspot.isActive(),
        embeddedXray = XrayService.running || XrayService.starting || XrayService.transitioning || XrayService.isCoreAlive(),
        tempOpenVpn = OpenVpnController.isActive(),
        connecting = isConnecting || OpenVpnController.isConnecting() ||
            tempConnectPending || pendingVpnStart || tempAutoRunning.get()
    )

    /**
     * 상단 우측 [연결 끊기]: 살아 있는 모든 연결(임시 OpenVPN · 이 폰 보호 VPN · WireGuard ·
     * 내장 우회 Xray · 핫스팟 ServerService)을 정해진 순서로 안전하게 종료한다.
     * v1.30: 아직 시작 단계(예약된 지연 시작·자동 찾기·권한 대기)인 작업도 함께 취소한다.
     * v1.32: 로컬 핫스팟까지 포함해 모두 정리하고 프로세스 네트워크 고정을 해제한 뭐
     *        앱 자체도 finishAndRemoveTask() + killProcess() 로 완전히 종료한다.
     */
    /**
     * v1.36: 상단 [연결 끊기] 시 연결된 Wi-Fi까지 중단한다.
     *  서버 폰: 로컬 핫스팟 예약 종료 + ServerService 중지.
     *  클라이언트 폰: 현재 Wi-Fi 연결 해제 시도(disconnect/disableNetwork).
     *  Android 10+ 에서는 설정에서 수동 연결한 Wi-Fi를 앱이 강제로 끊는 것이 제한될 수 있어
     *  결과는 로그로 남긴다.
     */
    @Suppress("DEPRECATION")
    private fun stopConnectedWifi() {
        try { LocalHotspot.stop() } catch (_: Throwable) {}
        try { stopService(Intent(this, ServerService::class.java)) } catch (_: Throwable) {}
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo
            val netId = info?.networkId ?: -1
            val ssid = info?.ssid ?: ""
            var disconnected = false
            try { disconnected = wm.disconnect() } catch (_: Throwable) {}
            var disabled = false
            if (netId >= 0) {
                try { disabled = wm.disableNetwork(netId) } catch (_: Throwable) {}
            }
            AppLog.i("ui", "연결된 Wi-Fi 중단 시도 ssid=$ssid netId=$netId disconnect=$disconnected disable=$disabled")
        } catch (t: Throwable) {
            AppLog.e("ui", "Wi-Fi 중단 실패", t)
        }
    }

    private fun disconnectAllConnections() {
        if (appExitStarted) return
        val flags = currentConnectionFlags()
        val plan = ConnectionStopPolicy.plan(flags)
        // 예약된 시작·임시 OpenVPN 자동 찾기·지연 연결을 먼저 모두 무효화한다.
        tempAutoCancel.set(true)
        tempConnectSeq.cancel()
        tempSuppressFailover = true
        tempWasConnected = false
        tempFailoverAttempts = 0
        pendingTempSeq = 0
        pendingTempServer = null
        tempConnectPending = false
        vpnStartGate.cancel()
        pendingVpnStart = false
        tempProgressText = ""
        if (!plan.needed || !plan.exitApp) {
            // v1.36: 끊을 VPN·서버가 없어도 연결된 Wi-Fi(핫스팟 포함)는 중단한다.
            stopConnectedWifi()
            Toast.makeText(this, "연결된 Wi-Fi를 중단했습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        isConnecting = false
        pendingHost = ""
        pendingNetwork = null
        cancelConnectTimeout()

        if (plan.cancelPendingConnect) {
            try { stopService(Intent(this, BraveVPNService::class.java)) } catch (_: Throwable) {}
            if (OpenVpnController.isConnecting()) {
                try { OpenVpnController.disconnect(this) } catch (_: Throwable) {}
            }
        }

        for (target in plan.targets) {
            try {
                when (target) {
                    StopTarget.TEMP_OPENVPN -> OpenVpnController.disconnect(this)
                    StopTarget.BRAVE_VPN -> stopClientSafely(silent = true)
                    StopTarget.WIREGUARD -> stopWireGuardInternal(silent = true)
                    StopTarget.EMBEDDED_XRAY -> stopEmbeddedXrayServiceInternal(silent = true)
                    StopTarget.HOTSPOT_SERVER -> {
                        LocalHotspot.stop()
                        stopService(Intent(this, ServerService::class.java))
                        if (this::qrView.isInitialized) qrView.visibility = View.GONE
                    }
                }
            } catch (t: Throwable) {
                AppLog.e("ui", "연결 끊기 실패: $target", t)
            }
        }

        lastTx = 0L
        lastRx = 0L
        // v1.36: 연결된 Wi-Fi(핫스팟)까지 중단한다.
        stopConnectedWifi()
        // v1.32: 터널·프로세스에 남은 Wi-Fi 네트워크 고정을 먼저 원복한다.
        try {
            (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
                ?.bindProcessToNetwork(null)
        } catch (_: Throwable) {}

        // v1.32: 상단 [연결 끊기]는 모든 연결을 정리한 뒤 앱 자체도 완전히 종료한다.
        AppLog.i("ui", "상단 [연결 끊기] → 모든 연결 종료 후 앱 종료")
        updateStatus("종료 중...", "모든 연결을 끊고 앱을 종료합니다", UiKit.IDLE)
        Toast.makeText(this, "모든 연결을 끊고 앱을 종료합니다.", Toast.LENGTH_SHORT).show()
        beginAppExit()
    }

    // ── 차단 우회용 임시 OpenVPN UI/자동화 ────────────────────────────

    private fun loadTempCheckUrl(): String =
        getSharedPreferences(PREFS_TEMP_OPENVPN, MODE_PRIVATE)
            .getString(KEY_TEMP_CHECK_URL, SiteAccessChecker.DEFAULT_CHECK_URL)
            ?: SiteAccessChecker.DEFAULT_CHECK_URL

    private fun saveTempCheckUrl(url: String) {
        getSharedPreferences(PREFS_TEMP_OPENVPN, MODE_PRIVATE)
            .edit().putString(KEY_TEMP_CHECK_URL, url).apply()
    }

    /** v1.27: 한국(KR) 서버 제외 토글 설정 — 기본값 true(제외함). */
    private fun loadTempExcludeKr(): Boolean =
        getSharedPreferences(PREFS_TEMP_OPENVPN, MODE_PRIVATE)
            .getBoolean(KEY_TEMP_EXCLUDE_KR, true)

    private fun saveTempExcludeKr(excludeKr: Boolean) {
        getSharedPreferences(PREFS_TEMP_OPENVPN, MODE_PRIVATE)
            .edit().putBoolean(KEY_TEMP_EXCLUDE_KR, excludeKr).apply()
    }

    /** v1.28: 미국(US) 서버 우선 토글 설정 — 기본값 true(미국 우선). */
    private fun loadTempPreferUs(): Boolean =
        getSharedPreferences(PREFS_TEMP_OPENVPN, MODE_PRIVATE)
            .getBoolean(KEY_TEMP_PREFER_US, true)

    private fun saveTempPreferUs(preferUs: Boolean) {
        getSharedPreferences(PREFS_TEMP_OPENVPN, MODE_PRIVATE)
            .edit().putBoolean(KEY_TEMP_PREFER_US, preferUs).apply()
    }

    /**
     * v1.29: 시도 순서는 [tempCandidates] 그대로 — [OpenVpnProbe.rankUsable]이 속도 빠른 순
     * (빠름 → 보통 → 느림, 같은 등급 안에서는 지연이 짧고 회선 속도가 빠른 순)으로 정렬해 둔다.
     * v1.28의 '미국 우선' 설정은 후보 150개를 뽑을 때(selectTop)만 쓰고, 검증 후 체크 순서는 바꾸지 않는다.
     */
    private fun preferredCandidates(): List<ServerProbe> = tempCandidates

    /** v1.29: 후보의 국가 표기 — 국가 코드(US 등), 없으면 국가명. */
    private fun tempCountryLabel(p: ServerProbe): String =
        p.server.countryShort.ifBlank { p.server.country }

    /** v1.29: 후보 요약 한 줄 — 예: "US · 45ms · 빠름". */
    private fun tempProbeSummary(p: ServerProbe): String =
        "${tempCountryLabel(p)} · ${p.latencyMs}ms · ${OpenVpnProbe.speedGradeOf(p).label}"

    /** v1.29: 후보 상세 한 줄 — 예: "US · UDP · 45ms · 빠름 · 120 Mbps". */
    private fun tempProbeDetail(p: ServerProbe): String {
        val mbps = String.format(java.util.Locale.US, "%.0f Mbps", p.server.speedMbps)
        return "${tempCountryLabel(p)} · ${p.proto.uppercase()} · ${p.latencyMs}ms · " +
            "${OpenVpnProbe.speedGradeOf(p).label} · $mbps"
    }

    /** v1.29: 지금 연결된(또는 연결 시도 중인) 서버의 프로브 결과. 후보에 없으면 null. */
    private fun tempActiveProbe(): ServerProbe? {
        val ip = tempCurrentServerIp
        if (ip.isNotEmpty()) {
            tempCandidates.firstOrNull { it.server.ip == ip }?.let { return it }
        }
        val label = OpenVpnController.activeLabel
        if (label.isNotEmpty()) {
            return tempCandidates.firstOrNull { label.contains(it.server.ip) }
        }
        return null
    }

    /** 화면 입력란의 "열림 확인할 주소" (비어 있으면 사이트 확인을 건넌다). */
    private fun currentTempCheckUrl(): String {
        val et = tempCheckUrlEt
        if (et != null) return et.text?.toString()?.trim().orEmpty()
        return loadTempCheckUrl().trim()
    }

    private fun buildTempOpenVpnCard(): LinearLayout {
        val card = UiKit.card(this, fill = UiKit.SURFACE)

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            UiKit.text(this, "임시 OpenVPN (공개 VPNGate)", 14f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        titleRow.addView(UiKit.chip(this, "차단 시에만", 0xFF4A148C.toInt(), 0xFFEDE7F6.toInt()))

        val desc = UiKit.text(
            this,
            "Cloudflare 'Sorry, you have been blocked' 등으로 내장 우회가 막힐 때만 쓰는 임시 통로입니다.\n" +
                "최신 공개 OpenVPN 목록에서 최대 150개를 뽑아(같은 /16 대역·한 나라가 독점하지 않게 다양하게, 한국 서버 제외 토글이 켜져 있으면 KR 서버 제외, 미국 우선 토글이 켜져 있으면 상위 후보 추출 때 US 서버를 먼저 포함) 연결·속도를 병렬로 검증하고, " +
                "검증 결과는 속도 빠른 순(빠름 → 보통 → 느림, 같은 등급 안에서는 지연이 짧고 회선 속도가 빠른 순)으로 정렬해 확인 주소가 실제로 열리는 서버가 나올 때까지 자동으로 다음 후보(최대 25개)를 시도합니다.",
            11f, UiKit.INK_DIM
        ).apply { setPadding(0, UiKit.dp(this@MainActivity, 6f), 0, UiKit.dp(this@MainActivity, 4f)) }

        // v1.30: 상태 칩 + 등급별 후보 개수 한눈에 보기
        val tempChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, UiKit.dp(this@MainActivity, 8f))
        }
        tvTempChip = UiKit.chip(this, "꺼짐", UiKit.INK_DIM, UiTheme.CHIP_BG)
        tvTempGradeCounts = UiKit.text(this, "", 11f, UiKit.INK_DIM, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tempChipRow.addView(tvTempChip)
        tempChipRow.addView(tvTempGradeCounts, LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 8f)
        })

        // v1.26: 연결 뒤 정말 열리는지 확인할 주소 (기본값 https://kr49.topgirl.co, 수정·저장 가능)
        val urlLabel = UiKit.text(
            this, "열림 확인할 주소 (선택)", 11f, UiKit.INK_DIM, bold = true
        ).apply { setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 4f)) }
        val urlEt = EditText(this).apply {
            setText(loadTempCheckUrl())
            hint = SiteAccessChecker.DEFAULT_CHECK_URL
            textSize = 12f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setTextColor(UiKit.INK)
            setHintTextColor(UiKit.INK_FAINT)
            setBackground(UiKit.rounded(this@MainActivity, 10f, 0xFFF7F4FC.toInt(), 1f, 0xFFE1D9F2.toInt()))
            setPadding(
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f),
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f)
            )
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    saveTempCheckUrl(s?.toString()?.trim().orEmpty())
                    if (!tempAutoRunning.get()) syncTempOpenVpnCard()
                }
            })
        }
        tempCheckUrlEt = urlEt

        // v1.27: 한국 서버 제외 온/오프 토글 (기본값 ON, SharedPreferences "temp_openvpn" / exclude_kr 에 저장)
        val excludeKrSwitch = Switch(this).apply {
            text = "한국 서버 제외 (KR)"
            textSize = 13f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = loadTempExcludeKr()
            setOnCheckedChangeListener { _, isChecked ->
                saveTempExcludeKr(isChecked)
                onTempExcludeKrChanged(isChecked)
            }
        }
        swTempExcludeKr = excludeKrSwitch
        val excludeKrDesc = UiKit.text(
            this,
            "켜면 상위 후보에서 한국(KR) 서버를 빼고 뽑습니다. 한국 통신사에서 막힌 사이트는 한국 서버를 타도 똑같이 막히니 기본 켬으로 두세요.",
            10f, UiKit.INK_FAINT
        ).apply {
            setPadding(UiKit.dp(this@MainActivity, 2f), UiKit.dp(this@MainActivity, 2f), 0, 0)
        }
        val excludeKrBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(UiKit.rounded(this@MainActivity, 12f, 0xFFFAF8FF.toInt(), 1f, 0xFFE6DEF6.toInt()))
            setPadding(
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 6f),
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 6f)
            )
        }
        excludeKrBox.addView(excludeKrSwitch)
        excludeKrBox.addView(excludeKrDesc)

        // v1.28: 미국(US) 서버 우선 토글 (기본값 ON, SharedPreferences "temp_openvpn" / prefer_us 에 저장)
        val preferUsSwitch = Switch(this).apply {
            text = "미국(US) 서버 우선"
            textSize = 13f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = loadTempPreferUs()
            setOnCheckedChangeListener { _, isChecked ->
                saveTempPreferUs(isChecked)
                onTempPreferUsChanged(isChecked)
            }
        }
        swTempPreferUs = preferUsSwitch
        val preferUsDesc = UiKit.text(
            this,
            "켜면 상위 150개 후보를 뽑을 때 미국(US) 서버를 먼저 담습니다(그 안에서도 VPNGate 측정 속도가 빠른 순). 실제 연결·열림 체크는 어느 나라든 속도 빠른 순서로 진행합니다.",
            10f, UiKit.INK_FAINT
        ).apply {
            setPadding(UiKit.dp(this@MainActivity, 2f), UiKit.dp(this@MainActivity, 2f), 0, 0)
        }
        val preferUsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(UiKit.rounded(this@MainActivity, 12f, 0xFFFAF8FF.toInt(), 1f, 0xFFE6DEF6.toInt()))
            setPadding(
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 6f),
                UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 6f)
            )
        }
        preferUsBox.addView(preferUsSwitch)
        preferUsBox.addView(preferUsDesc)

        val statusTv = UiKit.text(this, "○ 꺼짐 · 필요할 때만 한 번 누르세요", 12f, UiKit.INK_DIM, bold = true).apply {
            setBackground(UiKit.rounded(this@MainActivity, 12f, UiTheme.SURFACE_SOFT, 1f, UiKit.BORDER))
            setPadding(UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 10f),
                UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 10f))
            maxLines = 6
        }
        tvTempVpnStatus = statusTv

        val autoBtn = UiKit.gradientButton(
            this, "열리는 서버 자동 찾기 (최대 150개)",
            intArrayOf(0xFF4A148C.toInt(), 0xFF7B1FA2.toInt()),
            heightDp = 48f, sizeSp = 13f, elevationDp = 3f
        ).apply { setOnClickListener { startTempVpnAuto() } }
        btnTempVpnAuto = autoBtn

        // v1.26: 수동 선택·차단 시 다른 대역 후보로 한 번에 넘어가기
        val nextBtn = UiKit.button(
            this, "다음 서버 시도", 0xFFEDE7F6.toInt(), 0xFF4A148C.toInt(), heightDp = 40f, sizeSp = 12f
        ).apply { setOnClickListener { tryNextTempServer() } }
        btnTempVpnNext = nextBtn

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val listBtn = UiKit.button(
            this, "후보 목록 보기", 0xFFEDE7F6.toInt(), 0xFF4A148C.toInt(), heightDp = 40f, sizeSp = 12f
        ).apply { setOnClickListener { showTempCandidatesDialog() } }
        btnTempVpnList = listBtn
        val stopBtn = UiKit.button(
            this, "임시 OpenVPN 끄기", 0xFFF3E5F5.toInt(), 0xFF6A1B9A.toInt(), heightDp = 40f, sizeSp = 12f
        ).apply { setOnClickListener { stopTempOpenVpn() } }
        btnTempVpnStop = stopBtn
        row.addView(listBtn, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 40f), 1f).apply {
            rightMargin = UiKit.dp(this@MainActivity, 5f)
        })
        row.addView(stopBtn, LinearLayout.LayoutParams(0, UiKit.dp(this@MainActivity, 40f), 1f).apply {
            leftMargin = UiKit.dp(this@MainActivity, 5f)
        })

        val note = UiKit.text(
            this,
            "· VPNGate.net 공개 API 사용 · 무료 계정(vpn/vpn) 자동 입력 · 내장 우회가 아니라 마지막 수단으로만 쓰세요.\n" +
                "· 확인 주소를 비워 두면 사이트 확인 없이 연결만 합니다. 차단되면 [다음 서버 시도]로 다른 대역으로 넘어가세요.",
            10f, UiKit.INK_FAINT
        ).apply { setPadding(0, UiKit.dp(this@MainActivity, 8f), 0, 0) }

        card.addView(titleRow)
        card.addView(desc)
        card.addView(tempChipRow, LinearLayout.LayoutParams(-1, -2))
        card.addView(urlLabel)
        card.addView(urlEt, LinearLayout.LayoutParams(-1, -2))
        card.addView(excludeKrBox, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        card.addView(preferUsBox, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 6f)
        })
        card.addView(statusTv, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        card.addView(autoBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 46f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 10f)
        })
        card.addView(nextBtn, LinearLayout.LayoutParams(-1, UiKit.dp(this@MainActivity, 40f)).apply {
            topMargin = UiKit.dp(this@MainActivity, 6f)
        })
        card.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(this@MainActivity, 8f)
        })
        card.addView(note)
        return card
    }

    /** v1.27: 한국 서버 제외 토글 변경 시 캐시 후보를 바로 맞추고 안내한다. */
    private fun onTempExcludeKrChanged(excludeKr: Boolean) {
        if (excludeKr) {
            val before = tempCandidates.size
            val filtered = tempCandidates.filterNot { VpnGateSelector.isKorean(it.server) }
            if (filtered.size != before) {
                tempCandidates = filtered
                AppLog.i("openvpn", "한국 서버 제외 ON — 캐시 후보에서 한국 서버 ${before - filtered.size}개 제외 (남은 ${filtered.size}개)")
                tempCandidatesEmptyNote = if (filtered.isEmpty()) {
                    "○ 꺼짐 · 캐시 후보가 모두 한국 서버라 비었습니다 — [열리는 서버 자동 찾기]를 다시 누르세요"
                } else ""
            }
        } else if (tempCandidates.isEmpty() && tempCandidatesEmptyNote.isNotEmpty()) {
            tempCandidatesEmptyNote = "○ 꺼짐 · [열리는 서버 자동 찾기]를 다시 누르면 한국 서버도 포함해 찾습니다"
        }
        val msg = when {
            excludeKr && tempCandidates.isNotEmpty() ->
                "한국 서버 제외 ON — 캐시 후보 ${tempCandidates.size}개에서 KR 서버를 뺐습니다"
            excludeKr -> "한국 서버 제외 ON — 다음 자동 찾기부터 한국(KR) 서버를 뺍니다"
            else -> "한국 서버 제외 OFF — 다음 자동 찾기부터 한국 서버도 포함합니다"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        if (!tempAutoRunning.get()) syncTempOpenVpnCard()
    }

    /** v1.28: 미국(US) 우선 토글 변경 시 안내한다. 이 설정은 상위 후보 추출(selectTop)에만 쓰이고 체크 순서는 항상 속도순이다 (v1.29). */
    private fun onTempPreferUsChanged(preferUs: Boolean) {
        AppLog.i("openvpn", "미국(US) 우선 토글=${if (preferUs) "ON" else "OFF"}")
        val msg = if (preferUs) {
            "미국(US) 우선 ON — 상위 후보 추출 때 미국 서버를 먼저 담습니다(체크는 속도순)"
        } else {
            "미국(US) 우선 OFF — 전체 국가에서 속도순으로 상위 후보를 뽑습니다(체크는 속도순)"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        if (!tempAutoRunning.get()) syncTempOpenVpnCard()
    }

    private fun syncTempOpenVpnCard() {
        val statusTv = tvTempVpnStatus ?: return
        val autoBtn = btnTempVpnAuto ?: return
        val st = OpenVpnController.state
        val busy = tempAutoRunning.get()
        val pending = tempConnectPending && !busy
        val hasUrl = currentTempCheckUrl().isNotEmpty()

        autoBtn.isEnabled = !busy && !pending && st != OpenVpnController.State.CONNECTING && st != OpenVpnController.State.DISCONNECTING
        autoBtn.alpha = if (autoBtn.isEnabled) 1f else 0.55f
        swTempExcludeKr?.let {
            it.isEnabled = !busy
            it.alpha = if (!busy) 1f else 0.55f
        }
        swTempPreferUs?.let {
            it.isEnabled = !busy
            it.alpha = if (!busy) 1f else 0.55f
        }
        autoBtn.text = when {
            busy -> "열리는 서버 찾는 중…"
            st == OpenVpnController.State.CONNECTED ->
                if (hasUrl) "다시 열리는 서버 자동 찾기" else "다시 추출해서 더 빠른 서버로 연결"
            hasUrl -> "열리는 서버 자동 찾기 (최대 150개)"
            else -> "자동 추출 · 테스트 · 연결 (최대 150개)"
        }

        val text: String
        val color: Int
        when {
            busy -> {
                val progress = tempProgressText.ifEmpty { "◐ 열리는 서버 자동 찾기 준비 중…" }
                text = progress + (if (tempCheckBadge.isNotEmpty()) "\n${tempCheckBadge}" else "")
                color = if (tempCheckBlocked) UiKit.FAIL else UiKit.WARN
            }
            st == OpenVpnController.State.CONNECTED -> {
                // v1.29: 연결 완료 배너 — 예: "● 임시 OpenVPN 연결됨 · US · 45ms · 빠름 · 120 Mbps (45.1.1.1)"
                val active = tempActiveProbe()
                val base = if (active != null) {
                    val mbps = String.format(java.util.Locale.US, "%.0f Mbps", active.server.speedMbps)
                    "● 임시 OpenVPN 연결됨 · ${tempCountryLabel(active)} · ${active.latencyMs}ms · " +
                        "${OpenVpnProbe.speedGradeOf(active).label} · $mbps (${active.server.ip})"
                } else {
                    "● 임시 OpenVPN 연결됨 · ${OpenVpnController.activeLabel.ifEmpty { "서버" }}"
                }
                text = if (tempCheckBadge.isNotEmpty()) "$base\n${tempCheckBadge}" else base
                color = when {
                    tempCheckBlocked -> UiKit.FAIL
                    tempCheckBadge.startsWith("◐") || tempCheckBadge.startsWith("⚠") -> UiKit.WARN
                    else -> UiKit.OK
                }
            }
            st == OpenVpnController.State.CONNECTING -> {
                // v1.29: 연결 진행 중에도 등급을 보여준다 — 예: "◐ 임시 OpenVPN 연결 중… US · 45.1.1.1 · 45ms · 빠름"
                val active = tempActiveProbe()
                text = tempProgressText.ifEmpty {
                    if (active != null) {
                        "◐ 임시 OpenVPN 연결 중… ${tempCountryLabel(active)} ${active.server.ip} · " +
                            "${active.latencyMs}ms · ${OpenVpnProbe.speedGradeOf(active).label} 확인 중"
                    } else {
                        "◐ 임시 OpenVPN 연결 중… ${OpenVpnController.activeLabel}"
                    }
                }
                color = UiKit.WARN
            }
            st == OpenVpnController.State.DISCONNECTING -> {
                text = "◐ 임시 OpenVPN 끄는 중…"
                color = UiKit.WARN
            }
            st == OpenVpnController.State.FAILED -> {
                text = "✕ ${OpenVpnController.lastError.ifEmpty { "연결 실패" }}"
                color = UiKit.FAIL
            }
            else -> {
                if (tempConnectPending) {
                    text = "◐ 임시 OpenVPN 연결 준비 중…"
                    color = UiKit.WARN
                } else if (tempLastError.isNotEmpty()) {
                    text = "✕ $tempLastError"
                    color = UiKit.FAIL
                } else if (tempCandidates.isNotEmpty()) {
                    val first = tempCandidates.first()
                    val krNote = if (loadTempExcludeKr()) " · 한국 제외" else ""
                    val usNote = if (loadTempPreferUs()) " · 미국 우선(후보 추출)" else ""
                    text = "○ 꺼짐 · 연결 가능한 후보 ${tempCandidates.size}개 (1위 ${tempProbeSummary(first)})$krNote$usNote"
                    color = UiKit.INK_DIM
                } else if (tempCandidatesEmptyNote.isNotEmpty()) {
                    text = tempCandidatesEmptyNote
                    color = UiKit.INK_DIM
                } else {
                    text = "○ 꺼짐 · 필요할 때만 한 번 누르세요"
                    color = UiKit.INK_DIM
                }
            }
        }
        statusTv.text = text
        // v1.30: 상태 패널을 상태 색에 맞는 부드러운 배경 + 보더로 칠한다(대비 좋은 진한 글자색).
        when (color) {
            UiKit.FAIL -> {
                statusTv.setBackground(UiKit.rounded(this, 12f, UiTheme.FAIL_BG, 1f, 0xFFF2B8B8.toInt()))
                statusTv.setTextColor(UiTheme.FAIL_FG)
            }
            UiKit.WARN -> {
                statusTv.setBackground(UiKit.rounded(this, 12f, UiTheme.WARN_BG, 1f, 0xFFF0D3A6.toInt()))
                statusTv.setTextColor(UiTheme.WARN_FG)
            }
            UiKit.OK -> {
                statusTv.setBackground(UiKit.rounded(this, 12f, UiTheme.OK_BG, 1f, 0xFFB4DFCB.toInt()))
                statusTv.setTextColor(UiTheme.OK_FG)
            }
            else -> {
                statusTv.setBackground(UiKit.rounded(this, 12f, UiTheme.SURFACE_SOFT, 1f, UiKit.BORDER))
                statusTv.setTextColor(UiTheme.INK_DIM)
            }
        }

        // v1.30: 상태 칩 + 등급별 후보 개수
        val excludeKrNow = loadTempExcludeKr()
        val filteredCands = preferredCandidates().filterNot { excludeKrNow && VpnGateSelector.isKorean(it.server) }
        tvTempGradeCounts?.text = if (filteredCands.isEmpty()) "" else TempCandidateFilter.summary(filteredCands)
        tvTempChip?.let { chip ->
            val (label, bg, fg) = when {
                busy -> Triple("찾는 중", UiTheme.WARN_BG, UiTheme.WARN_FG)
                st == OpenVpnController.State.CONNECTED -> Triple("연결됨", UiTheme.OK_BG, UiTheme.OK_FG)
                st == OpenVpnController.State.CONNECTING -> Triple("연결 중", UiTheme.WARN_BG, UiTheme.WARN_FG)
                st == OpenVpnController.State.DISCONNECTING -> Triple("끄는 중", UiTheme.WARN_BG, UiTheme.WARN_FG)
                st == OpenVpnController.State.FAILED || tempLastError.isNotEmpty() ->
                    Triple("실패", UiTheme.FAIL_BG, UiTheme.FAIL_FG)
                tempConnectPending -> Triple("연결 준비", UiTheme.WARN_BG, UiTheme.WARN_FG)
                filteredCands.isNotEmpty() ->
                    Triple("후보 ${filteredCands.size}개", UiTheme.VIOLET_BG, UiTheme.VIOLET_FG)
                else -> Triple("꺼짐", UiTheme.CHIP_BG, UiTheme.INK_DIM)
            }
            UiKit.repaintChip(chip, label, bg, fg)
        }

        btnTempVpnList?.let {
            it.isEnabled = tempCandidates.isNotEmpty() && !busy && !pending
            it.alpha = if (it.isEnabled) 1f else 0.45f
        }
        btnTempVpnNext?.let {
            val hasNext = tempCandidates.isNotEmpty() && pickNextTempCandidate() != null
            it.isEnabled = !busy && !pending && hasNext &&
                st != OpenVpnController.State.CONNECTING && st != OpenVpnController.State.DISCONNECTING
            it.alpha = if (it.isEnabled) 1f else 0.45f
            it.text = if (st == OpenVpnController.State.CONNECTED && tempCheckBlocked) "다음 서버 시도 (차단됨 → 다른 대역)" else "다음 서버 시도"
        }
        btnTempVpnStop?.let {
            it.isEnabled = busy || pending || st == OpenVpnController.State.CONNECTED ||
                st == OpenVpnController.State.CONNECTING || st == OpenVpnController.State.DISCONNECTING
            it.alpha = if (it.isEnabled) 1f else 0.45f
            it.text = when {
                busy -> "자동 찾기 중단"
                pending -> "연결 취소"
                else -> "임시 OpenVPN 끄기"
            }
        }
        syncDashboard()
    }

    private fun setTempProgress(text: String) {
        tempProgressText = text
        launchOnUiStarted {
            if (!isFinishing && !isDestroyed && tempAutoRunning.get()) {
                tvTempVpnStatus?.text = text
                tvTempVpnStatus?.setTextColor(UiKit.WARN)
            }
        }
    }

    private enum class TempConnectOutcome { CONNECTED, FAILED, TIMEOUT, CANCELLED, PERMISSION_DENIED }

    /** 후보 중 현재 연결된 서버를 뺀 다음 순서(차단·실패한 대역은 뒤로)를 고른다. */
    private fun pickNextTempCandidate(): ServerProbe? {
        val excludeKr = loadTempExcludeKr()
        val list = preferredCandidates().filterNot { excludeKr && VpnGateSelector.isKorean(it.server) }
        if (list.isEmpty()) return null
        val cur = tempCurrentServerIp
        return list.firstOrNull { it.server.ip != cur && it.server.ip !in tempBlockedIps }
            ?: list.firstOrNull { it.server.ip != cur }
    }

    private fun tryNextTempServer() {
        if (tempAutoRunning.get()) {
            Toast.makeText(this, "자동으로 열리는 서버를 찾는 중입니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val next = pickNextTempCandidate()
        if (next == null) {
            Toast.makeText(this, "다음 후보가 없습니다. [열리는 서버 자동 찾기]를 먼저 눌러 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        tempCheckBadge = ""
        tempCheckBlocked = false
        AppLog.i(
            "openvpn",
            "다음 서버 시도(수동): ${next.server.country} ${next.server.ip} (/${VpnGateSelector.prefix16(next.server.ip)}.0.0/16) " +
                "${next.proto.uppercase()} ${next.latencyMs}ms ${OpenVpnProbe.speedGradeOf(next).label}"
        )
        requestTempOpenVpnConnect(next.server)
    }

    /**
     * 한 번 누르면 VPNGate 목록 → 최대 150개(측정 속도 우선, /16 대역 다양성, 미국 우선 시 US 먼저) →
     * 병렬 연결·속도 테스트 → **속도 빠른 순** 후보부터 연결 → 확인 주소의 실제 열림(Cloudflare 차단 여부) 확인 →
     * 차단/실패면 다음 후보로 자동 전환 (v1.26, v1.28에서 최대 [MAX_TEMP_TRY]개=25개로 확대).
     * v1.29: 미국 우선(preferUs)은 후보 150개를 뽑는 단계까지만 쓰고, 프로브 후 체크 순서는
     *        [OpenVpnProbe.rankUsable]의 속도 빠른 순(빠름 → 보통 → 느림)을 그대로 따른다.
     */
    private fun startTempVpnAuto() {
        if (!tempAutoRunning.compareAndSet(false, true)) return
        // v1.30: 이전에 예약되어 남아 있을 수 있는 지연 연결 작업을 무효화한다.
        tempConnectSeq.cancel()
        pendingTempSeq = 0
        tempAutoCancel.set(false)
        tempPermissionDenied = false
        tempLastError = ""
        tempCheckBadge = ""
        tempCheckBlocked = false
        tempBlockedIps.clear()
        tempCandidatesEmptyNote = ""
        tempProgressText = "◐ VPNGate 최신 목록 받는 중…"
        val checkUrl = currentTempCheckUrl()
        val excludeKr = loadTempExcludeKr()
        val preferUs = loadTempPreferUs()
        launchOnUiStarted { syncTempOpenVpnCard() }
        lifecycleScope.launch {
            var failure: String? = null
            var cancelled = false
            try {
              withContext(Dispatchers.IO) {
                val fetch = VpnGateClient.fetchServers(filesDir, onStage = { stage -> setTempProgress("◐ $stage") })
                val all = fetch.result
                AppLog.i("openvpn", "VPNGate 파싱: 서버 ${all.servers.size}개 (전체 ${all.totalRows}, 제외 ${all.skippedRows}) source=${fetch.sourceUrl}")
                val krCount = all.servers.count { VpnGateSelector.isKorean(it) }
                AppLog.i("openvpn", "한국 서버 제외 토글=${if (excludeKr) "ON" else "OFF"} (KR 서버 ${krCount}개)")
                AppLog.i("openvpn", "미국(US) 우선 토글=${if (preferUs) "ON" else "OFF"} (US 서버 ${all.servers.count { VpnGateSelector.isUs(it) }}개)")
                val top = VpnGateSelector.selectTop(all.servers, VpnGateSelector.DEFAULT_LIMIT, excludeKr, preferUs)
                if (top.isEmpty()) {
                    val emptyMsg = if (excludeKr && krCount > 0) {
                        "한국 서버를 제외하니 남는 서버가 없습니다 — [한국 서버 제외 (KR)]를 끄고 다시 시도하세요"
                    } else all.error.ifEmpty { "VPNGate 서버가 비어 있습니다" }
                    throw java.io.IOException(emptyMsg)
                }
                val distinctPrefixes = top.map { VpnGateSelector.prefix16(it.ip) }.distinct().size
                val usTop = top.count { VpnGateSelector.isUs(it) }
                val jpTop = top.count { VpnGateSelector.isJapanese(it) }
                val otherTop = top.size - usTop - jpTop
                val otherCountries = top.filter { !VpnGateSelector.isUs(it) && !VpnGateSelector.isJapanese(it) }
                    .map { VpnGateSelector.countryKey(it) }.distinct().size
                AppLog.i(
                    "openvpn",
                    "상위 ${top.size}개 추출: 서로 다른 /16 대역 $distinctPrefixes 개 (다양성 선별, 한국 제외=${if (excludeKr) "ON" else "OFF"}, 미국 우선=${if (preferUs) "ON" else "OFF"}) " +
                        "→ US $usTop · 그 외 ${otherTop}개(${otherCountries}개국) · JP $jpTop"
                )
                setTempProgress("◐ 최신 ${top.size}개 연결·속도 테스트 중… 0/${top.size}")
                var lastUiAt = 0L
                val probes = OpenVpnProbe.probeAll(
                    top,
                    timeoutMs = OpenVpnProbe.DEFAULT_TIMEOUT_MS,
                    parallelism = OpenVpnProbe.DEFAULT_PARALLELISM
                ) { done, total ->
                    val now = System.currentTimeMillis()
                    if (done == total || now - lastUiAt >= 350L) {
                        lastUiAt = now
                        setTempProgress("◐ 연결·속도 테스트 중… $done/$total")
                    }
                }
                val ranked = OpenVpnProbe.rankUsable(probes)
                tempCandidates = ranked
                // v1.29: 프로브 후 체크 순서는 속도 빠른 순(ranked) 그대로 — 국가 우선(preferUs)으로 재정렬하지 않는다.
                val ordered = ranked
                val hs = ranked.count { it.handshakeOk }
                val gradeCounts = VpnSpeedGrade.values().associateWith { g -> ranked.count { OpenVpnProbe.speedGradeOf(it) == g } }
                AppLog.i(
                    "openvpn",
                    "테스트 완료: ${ranked.size}/${top.size}개 사용 가능 (핸드셰이크 $hs, 빠름 ${gradeCounts[VpnSpeedGrade.FAST] ?: 0} · 보통 ${gradeCounts[VpnSpeedGrade.NORMAL] ?: 0} · 느림 ${gradeCounts[VpnSpeedGrade.SLOW] ?: 0}, 캐시=${fetch.fromCache})" +
                        (if (fetch.warning.isNotEmpty()) " 경고=${fetch.warning}" else "")
                )
                if (ordered.isNotEmpty()) {
                    AppLog.i(
                        "openvpn",
                        "시도 순서(속도 빠른 순 상위 ${minOf(10, ordered.size)}개): " +
                            ordered.take(10).joinToString(", ") {
                                "${tempCountryLabel(it)} ${it.server.ip}(${it.latencyMs}ms·${OpenVpnProbe.speedGradeOf(it).label}·" +
                                    String.format(java.util.Locale.US, "%.0fMbps)", it.server.speedMbps)
                            }
                    )
                }
                if (ordered.isEmpty()) {
                    failure = "연결 가능한 서버가 없습니다 (${top.size}개 중 응답 없음)"
                } else {
                    val maxTry = minOf(MAX_TEMP_TRY, ordered.size)
                    var opened: VpnGateServer? = null
                    var openedResult: SiteCheckResult? = null
                    var lastReason = ""
                    for (i in 0 until maxTry) {
                        if (tempAutoCancel.get()) { cancelled = true; break }
                        val cand = ordered[i]
                        val server = cand.server
                        val prefix = VpnGateSelector.prefix16(server.ip)
                        setTempProgress("◐ 열리는 서버 찾는 중 ${i + 1}/$maxTry (후보 ${ordered.size}개) · ${tempProbeSummary(cand)} ${server.ip} 확인 중")
                        AppLog.i(
                            "openvpn",
                            "자동 후보 ${i + 1}/$maxTry (전체 ${ordered.size}개): ${server.country} ${server.ip} 대역=$prefix.0.0/16 " +
                                "${cand.proto.uppercase()} ${cand.latencyMs}ms ${OpenVpnProbe.speedGradeOf(cand).label} (" +
                                String.format(java.util.Locale.US, "%.0f Mbps", server.speedMbps) + ")" +
                                (if (checkUrl.isNotEmpty()) " → 확인 $checkUrl" else "")
                        )
                        tempCheckBadge = ""
                        tempCheckBlocked = false
                        val outcome = connectTempServerAndWait(server, TEMP_CONNECT_TIMEOUT_MS)
                        if (outcome == TempConnectOutcome.CANCELLED || tempAutoCancel.get()) { cancelled = true; break }
                        if (outcome == TempConnectOutcome.PERMISSION_DENIED) {
                            failure = "VPN 권한 승인이 필요합니다"
                            break
                        }
                        if (outcome != TempConnectOutcome.CONNECTED) {
                            lastReason = when (outcome) {
                                TempConnectOutcome.TIMEOUT -> "연결 시간 초과(${TEMP_CONNECT_TIMEOUT_MS / 1000}초)"
                                else -> OpenVpnController.lastError.ifEmpty { "연결 실패" }
                            }
                            AppLog.i("openvpn", "후보 건너뜀: ${server.ip} — $lastReason")
                            tempBlockedIps.add(server.ip)
                            disconnectTempAndWait()
                            continue
                        }
                        AppLog.i("openvpn", "후보 연결됨: ${server.country} ${server.ip}")
                        if (checkUrl.isEmpty()) {
                            opened = server
                            break
                        }
                        setTempProgress("◐ 사이트 열림 확인 중… ${server.ip} → $checkUrl")
                        tempCheckBadge = "◐ 사이트 열림 확인 중…"
                        withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) syncTempOpenVpnCard() }
                        val res = SiteAccessChecker.check(checkUrl, SiteAccessChecker.DEFAULT_TIMEOUT_MS)
                        if (tempAutoCancel.get()) { cancelled = true; break }
                        tempCheckBadge = res.badge
                        tempCheckBlocked = res.isBlocked
                        AppLog.i(
                            "openvpn",
                            "사이트 확인: ${server.country} ${server.ip} → ${res.verdict} HTTP ${res.httpCode} " +
                                "(${res.elapsedMs}ms) ${res.detail}"
                        )
                        withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) syncTempOpenVpnCard() }
                        if (res.isOpen) {
                            opened = server
                            openedResult = res
                            break
                        }
                        lastReason = res.badge
                        tempBlockedIps.add(server.ip)
                        disconnectTempAndWait()
                    }
                    val okServer = opened
                    if (okServer != null) {
                        tempLastError = ""
                        val okResult = openedResult
                        if (okResult != null) {
                            tempCheckBadge = okResult.badge
                            tempCheckBlocked = false
                            val okProbe = tempCandidates.firstOrNull { it.server.ip == okServer.ip }
                            val okSummary = if (okProbe != null) {
                                val mbps = String.format(java.util.Locale.US, "%.0f Mbps", okServer.speedMbps)
                                "${tempCountryLabel(okProbe)} · ${okProbe.latencyMs}ms · ${OpenVpnProbe.speedGradeOf(okProbe).label} · $mbps · ${okServer.ip}"
                            } else "${okServer.country} ${okServer.ip}"
                            AppLog.i("openvpn", "✅ 사이트 열림 확인! ${okServer.country} ${okServer.ip} — $checkUrl HTTP ${okResult.httpCode}")
                            withContext(Dispatchers.Main) {
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "✅ 사이트 열림 확인! $okSummary",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    updateStatus(
                                        "임시 OpenVPN 연결됨",
                                        "✅ 사이트 열림 확인! · $okSummary",
                                        Color.parseColor("#2E7D32")
                                    )
                                }
                            }
                        }
                    } else if (!cancelled && failure == null) {
                        val noneMsg = "열리는 서버를 찾지 못했습니다 (${maxTry}개 시도" +
                            (if (lastReason.isNotEmpty()) " · 마지막: $lastReason" else "") + ")"
                        failure = noneMsg
                        AppLog.e("openvpn", noneMsg)
                        disconnectTempAndWait()
                    }
                }
              }
            } catch (e: CancellationException) {
                // Activity destroy 로 취소: 대기 중인 연결 요청을 무효화하고 취소를 그대로 전파한다.
                cancelled = true
                tempAutoCancel.set(true)
                tempConnectSeq.cancel()
                pendingTempSeq = 0
                pendingTempServer = null
                tempConnectPending = false
                throw e
            } catch (t: Throwable) {
                if (!cancelled) failure = t.message ?: t.javaClass.simpleName
                AppLog.e("openvpn", "임시 OpenVPN 자동 추출 실패", t)
                try {
                    withContext(NonCancellable + Dispatchers.IO) { disconnectTempAndWait() }
                } catch (_: Throwable) {
                }
            } finally {
                if (!cancelled) failure?.let { tempLastError = it }
                tempProgressText = ""
                tempAutoRunning.set(false)
                if (!isFinishing && !isDestroyed) {
                    try {
                        withContext(NonCancellable + Dispatchers.Main) {
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                refresh()
                                syncTempOpenVpnCard()
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    /**
     * UI 스레드로 연결을 요청하고 실제 CONNECTED 가 될 때까지 기다린다(최대 timeoutMs).
     * VPN 권한 대화상자를 기다리는 동안에는 타임아웃을 연장한다.
     * v1.41: CountDownLatch·UI 스레드 대기 + 블로킹 sleep 대신 withContext(Main) + delay 를 쓰는 suspend 함수.
     */
    private suspend fun connectTempServerAndWait(server: VpnGateServer, timeoutMs: Long): TempConnectOutcome {
        val posted = withContext(Dispatchers.Main) {
            try {
                if (!isFinishing && !isDestroyed) {
                    requestTempOpenVpnConnect(server)
                    true
                } else false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
        }
        // 화면이 이미 닫혀 요청이 전달되지 않았으면 18초를 기다리지 말고 바로 취소한다.
        if (!posted) return TempConnectOutcome.CANCELLED
        val startedAt = System.currentTimeMillis()
        var deadline = startedAt + timeoutMs
        while (true) {
            coroutineContext.ensureActive()
            if (tempAutoCancel.get()) return TempConnectOutcome.CANCELLED
            if (tempPermissionDenied) return TempConnectOutcome.PERMISSION_DENIED
            if (pendingTempServer != null) {
                // VPN 권한 대화상자 응답을 기다리는 중: 시간 초과로 후보를 버리지 않는다(최대 2분).
                val extended = maxOf(deadline, System.currentTimeMillis() + timeoutMs)
                deadline = minOf(extended, startedAt + timeoutMs + 120_000L)
            }
            when (OpenVpnController.state) {
                OpenVpnController.State.CONNECTED -> {
                    if (OpenVpnController.activeLabel.contains(server.ip)) return TempConnectOutcome.CONNECTED
                }
                OpenVpnController.State.FAILED -> return TempConnectOutcome.FAILED
                else -> {}
            }
            if (System.currentTimeMillis() > deadline) return TempConnectOutcome.TIMEOUT
            delay(120L)
        }
    }

    /** 현재 임시 OpenVPN 을 끄고 IDLE 이 될 때까지(최대 ~5초) 기다린다. */
    private suspend fun disconnectTempAndWait() {
        withContext(Dispatchers.Main) {
            try {
                if (!isFinishing && !isDestroyed) OpenVpnController.disconnect(this@MainActivity)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
        val deadline = System.currentTimeMillis() + 5000L
        while (System.currentTimeMillis() < deadline) {
            if (OpenVpnController.state == OpenVpnController.State.IDLE) return
            delay(120L)
        }
    }

    /** 연결 상태가 바뀌었을 때(UI 스레드): 수동 연결이면 사이트 열림을 1회 자동 확인하고,
     *  예기치 않게 끊기면 v1.31 자동 페일오버로 다음 빠른 서버에 붙는다. */
    private fun onOpenVpnStateChanged() {
        val st = OpenVpnController.state
        if (st == OpenVpnController.State.CONNECTED) {
            tempWasConnected = true
            tempSuppressFailover = false
            // 60초 이상 안정적으로 붙어 있으면 자동 페일오버 횟수를 초기화한다(반복 끊김 시 무한 루프 방지).
            val ipAtConnect = tempCurrentServerIp
            launchUiDelayed(60_000L) {
                if (OpenVpnController.isConnected() && tempCurrentServerIp == ipAtConnect) {
                    tempFailoverAttempts = 0
                }
            }
            val connAt = OpenVpnController.connectedAtMs
            if (connAt > 0L && connAt != tempLastCheckConnAt) {
                tempLastCheckConnAt = connAt
                if (!tempAutoRunning.get()) {
                    tempCheckBadge = ""
                    tempCheckBlocked = false
                    val url = currentTempCheckUrl()
                    if (url.isNotEmpty()) startManualSiteCheck(url) else syncTempOpenVpnCard()
                }
            }
        } else if (st == OpenVpnController.State.FAILED || st == OpenVpnController.State.IDLE) {
            if (st == OpenVpnController.State.FAILED && tempCurrentServerIp.isNotEmpty()) {
                tempBlockedIps.add(tempCurrentServerIp)
            }
            maybeFailoverTemp()
        }
    }

    /** v1.31: 임시 OpenVPN 이 예기치 않게 끊겼을 때 다음 빠른 후보로 자동 전환. */
    private fun maybeFailoverTemp() {
        if (tempAutoRunning.get() || isFinishing || isDestroyed) return
        val wasConnected = tempWasConnected
        if (!wasConnected) return
        tempWasConnected = false
        if (!ConnectionSettings.isAutoFailover(this)) return
        val now = System.currentTimeMillis()
        val decision = FailoverPolicy.shouldFailover(
            wasConnected = wasConnected,
            nowDisconnected = true,
            userInitiated = tempSuppressFailover || tempConnectPending,
            attempts = tempFailoverAttempts,
            nowMs = now,
            lastAttemptAtMs = tempLastFailoverAt
        )
        if (!decision.shouldFailover) {
            AppLog.i("openvpn", "자동 페일오버 건너뜀: ${decision.reason}")
            if (!userInitiatedNow() && decision.reason.contains("최대")) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this,
                        "자동 전환 ${FailoverPolicy.DEFAULT_MAX_ATTEMPTS}회 끝 — [다시 열리는 서버 자동 찾기]를 눌러 주세요",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            return
        }
        val next = pickNextTempCandidate()
        if (next == null) {
            AppLog.i("openvpn", "자동 페일오버: 다음 후보 없음")
            return
        }
        tempFailoverAttempts = decision.nextAttempt
        tempLastFailoverAt = now
        tempLastError = ""
        AppLog.i(
            "openvpn",
            "${decision.reason} → ${next.server.country} ${next.server.ip} (${tempProbeSummary(next)})"
        )
        Toast.makeText(
            this,
            "연결 끊김 감지 → 다음 서버 자동 전환 (${decision.nextAttempt}/${FailoverPolicy.DEFAULT_MAX_ATTEMPTS})",
            Toast.LENGTH_SHORT
        ).show()
        updateStatus(
            "임시 OpenVPN 자동 재연결...",
            "다음 후보: ${tempProbeSummary(next)} · ${next.server.ip}",
            Color.parseColor("#F57C00")
        )
        requestTempOpenVpnConnect(next.server, fromFailover = true)
    }

    private fun userInitiatedNow(): Boolean = tempSuppressFailover || tempConnectPending

    /** 수동으로 고른 서버가 연결되면 확인 주소를 1회 확인해 배지로 보여준다. */
    private fun startManualSiteCheck(url: String) {
        if (!tempManualCheckRunning.compareAndSet(false, true)) return
        val ipAtStart = tempCurrentServerIp
        val labelAtStart = OpenVpnController.activeLabel
        tempCheckBadge = "◐ 사이트 열림 확인 중…"
        tempCheckBlocked = false
        syncTempOpenVpnCard()
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    SiteAccessChecker.check(url, SiteAccessChecker.DEFAULT_TIMEOUT_MS)
                }
                AppLog.i(
                    "openvpn",
                    "수동 연결 사이트 확인: $labelAtStart → ${res.verdict} HTTP ${res.httpCode} (${res.elapsedMs}ms) ${res.detail}"
                )
                if (ipAtStart == tempCurrentServerIp && OpenVpnController.state == OpenVpnController.State.CONNECTED) {
                    tempCheckBadge = res.badge
                    tempCheckBlocked = res.isBlocked
                    if (res.isBlocked && ipAtStart.isNotEmpty()) tempBlockedIps.add(ipAtStart)
                    if (isFinishing || isDestroyed) return@launch
                    if (res.isOpen) {
                        updateStatus(
                            "임시 OpenVPN 연결됨",
                            "✅ 사이트 열림 확인! · $labelAtStart",
                            Color.parseColor("#2E7D32")
                        )
                    } else if (res.isBlocked) {
                        updateStatus(
                            "임시 OpenVPN 연결됨",
                            "Cloudflare 차단됨 — [다음 서버 시도]로 다른 대역으로 넘어가세요",
                            Color.parseColor("#C62828")
                        )
                    }
                    syncTempOpenVpnCard()
                } else {
                    if (!isFinishing && !isDestroyed) syncTempOpenVpnCard()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.e("openvpn", "사이트 확인 중 오류", t)
                if (!isFinishing && !isDestroyed) syncTempOpenVpnCard()
            } finally {
                tempManualCheckRunning.set(false)
            }
        }
    }

    private fun requestTempOpenVpnConnect(server: VpnGateServer, fromFailover: Boolean = false) {
        if (isFinishing || isDestroyed) return
        if (!fromFailover) tempFailoverAttempts = 0
        tempLastError = ""
        tempPermissionDenied = false
        tempCheckBadge = ""
        tempCheckBlocked = false
        // 서버를 바꿔 끊는 동안에는 자동 페일오버가 따라붙지 않게 막는다.
        tempSuppressFailover = true
        tempWasConnected = false
        // VPN 인터페이스 충돌 방지: 기존 VPN(BraveVPN/WireGuard/이전 임시 OpenVPN)은 자동 정리한다.
        if (BraveVPNService.running || isConnecting) stopClientSafely(silent = true)
        if (WireGuardService.running) stopWireGuardInternal(silent = true)
        if (XrayService.running || XrayService.starting || XrayService.transitioning) {
            stopEmbeddedXrayServiceInternal(silent = true)
        }
        if (OpenVpnController.state != OpenVpnController.State.IDLE || OpenVpnController.isActive()) {
            // 이전 임시 OpenVPN(연결/연결 중/끊는 중/실패 정리)을 먼저 비운 뒤 새 서버로 연결한다.
            OpenVpnController.disconnect(this)
        }
        cancelConnectTimeout()
        isConnecting = false
        // v1.30: 새 요청마다 토큰을 발급한다. 끊기 직후 예약된 지연 연결이 뒤늦게 실행되지 않게 한다.
        val seq = tempConnectSeq.next()
        pendingTempSeq = seq
        pendingTempServer = server
        tempConnectPending = true
        tempCurrentServerIp = server.ip

        val prep = VpnService.prepare(this)
        if (prep != null) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(prep, REQ_TEMP_OPENVPN)
            } catch (t: Throwable) {
                tempConnectSeq.cancel()
                pendingTempServer = null
                pendingTempSeq = 0
                tempConnectPending = false
                tempLastError = "VPN 권한 요청 실패: ${t.message}"
                refresh()
                syncTempOpenVpnCard()
            }
        } else {
            startTempOpenVpnNow(server, seq)
        }
    }

    private fun startTempOpenVpnNow(server: VpnGateServer, seq: Int = tempConnectSeq.current()) {
        if (!tempConnectSeq.isCurrent(seq)) return
        pendingTempServer = null
        // v1.29: 연결 중 상태에도 후보의 지연·등급을 함께 보여준다.
        val probe = tempCandidates.firstOrNull { it.server.ip == server.ip }
        val detail = if (probe != null) {
            "${server.country} · ${server.ip} · ${probe.latencyMs}ms · ${OpenVpnProbe.speedGradeOf(probe).label}"
        } else "${server.country} · ${server.ip}"
        updateStatus("임시 OpenVPN 연결 중...", detail, Color.parseColor("#F57C00"))
        lifecycleScope.launch(Dispatchers.Main) {
            delay(550L)
            if (isFinishing || isDestroyed) return@launch
            if (!tempConnectSeq.isCurrent(seq)) return@launch
            if (BraveVPNService.running || WireGuardService.running) {
                stopClientSafely(silent = true)
                stopWireGuardInternal(silent = true)
                delay(600L)
                if (!isFinishing && !isDestroyed && tempConnectSeq.isCurrent(seq)) {
                    reallyConnectTempOpenVpn(server, seq)
                }
            } else {
                reallyConnectTempOpenVpn(server, seq)
            }
        }
    }

    private fun reallyConnectTempOpenVpn(server: VpnGateServer, seq: Int = tempConnectSeq.current()) {
        if (isFinishing || isDestroyed) return
        // 그 사이 [연결 끊기]·중지·새 요청이 들어왔으면 이 예약 연결은 버린다.
        if (!tempConnectSeq.isCurrent(seq)) return
        tempConnectPending = false
        tempCurrentServerIp = server.ip
        tempSuppressFailover = false
        val ok = OpenVpnController.connect(this, server)
        if (!ok) {
            tempLastError = OpenVpnController.lastError.ifEmpty { "OpenVPN 시작 실패" }
            updateStatus("임시 OpenVPN 실패", tempLastError, Color.RED)
        }
        refresh()
        syncTempOpenVpnCard()
    }

    /**
     * v1.30: 후보 목록을 카드형 목록 + 등급 필터 칩으로 보여준다.
     * - 150개까지 전부 볼 수 있고(예전엔 20개만 표시), 빠름/보통/느림/핸드셰이크로 걸러 볼 수 있다.
     * - 각 행을 탭하면 바로 그 서버로 연결(원탭 재연결), 지금 연결된 서버는 '지금 연결' 배지가 붙는다.
     */
    private fun showTempCandidatesDialog() {
        val excludeKr = loadTempExcludeKr()
        val preferUs = loadTempPreferUs()
        val base = preferredCandidates().filterNot { excludeKr && VpnGateSelector.isKorean(it.server) }
        if (base.isEmpty()) {
            Toast.makeText(this, "먼저 [열리는 서버 자동 찾기]를 눌러 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        val density = resources.displayMetrics.density
        fun d(v: Int) = (v * density).toInt()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(2), d(16), 0)
        }
        val subtitle = UiKit.text(
            this,
            "총 ${base.size}개 · 속도 빠른 순 · ★ 즐겨찾기는 위에 고정" +
                (if (excludeKr) " · 한국 제외" else "") +
                (if (preferUs) " · 미국 우선(추출)" else ""),
            11f, UiKit.INK_DIM, bold = true
        )
        content.addView(subtitle)

        var favorites: Set<String> = FavoriteServersStore.all(this)
        var shown: List<ServerProbe> = emptyList()
        var adapterRef: BaseAdapter? = null
        val filterButtons = LinkedHashMap<TempGradeFilter, TextView>()
        fun recompute(): List<ServerProbe> {
            val pinned = ServerDashboard.pinnedOrder(base, favorites)
            return TempCandidateFilter.apply(pinned, tempDialogFilter, favorites)
        }
        fun refreshFilterLabels() {
            for ((f, b) in filterButtons) {
                b.text = "${f.label} ${TempCandidateFilter.filterCount(base, f, favorites)}"
            }
            shown = recompute()
        }

        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, d(8), 0, d(2))
        }
        val filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        filterScroll.addView(filterRow, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        content.addView(filterScroll)

        val filterButtonsOld = filterButtons
        fun styleFilterButtons(selected: TempGradeFilter) {
            for ((f, b) in filterButtonsOld) {
                val active = f == selected
                b.setTextColor(if (active) Color.WHITE else UiTheme.CHIP_FG)
                b.setBackground(UiKit.rounded(this, 999f, if (active) UiKit.ACCENT_DARK else UiTheme.CHIP_BG))
            }
        }
        for (f in TempGradeFilter.values()) {
            val count = TempCandidateFilter.filterCount(base, f, favorites)
            val b = TextView(this).apply {
                text = "${f.label} $count"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(d(11), d(7), d(11), d(7))
                setOnClickListener {
                    tempDialogFilter = f
                    shown = recompute()
                    styleFilterButtons(f)
                    adapterRef?.notifyDataSetChanged()
                    if (shown.isEmpty()) {
                        Toast.makeText(this@MainActivity, "이 조건에 맞는 후보가 없습니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            filterButtons[f] = b
            filterRow.addView(b, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = d(6) })
        }
        styleFilterButtons(tempDialogFilter)
        shown = recompute()

        val listView = ListView(this).apply {
            divider = null
            dividerHeight = d(6)
            clipToPadding = false
            setPadding(0, d(6), 0, d(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                minOf(d(360), (resources.displayMetrics.heightPixels * 0.42f).toInt()).coerceAtLeast(d(180))
            )
        }
        content.addView(listView)

        fun buildRow(position: Int, p: ServerProbe): View {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackground(UiKit.withRipple(this@MainActivity, UiKit.rounded(this@MainActivity, 14f, UiKit.SURFACE, 1f, UiKit.BORDER), onLight = true))
                setPadding(d(12), d(10), d(12), d(10))
            }
            row.addView(UiKit.text(this, "${position + 1}", 13f, UiKit.INK_FAINT, bold = true).apply {
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(d(26), -2))

            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(UiKit.chip(this, tempCountryLabel(p), UiTheme.CHIP_FG, UiTheme.CHIP_BG))
            topRow.addView(UiKit.gradeChip(this, OpenVpnProbe.speedGradeOf(p)), LinearLayout.LayoutParams(-2, -2).apply {
                leftMargin = d(6)
            })
            val isConnected = p.server.ip == tempCurrentServerIp &&
                (OpenVpnController.state == OpenVpnController.State.CONNECTED ||
                    OpenVpnController.state == OpenVpnController.State.CONNECTING)
            if (isConnected) {
                topRow.addView(UiKit.chip(this, "지금 연결", Color.WHITE, UiKit.ACCENT_DARK), LinearLayout.LayoutParams(-2, -2).apply {
                    leftMargin = d(6)
                })
            }
            val port = p.server.ovpn.primaryRemote?.port ?: 0
            val ipText = UiKit.text(this, "${p.server.ip}:$port", 13f, UiKit.INK, bold = true, mono = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val sub = UiKit.text(
                this,
                tempProbeDetail(p) + " · " + (if (p.handshakeOk) "핸드셰이크 확인" else "연결 확인"),
                11f, UiKit.INK_DIM
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(topRow)
            col.addView(ipText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = d(5) })
            col.addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = d(2) })
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            // v1.31: 즐겨찾기(핀 고정) 토글 — 줄 탭(연결)과 별개로 동작한다.
            val favNow = p.server.id in favorites
            val star = TextView(this).apply {
                text = if (favNow) "★" else "☆"
                textSize = 21f
                setTextColor(if (favNow) 0xFFF9A825.toInt() else UiKit.INK_FAINT)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(d(6), d(2), d(2), d(2))
                setOnClickListener {
                    val added = FavoriteServersStore.toggle(this@MainActivity, p.server.id)
                    favorites = FavoriteServersStore.all(this@MainActivity)
                    Toast.makeText(
                        this@MainActivity,
                        if (added) "★ 즐겨찾기 고정: ${p.server.country} ${p.server.ip}" else "즐겨찾기 해제",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshFilterLabels()
                    adapterRef?.notifyDataSetChanged()
                    syncDashboard()
                }
            }
            row.addView(star, LinearLayout.LayoutParams(d(42), d(42)))
            return row
        }

        var dialog: AlertDialog? = null
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = shown.size
            override fun getItem(position: Int): Any = shown[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
                buildRow(position, shown[position])
        }
        adapterRef = adapter
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            val chosen = shown.getOrNull(position) ?: return@setOnItemClickListener
            dialog?.dismiss()
            tempCheckBadge = ""
            tempCheckBlocked = false
            requestTempOpenVpnConnect(chosen.server)
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("연결 가능한 빠른 서버 (${base.size}개)")
            .setView(content)
            .setPositiveButton("다시 찾기") { _, _ -> startTempVpnAuto() }
            .setNegativeButton("닫기", null)
            .create()
        dialog.show()
    }

    private fun stopTempOpenVpn() {
        val wasAuto = tempAutoRunning.get()
        val wasPending = tempConnectPending
        tempAutoCancel.set(true)
        tempConnectSeq.cancel()
        tempSuppressFailover = true
        tempWasConnected = false
        tempFailoverAttempts = 0
        pendingTempServer = null
        pendingTempSeq = 0
        tempConnectPending = false
        val st = OpenVpnController.state
        if (!wasAuto && st == OpenVpnController.State.IDLE && !OpenVpnController.isActive()) {
            if (wasPending) {
                Toast.makeText(this, "예약된 연결을 취소했습니다.", Toast.LENGTH_SHORT).show()
                syncTempOpenVpnCard()
            } else {
                Toast.makeText(this, "임시 OpenVPN이 꺼져 있습니다.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        OpenVpnController.disconnect(this)
        updateStatus(
            "대기 중",
            if (wasAuto) "임시 OpenVPN 자동 찾기 중단 중…" else "임시 OpenVPN 해제 중…",
            UiKit.IDLE
        )
        launchUiDelayed(500) { refresh(); syncTempOpenVpnCard() }
    }

    private fun syncOpenVpnHeroOnTransition() {
        if (BraveVPNService.running || WireGuardService.running || ServerService.running) return
        when (OpenVpnController.state) {
            OpenVpnController.State.CONNECTED -> {
                val active = tempActiveProbe()
                val detail = if (active != null) {
                    val mbps = String.format(java.util.Locale.US, "%.0f Mbps", active.server.speedMbps)
                    "${tempCountryLabel(active)} · ${active.latencyMs}ms · ${OpenVpnProbe.speedGradeOf(active).label} · $mbps · 차단 우회용"
                } else {
                    OpenVpnController.activeLabel.ifEmpty { "VPNGate 서버" } + " · 차단 우회용"
                }
                updateStatus("임시 OpenVPN 연결됨", detail, Color.parseColor("#2E7D32"))
            }
            OpenVpnController.State.CONNECTING -> {
                val active = tempActiveProbe()
                val detail = if (active != null) {
                    "${OpenVpnController.activeLabel} · ${tempProbeSummary(active)}"
                } else OpenVpnController.activeLabel
                updateStatus("임시 OpenVPN 연결 중...", detail, Color.parseColor("#F57C00"))
            }
            OpenVpnController.State.FAILED -> updateStatus(
                "임시 OpenVPN 실패",
                OpenVpnController.lastError.ifEmpty { "서버 응답 없음" },
                Color.RED
            )
            OpenVpnController.State.IDLE -> updateStatus("대기 중", "임시 OpenVPN 연결이 해제되었습니다", UiKit.IDLE)
            else -> {}
        }
    }

    private fun buildToggleCard(title: String, desc: String, key: String): LinearLayout {
        val card = UiKit.card(this, fill = UiKit.SURFACE)
        val sw = Switch(this).apply {
            text = title
            textSize = 14f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = FeatureFlags.isEnabled(context, key)
            setOnCheckedChangeListener { _, isChecked ->
                FeatureFlags.setEnabled(context, key, isChecked)
                syncFeatureChip(key)
                applyFeatureChange(key, isChecked)
            }
        }
        val chip = UiKit.chip(this, "ON", UiTheme.OK_FG, UiTheme.OK_BG)
        featureChips[key] = chip
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(sw, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(chip)
        val descTv = UiKit.text(this, desc, 11f, UiKit.INK_FAINT).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 4f), 0, 0)
        }
        card.addView(head)
        card.addView(descTv)
        syncFeatureChip(key)
        return card
    }

    private fun syncFeatureChip(key: String) {
        val chip = featureChips[key] ?: return
        val on = FeatureFlags.isEnabled(this, key)
        UiKit.repaintChip(
            chip,
            if (on) "ON" else "OFF",
            if (on) UiTheme.OK_BG else UiTheme.CHIP_BG,
            if (on) UiTheme.OK_FG else UiTheme.INK_DIM
        )
    }

    private fun getAdGuardStatus(): String {
        if (!FeatureFlags.isEnabled(this, FeatureFlags.ADBLOCK_ENABLED)) return "🚫 광고 차단: OFF"
        val blocked = AdBlockFilterManager.size()
        val allowed = AdBlockFilterManager.whitelistSize()
        return if (blocked == 0) "🚫 광고 차단: 필터 로딩 대기 중..."
        else "🚫 광고 차단: 필터 ${blocked}개 / 게임 허용 ${allowed}개"
    }

    private fun getDnsStatus(): String {
        return if (FeatureFlags.isEnabled(this, FeatureFlags.DNS_ENABLED))
            "🛡️ DNS 보호: ON (DoH ${DohSettings.shortLabel(this)} 암호화)" else "🛡️ DNS 보호: OFF (일반 시스템 DNS)"
    }

    // ── v1.31: DoH 프리셋 · 분할 터널링 카드 ────────────────────────

    private fun getDohStatusLine(): String {
        val on = FeatureFlags.isEnabled(this, FeatureFlags.DNS_ENABLED)
        return "현재 프리셋: ${DohSettings.label(this)}" +
            if (on) " · 자바 DoH · VPNGate · 내장 Xray DNS 에 동시 적용"
            else " · DNS 보호 토글이 꺼져 있어 지금은 시스템 DNS 를 씁니다"
    }

    private fun syncDohCard() {
        tvDohStatus?.text = getDohStatusLine()
    }

    private fun syncSplitCard() {
        val enabled = SplitTunnelManager.isEnabled(this)
        val only = SplitTunnelManager.isOnlyMode(this)
        // v1.42: 핫스팟 클라이언트 모드에서 우회한 앱은 이 폰에 데이터가 없어 인터넷이 안 된다는 점을 요약에 표시한다.
        val remote = BraveVPNService.running && ClientNetworkPolicy.isRemoteClientMode(BraveVPNService.currentActiveMode)
        var summary = SplitTunnelManager.summaryText(this)
        summary += when {
            remote && enabled && !only ->
                "\n⚠ 핫스팟 클라이언트 모드 — 우회한 앱은 이 폰에 데이터가 없어 인터넷이 안 될 수 있습니다"
            !enabled ->
                "\nVPN 을 거부하는 앱은 [분할 터널링 설정]에서 빼면 직통으로 동작합니다"
            else -> ""
        }
        tvSplitSummary?.text = summary
        tvSplitChip?.let { chip ->
            UiKit.repaintChip(
                chip,
                SplitTunnelText.badge(enabled, only),
                if (enabled) (if (only) UiTheme.VIOLET_BG else UiTheme.OK_BG) else UiTheme.CHIP_BG,
                if (enabled) (if (only) UiTheme.VIOLET_FG else UiTheme.OK_FG) else UiTheme.INK_DIM
            )
        }
    }

    private fun showDohPresetDialog() {
        val currentId = DohSettings.presetId(this)
        val labels = ArrayList<String>()
        for (p in DohPresets.ALL) {
            labels += (if (p.id == currentId) "● " else "○ ") + p.label
        }
        labels += (if (currentId == DohPresets.CUSTOM) "● " else "○ ") + "사용자 지정 URL…"
        AlertDialog.Builder(this)
            .setTitle("DoH 서버 프리셋")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < DohPresets.ALL.size) {
                    applyDohPreset(DohPresets.ALL[which].id, DohSettings.customUrl(this))
                } else {
                    showCustomDohDialog()
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showCustomDohDialog() {
        val et = EditText(this).apply {
            hint = "https://example.com/dns-query"
            textSize = 12f
            isSingleLine = true
            setText(DohSettings.customUrl(this@MainActivity))
            setTextColor(UiKit.INK)
            setHintTextColor(UiKit.INK_FAINT)
            setPadding(UiKit.dp(this@MainActivity, 16f), UiKit.dp(this@MainActivity, 12f),
                UiKit.dp(this@MainActivity, 16f), UiKit.dp(this@MainActivity, 12f))
        }
        AlertDialog.Builder(this)
            .setTitle("사용자 지정 DoH URL")
            .setMessage("https:// 로 시작하는 DoH(JSON) 주소를 입력하세요.\n{name} 자리를 넣으면 질의 이름으로 바뀌고, 없으면 자동으로 붙습니다.\nex) https://my.doh.example/dns-query")
            .setView(et)
            .setPositiveButton("저장") { _, _ ->
                val raw = et.text?.toString().orEmpty()
                val norm = DohPresets.normalizeCustomUrl(raw)
                if (norm == null) {
                    Toast.makeText(this, "https:// 로 시작하는 올바른 주소를 입력하세요", Toast.LENGTH_LONG).show()
                } else {
                    applyDohPreset(DohPresets.CUSTOM, norm)
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun applyDohPreset(presetId: String, customUrl: String) {
        DohSettings.setPreset(this, presetId, customUrl)
        try { ServerService.serverInstance?.clearDnsCache() } catch (_: Throwable) {}
        try { BraveVPNService.localSocksInstance?.clearDnsCache() } catch (_: Throwable) {}
        syncDohCard()
        dnsStatusTv?.text = getDnsStatus()
        val label = DohSettings.shortLabel(this)
        var note = ""
        if (XrayService.isCoreAlive() || XrayService.running || XrayService.starting) {
            val ok = XrayService.restartCore(this)
            note = if (ok) " · 내장 코어 재시작" else " · 내장 코어 재시작 실패"
        }
        Toast.makeText(this, "DoH 프리셋: $label 로 변경$note", Toast.LENGTH_SHORT).show()
        AppLog.i("dns", "DoH 프리셋 변경 → $presetId (${DohSettings.label(this)})$note")
    }

    private fun applyFeatureChange(key: String, enabled: Boolean) {
        syncFeatureChip(key)
        when (key) {
            FeatureFlags.ADBLOCK_ENABLED -> {
                if (enabled && AdBlockFilterManager.size() == 0) {
                    lifecycleScope.launch(Dispatchers.IO) { AdBlockFilterManager.load(applicationContext) }
                }
                if (BraveVPNService.running) {
                    try {
                        startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                    } catch (_: Throwable) {}
                }
                adblockStatusTv?.text = getAdGuardStatus()
                Toast.makeText(
                    this,
                    "광고 차단 ${if (enabled) "ON" else "OFF"} (끊김 없이 즉시 적용됨)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            FeatureFlags.DNS_ENABLED -> {
                ServerService.serverInstance?.clearDnsCache()
                BraveVPNService.localSocksInstance?.clearDnsCache()
                if (BraveVPNService.running) {
                    try {
                        startService(Intent(this, BraveVPNService::class.java).setAction("update_notif"))
                    } catch (_: Throwable) {}
                }
                dnsStatusTv?.text = getDnsStatus()
                Toast.makeText(
                    this,
                    "DNS 보호 ${if (enabled) "ON (DoH)" else "OFF (일반 DNS)"} 즉시 적용됨",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    companion object {
        private const val REQ_TEMP_OPENVPN = 104
        private const val REQ_SPLIT_TUNNEL = 105
        private const val PREFS_TEMP_OPENVPN = "temp_openvpn"
        private const val KEY_TEMP_CHECK_URL = "check_url"
        private const val KEY_TEMP_EXCLUDE_KR = "exclude_kr"
        private const val KEY_TEMP_PREFER_US = "prefer_us"
        private const val MAX_TEMP_TRY = 25
        private const val TEMP_CONNECT_TIMEOUT_MS = 18_000L
    }
}
