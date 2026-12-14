package com.myinternet.share

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.integration.android.IntentResult
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var hostEt: EditText
    private lateinit var statusTitle: TextView
    private lateinit var statusDesc: TextView
    private lateinit var btnServer: Button
    private lateinit var btnClientUdp: Button
    private lateinit var btnClientTcp: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnScan: Button
    private lateinit var btnExitApp: Button
    private lateinit var btnLocalGuard: Button
    private lateinit var qrView: ImageView
    private lateinit var statsText: TextView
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
    private var swUpstreamMain: Switch? = null
    private var upstreamStatusTv: TextView? = null
    private var upstreamHostEt: EditText? = null
    private var suppressUpstreamSwitch = false

    private var lastQr = ""
    private var isConnecting = false
    private var selectedMode = "udp"
    private var btnWg: Button? = null
    private var wgConfEt: EditText? = null
    private var btnWgStop: Button? = null
    private var pendingHost = ""
    private var pendingNetwork: android.net.Network? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    private var lastTx = 0L
    private var lastRx = 0L
    private val uiHandler = Handler(Looper.getMainLooper())

    private val timeoutRunnable = Runnable {
        if (isConnecting) {
            isConnecting = false
            updateStatus("연결 시간 초과", "다시 시도해 주세요", Color.RED)
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNecessaryPermissions()
        buildPremiumUI()
        startStatsUpdater()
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
            uiHandler.postDelayed({ checkAndPromptSystemPermissions() }, 300)
        }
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
            uiHandler.postDelayed({ checkAndPromptSystemPermissions() }, 350)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            uiHandler.postDelayed({ checkAndPromptSystemPermissions() }, 350)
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
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        root.addView(TextView(this).apply {
            text = "MyInternet"
            textSize = 26f
            setTextColor(Color.parseColor("#0D47A1"))
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        })

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(pad, pad, pad, pad)
            elevation = 8f
        }

        statusTitle = TextView(this).apply {
            text = "대기 중"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#333333"))
            gravity = Gravity.CENTER
        }

        statusDesc = TextView(this).apply {
            text = "아래 버튼을 눌러 시작하세요"
            textSize = 13f
            setTextColor(Color.parseColor("#666666"))
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 0)
        }

        statsText = TextView(this).apply {
            text = "속도: - | 데이터: -"
            textSize = 13f
            setTextColor(Color.parseColor("#1565C0"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
            setTypeface(Typeface.MONOSPACE)
        }

        statusCard.addView(statusTitle)
        statusCard.addView(statusDesc)
        statusCard.addView(statsText)

        root.addView(
            statusCard,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, (16 * d).toInt(), 0, (16 * d).toInt())
            }
        )

        btnServer = Button(this).apply {
            text = "서버 시작 (데이터 폰 / S24+)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
            setOnClickListener { startServerMode() }
        }

        root.addView(
            btnServer,
            LinearLayout.LayoutParams(-1, (56 * d).toInt()).apply {
                setMargins(4, 0, 4, (12 * d).toInt())
            }
        )

        hostEt = EditText(this).apply {
            hint = "서버 IP 주소 (예: 192.168.43.1)"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(NetUtil.serverHost(this@MainActivity))
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(16, (12 * d).toInt(), 16, (12 * d).toInt())
        }

        root.addView(
            hostEt,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(4, 0, 4, (10 * d).toInt())
            }
        )

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnClientUdp = Button(this).apply {
            text = "🎮 UDP 연결\n(게임용)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setTextColor(Color.WHITE)
            setOnClickListener { connectClientMode("udp") }
        }

        btnClientTcp = Button(this).apply {
            text = "🛒 TCP 연결\n(롯데·H몰·웹용)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#00838F"))
            setTextColor(Color.WHITE)
            setOnClickListener { connectClientMode("tcp") }
        }

        modeRow.addView(
            btnClientUdp,
            LinearLayout.LayoutParams(0, (68 * d).toInt(), 1f).apply {
                setMargins(4, 0, 6, 0)
            }
        )

        modeRow.addView(
            btnClientTcp,
            LinearLayout.LayoutParams(0, (68 * d).toInt(), 1f).apply {
                setMargins(6, 0, 4, 0)
            }
        )

        root.addView(modeRow)

        btnDisconnect = Button(this).apply {
            text = "클라이언트 연결 해제 (OFF)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#D32F2F"))
            setTextColor(Color.WHITE)

            setOnClickListener {
                if (BraveVPNService.running || isConnecting) {
                    stopClientSafely()
                } else {
                    Toast.makeText(
                        context,
                        "현재 연결된 VPN이 없습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        root.addView(
            btnDisconnect,
            LinearLayout.LayoutParams(-1, (54 * d).toInt()).apply {
                setMargins(4, (10 * d).toInt(), 4, 0)
            }
        )

        btnScan = Button(this).apply {
            text = "QR 코드 스캔하여 Wi-Fi 연결"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#F57C00"))
            setTextColor(Color.WHITE)
            setOnClickListener { startQrScanLegacy() }
        }

        root.addView(
            btnScan,
            LinearLayout.LayoutParams(-1, (48 * d).toInt()).apply {
                setMargins(4, (10 * d).toInt(), 4, 0)
            }
        )

        qrView = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        root.addView(
            qrView,
            LinearLayout.LayoutParams(
                (190 * d).toInt(),
                (190 * d).toInt()
            ).apply {
                gravity = Gravity.CENTER
                setMargins(0, 16, 0, 16)
            }
        )

        val wgLabel = TextView(this).apply {
            text = "WireGuard (S24+ IP 변경용 client.conf)"
            textSize = 13f
            setTextColor(Color.parseColor("#4A148C"))
            setPadding(4, (18 * d).toInt(), 0, 4)
        }

        wgConfEt = EditText(this).apply {
            hint = "[Interface]\nPrivateKey = ...\nAddress = ...\n\n[Peer]\nPublicKey = ...\nEndpoint = ...\nAllowedIPs = ..."
            textSize = 11f
            gravity = Gravity.START or Gravity.TOP
            setSingleLine(false)
            setLines(5)
            setText(NetUtil.loadWgConf(this@MainActivity))
            setBackgroundColor(Color.WHITE)
            setPadding(16, 16, 16, 16)
        }

        val wgFileBtn = Button(this).apply {
            text = "client.conf 파일 불러오기"
            textSize = 13f
            setBackgroundColor(Color.parseColor("#455A64"))
            setTextColor(Color.WHITE)

            setOnClickListener {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }

                    @Suppress("DEPRECATION")
                    startActivityForResult(i, 102)
                } catch (t: Throwable) {
                    Toast.makeText(
                        this@MainActivity,
                        "파일 선택기 오류: " + t.message,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        val wgRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnWg = Button(this).apply {
            text = "WireGuard ON"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#6A1B9A"))
            setTextColor(Color.WHITE)
            setOnClickListener { startWireGuard() }
        }

        btnWgStop = Button(this).apply {
            text = "WireGuard OFF"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#4A148C"))
            setTextColor(Color.WHITE)
            setOnClickListener { stopWireGuard() }
        }

        wgRow.addView(
            btnWg,
            LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
                setMargins(4, 0, 4, 0)
            }
        )

        wgRow.addView(
            btnWgStop,
            LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
                setMargins(4, 0, 4, 0)
            }
        )

        root.addView(wgLabel)

        root.addView(
            wgFileBtn,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(4, 0, 4, 6)
            }
        )

        root.addView(
            wgConfEt,
            LinearLayout.LayoutParams(-1, (120 * d).toInt()).apply {
                setMargins(4, 0, 4, 8)
            }
        )

        root.addView(wgRow)

        btnExitApp = Button(this).apply {
            text = "✕ 완전 종료 (모든 서버·VPN 끄고 앱 닫기)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#263238"))
            setTextColor(Color.WHITE)
            setOnClickListener { exitApplicationCompletely() }
        }

        root.addView(
            btnExitApp,
            LinearLayout.LayoutParams(-1, (52 * d).toInt()).apply {
                setMargins(4, (18 * d).toInt(), 4, 4)
            }
        )

        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        fun utilBtn(t: String, f: () -> Unit) =
            Button(this).apply {
                text = t
                textSize = 12f
                setBackgroundColor(Color.TRANSPARENT)
                setTextColor(Color.parseColor("#1565C0"))
                setOnClickListener { f() }
            }

        utilRow.addView(utilBtn("로그") { startActivity(Intent(this, LogActivity::class.java)) })
        utilRow.addView(utilBtn("VPN 설정") { fallbackToSystemVpnSettings() })
        utilRow.addView(utilBtn("와이파이") { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        utilRow.addView(utilBtn("연결 테스트") { runTest(hostEt.text.toString().trim()) })

        root.addView(
            utilRow,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, 8, 0, 0)
            }
        )

        addFeatureToggleUI(root, d)

        setContentView(ScrollView(this).apply {
            addView(root)
        })

        refresh()
    }

    private fun exitApplicationCompletely() {
        Toast.makeText(
            this,
            "모든 연결을 종료하고 앱을 닫습니다...",
            Toast.LENGTH_SHORT
        ).show()

        try {
            LocalHotspot.stop()
            stopService(Intent(this, ServerService::class.java))
            stopClientSafely(silent = true)
            if (WireGuardService.running) {
                startService(Intent(this, WireGuardService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, WireGuardService::class.java))
            }
        } catch (_: Throwable) {}

        var tries = 0
        fun checkAndKill() {
            val busy = BraveVPNService.running || WireGuardService.running || ServerService.running
            if (!busy || tries >= 6) {
                try {
                    finishAndRemoveTask()
                } catch (_: Throwable) {
                    finish()
                }
                android.os.Process.killProcess(android.os.Process.myPid())
            } else {
                tries++
                uiHandler.postDelayed({ checkAndKill() }, 250)
            }
        }
        uiHandler.postDelayed({ checkAndKill() }, 300)
    }

    private fun startStatsUpdater() {
        uiHandler.postDelayed(object : Runnable {
            override fun run() {
                try {
                    refresh()

                    if (BraveVPNService.running) {
                        val stats = BraveVPNService.getStatsSafe()
                        if (stats != null && stats.size >= 4) {
                            val tx = stats[1]
                            val rx = stats[3]

                            val dTx = (tx - lastTx).coerceAtLeast(0L)
                            val dRx = (rx - lastRx).coerceAtLeast(0L)

                            fun formatBytes(b: Long): String {
                                if (b < 1024) return "${b}B"
                                if (b < 1024 * 1024) return String.format("%.1fKB", b / 1024.0)
                                return String.format("%.1fMB", b / (1024.0 * 1024.0))
                            }

                            val srvSuffix = if (ServerService.running) " | 서버 세션: ${ServerService.activeClientCount}개" else ""
                            statsText.text =
                                "▼ ${formatBytes(dRx)}/s ▲ ${formatBytes(dTx)}/s | 누적: ${formatBytes(tx + rx)}$srvSuffix"

                            lastTx = tx
                            lastRx = rx
                        }
                    } else {
                        if (BraveVPNService.lastError.isNotEmpty() && !isConnecting) {
                            updateStatus("VPN 연결 실패", BraveVPNService.lastError, Color.RED)
                        }
                        if (ServerService.running) {
                            val adblockInfo = if (FeatureFlags.isEnabled(this@MainActivity, FeatureFlags.ADBLOCK_ENABLED))
                                " | 광고차단:${AdBlockFilterManager.size()}" else ""
                            val wgInfo = if (WireGuardService.running) " | WG 활성" else ""
                            statsText.text = "접속 세션: ${ServerService.activeClientCount}개$adblockInfo$wgInfo"
                        } else if (WireGuardService.running) {
                            statsText.text = "WireGuard VPN 작동 중"
                        } else {
                            statsText.text = "속도: - | 데이터: -"
                        }
                    }
                } catch (_: Throwable) {}

                uiHandler.postDelayed(this, 1000)
            }
        }, 1000)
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
            uiHandler.postDelayed({
                selectedMode = "local"
                pendingNetwork = null
                requestVpnPermissionAndStart("127.0.0.1")
            }, 700)
            return
        }
        selectedMode = "local"
        pendingNetwork = null
        requestVpnPermissionAndStart("127.0.0.1")
    }

    private fun connectClientMode(mode: String) {
        if (WireGuardService.running) {
            Toast.makeText(this, "WireGuard를 먼저 끄세요.", Toast.LENGTH_SHORT).show()
            return
        }

        val host = hostEt.text.toString().trim().ifEmpty {
            NetUtil.serverHost(this).also { hostEt.setText(it) }
        }

        if (host.isEmpty()) {
            Toast.makeText(this, "서버 IP를 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }

        if (BraveVPNService.running) {
            updateStatus("모드 전환 중...", "기존 연결을 안전하게 해제하는 중", Color.parseColor("#F57C00"))
            stopClientSafely(silent = true)
            uiHandler.postDelayed({
                selectedMode = mode
                pendingNetwork = null
                requestVpnPermissionAndStart(host)
            }, 700)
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
            updateStatus("서버 시작 중...", "핫스팟 활성화 중", Color.parseColor("#F57C00"))
            LocalHotspot.start(
                this,
                onStoppedUi = {
                    runOnUiThread {
                        qrView.visibility = View.GONE
                        if (ServerService.running) {
                            stopService(Intent(this, ServerService::class.java))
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

            uiHandler.postDelayed({
                if (WireGuardService.running) {
                    updateStatus("WireGuard 연결됨", "S24+ 외부 IP 변경 적용됨", Color.parseColor("#6A1B9A"))
                } else {
                    val err = WireGuardService.lastError.ifEmpty { "로그 확인 필요" }
                    updateStatus("WireGuard 실패", err, Color.RED)
                }
                refresh()
            }, 3000)
        } catch (t: Throwable) {
            AppLog.e("ui", "WireGuard 서비스 시작 실패", t)
            Toast.makeText(this, "서비스 시작 실패: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopWireGuard() {
        try {
            if (WireGuardService.running) {
                startService(Intent(this, WireGuardService::class.java).setAction("stop"))
            } else {
                stopService(Intent(this, WireGuardService::class.java))
            }
        } catch (_: Throwable) {}

        updateStatus("대기 중", "WireGuard 해제됨", Color.parseColor("#333333"))
        uiHandler.postDelayed({ refresh() }, 500)
    }

    private fun stopClientSafely(silent: Boolean = false) {
        try {
            isConnecting = false
            uiHandler.removeCallbacks(timeoutRunnable)

            stopService(Intent(this, BraveVPNService::class.java))

            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            try { cm.bindProcessToNetwork(null) } catch (_: Throwable) {}
            wifiCallback?.let {
                try { cm.unregisterNetworkCallback(it) } catch (_: Throwable) {}
            }
            wifiCallback = null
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

            uiHandler.postDelayed({ refresh() }, 350)
        } catch (t: Throwable) {
            AppLog.e("ui", "종료 중 오류", t)
        }
    }

    private fun requestVpnPermissionAndStart(host: String) {
        if (isConnecting) return
        isConnecting = true

        val label = if (selectedMode == "local") "이 폰 보호 VPN" else "${selectedMode.uppercase()} 모드"
        updateStatus(
            "연결 준비 중...",
            "$label 로 연결 시도",
            Color.parseColor("#F57C00")
        )
        refresh()

        uiHandler.removeCallbacks(timeoutRunnable)
        uiHandler.postDelayed(timeoutRunnable, 15000)

        val prep = VpnService.prepare(this)
        if (prep != null) {
            pendingHost = host
            @Suppress("DEPRECATION")
            startActivityForResult(prep, 100)
        } else {
            startVpn(host)
        }
    }

    private fun startVpn(host: String) {
        try {
            isConnecting = false
            uiHandler.removeCallbacks(timeoutRunnable)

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

            uiHandler.postDelayed({
                if (BraveVPNService.running) {
                    syncStatusSummary()
                } else if (BraveVPNService.lastError.isNotEmpty()) {
                    updateStatus("VPN 연결 실패", BraveVPNService.lastError, Color.RED)
                }
                refresh()
            }, 500)
        } catch (t: Throwable) {
            isConnecting = false
            AppLog.e("ui", "startVpn 실패", t)
            updateStatus("연결 오류", t.message ?: "VPN 시작 실패", Color.RED)
            refresh()
        }
    }

    private fun updateStatus(title: String, desc: String, color: Int) {
        val icon = when {
            title.contains("연결됨") || title.contains("실행 중") -> "●"
            title.contains("중") -> "◐"
            title.contains("실패") || title.contains("오류") || title.contains("거부") || title.contains("초과") -> "✕"
            else -> "○"
        }
        statusTitle.text = "$icon $title"
        statusTitle.setTextColor(color)
        statusDesc.text = desc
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
        } else if (requestCode == 100) {
            isConnecting = false
            uiHandler.removeCallbacks(timeoutRunnable)
            if (resultCode == Activity.RESULT_OK) {
                startVpn(pendingHost)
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
            Toast.makeText(this, "방화벽 변경 → VPN 재적용 중...", Toast.LENGTH_SHORT).show()
            val mode = BraveVPNService.currentActiveMode.ifEmpty { "udp" }
            val host = if (mode == "local") "127.0.0.1" else hostEt.text.toString().trim().ifEmpty { NetUtil.serverHost(this) }
            stopClientSafely(silent = true)
            uiHandler.postDelayed({
                if (host.isNotEmpty()) {
                    selectedMode = mode
                    pendingNetwork = null
                    requestVpnPermissionAndStart(host)
                }
            }, 800)
        } else if (WireGuardService.running && FirewallManager.isApplyToWireGuard(this)) {
            Toast.makeText(this, "방화벽 변경 → WireGuard 재적용 중...", Toast.LENGTH_SHORT).show()
            stopWireGuard()
            uiHandler.postDelayed({
                val f = java.io.File(filesDir, "wg.conf")
                if (f.exists()) reallyStartWg(f.absolutePath)
            }, 900)
        }
    }

    private fun runTest(host: String) {
        if (host.isEmpty()) {
            Toast.makeText(this, "IP를 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "테스트 중...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val tcpResult = Socks5Test.tcp(this, host, ServerService.PORT)
                val udpResult = Socks5Test.udp(this, host, ServerService.PORT)
                val msg = "대상: $host\nTCP: $tcpResult\nUDP: $udpResult"
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this)
                            .setTitle("결과")
                            .setMessage(msg)
                            .setPositiveButton("확인", null)
                            .show()
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this)
                            .setTitle("테스트 실패")
                            .setMessage("예외 발생: ${e.message}")
                            .setPositiveButton("확인", null)
                            .show()
                    }
                }
            }
        }.start()
    }

    private fun syncStatusSummary() {
        if (isConnecting) return
        val srvOn = ServerService.running
        val vpnOn = BraveVPNService.running
        val wgOn = WireGuardService.running
        val activeMode = BraveVPNService.currentActiveMode

        when {
            srvOn && vpnOn && activeMode == "local" -> updateStatus(
                "서버 + 이 폰 보호 실행 중",
                "SSID: ${LocalHotspot.ssid} | PW: ${LocalHotspot.pass}\n이 폰 방화벽·광고차단·DNS 독립 활성",
                Color.parseColor("#1565C0")
            )
            srvOn && vpnOn -> updateStatus(
                "서버 + 클라이언트 VPN 실행 중",
                "SSID: ${LocalHotspot.ssid} | 모드: ${activeMode.uppercase()}",
                Color.parseColor("#1565C0")
            )
            srvOn -> updateStatus(
                "서버 실행 중",
                "SSID: ${LocalHotspot.ssid}\nPW: ${LocalHotspot.pass}",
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

        if (srvOn) {
            btnServer.text = "서버 중지 (실행 중)"
            btnServer.setBackgroundColor(Color.parseColor("#C62828"))
        } else {
            btnServer.text = "서버 시작 (데이터 폰 / S24+)"
            btnServer.setBackgroundColor(Color.parseColor("#1565C0"))
        }

        btnWg?.isEnabled = !vpnOn && !wgOn
        btnWgStop?.isEnabled = wgOn
        btnClientUdp.isEnabled = !wgOn && !isConnecting
        btnClientTcp.isEnabled = !wgOn && !isConnecting
        btnDisconnect.isEnabled = vpnOn || isConnecting
        btnLocalGuard.isEnabled = !wgOn && !isConnecting

        if (wgOn) {
            btnLocalGuard.text = "🛡️ 이 폰 보호 VPN (WireGuard 실행 중 불가)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#78909C"))
        } else if (vpnOn && activeMode == "local") {
            btnLocalGuard.text = "● 이 폰 보호 VPN 켜짐 (눌러서 끄기)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#1B5E20"))
        } else if (vpnOn) {
            btnLocalGuard.text = "🛡️ 이 폰 보호 VPN으로 전환 (서버 없이 사용)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#455A64"))
        } else {
            btnLocalGuard.text = "🛡️ 이 폰 보호 VPN 켜기 (서버 없이 사용)"
            btnLocalGuard.setBackgroundColor(Color.parseColor("#00695C"))
        }

        if (vpnOn) {
            if (activeMode == "tcp") {
                btnClientUdp.text = "🎮 UDP로 전환\n(게임용)"
                btnClientUdp.setBackgroundColor(Color.parseColor("#546E7A"))
                btnClientTcp.text = "● TCP 연결됨\n(쇼핑/웹)"
                btnClientTcp.setBackgroundColor(Color.parseColor("#00838F"))
            } else if (activeMode == "local") {
                btnClientUdp.text = "🎮 UDP 연결\n(게임용)"
                btnClientUdp.setBackgroundColor(Color.parseColor("#2E7D32"))
                btnClientTcp.text = "🛒 TCP 연결\n(롯데·H몰·웹용)"
                btnClientTcp.setBackgroundColor(Color.parseColor("#00838F"))
            } else {
                btnClientUdp.text = "● UDP 연결됨\n(게임)"
                btnClientUdp.setBackgroundColor(Color.parseColor("#2E7D32"))
                btnClientTcp.text = "🛒 TCP로 전환\n(롯데·H몰·웹)"
                btnClientTcp.setBackgroundColor(Color.parseColor("#546E7A"))
            }
        } else {
            btnClientUdp.text = "🎮 UDP 연결\n(게임용)"
            btnClientUdp.setBackgroundColor(Color.parseColor("#2E7D32"))
            btnClientTcp.text = "🛒 TCP 연결\n(롯데·H몰·웹용)"
            btnClientTcp.setBackgroundColor(Color.parseColor("#00838F"))
        }

        if (!isConnecting && BraveVPNService.lastError.isEmpty() && (srvOn || vpnOn || wgOn)) {
            syncStatusSummary()
        }

        adblockStatusTv?.text = getAdGuardStatus()
        dnsStatusTv?.text = getDnsStatus()
        syncFirewallCard()
    }

    private fun syncFirewallCard() {
        suppressFwSwitch = true
        swFirewallMain?.isChecked = FirewallManager.isEnabled(this)
        suppressFwSwitch = false
        firewallStatusTv?.text = FirewallManager.summaryText(this)
        val needUsage = FirewallManager.getMode(this) == FirewallManager.Mode.FOREGROUND_ONLY &&
            !ForegroundAppTracker.hasUsageAccess(this)
        btnUsageAccessMain?.visibility = if (needUsage) View.VISIBLE else View.GONE
        val needBattery = !ForegroundAppTracker.isBatteryOptimizationIgnored(this)
        btnBatteryOptMain?.visibility = if (needBattery) View.VISIBLE else View.GONE
        syncUpstreamCard()
    }

    private fun syncUpstreamCard() {
        suppressUpstreamSwitch = true
        swUpstreamMain?.isChecked = UpstreamProxyManager.isEnabled(this)
        suppressUpstreamSwitch = false
        val on = UpstreamProxyManager.isEnabled(this)
        upstreamStatusTv?.text = if (on) {
            "현재: ON · ${UpstreamProxyManager.getEndpointText(this)} 경유 (VPN 루프 자동 제외)"
        } else {
            "현재: OFF · 한국 일반/WireGuard 사용 시 꺼둠"
        }
        upstreamStatusTv?.setTextColor(
            Color.parseColor(if (on) "#00695C" else "#666666")
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
    }

    private fun fallbackToSystemVpnSettings() {
        Toast.makeText(this, "시스템 VPN 설정 화면으로 이동합니다.", Toast.LENGTH_SHORT).show()
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun addFeatureToggleUI(root: LinearLayout, d: Float) {
        val sectionLabel = TextView(this).apply {
            text = "⚙️ VPN 기능 및 방화벽 (서버 ON/OFF 무관)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4A148C"))
            setPadding((4 * d).toInt(), (20 * d).toInt(), 0, (8 * d).toInt())
        }
        root.addView(sectionLabel)

        btnLocalGuard = Button(this).apply {
            text = "🛡️ 이 폰 보호 VPN 켜기 (서버 없이 사용)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#00695C"))
            setTextColor(Color.WHITE)
            setOnClickListener { toggleLocalGuard() }
        }
        root.addView(
            btnLocalGuard,
            LinearLayout.LayoutParams(-1, (50 * d).toInt()).apply {
                setMargins(4, 0, 4, (10 * d).toInt())
            }
        )

        // ★ 앱별 방화벽 카드
        val fwCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.WHITE)
        }
        val fwSwitch = Switch(this).apply {
            text = "🛡️ 방화벽 (실행 중만 허용 · 백그라운드 차단)"
            textSize = 14f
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
        val fwStatus = TextView(this).apply {
            text = FirewallManager.summaryText(this@MainActivity)
            textSize = 12f
            setTextColor(Color.parseColor("#1565C0"))
            setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        }
        firewallStatusTv = fwStatus
        val usageBtn = Button(this).apply {
            text = "⚠️ 백그라운드 앱 정밀 차단 → 사용 정보 권한 허용"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#FFF3E0"))
            setTextColor(Color.parseColor("#E65100"))
            setOnClickListener { ForegroundAppTracker.openUsageAccessSettings(this@MainActivity) }
        }
        btnUsageAccessMain = usageBtn
        val batteryBtn = Button(this).apply {
            text = "🔋 배터리 최적화 제외 설정 (VPN 끊김 방지)"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#FFF3E0"))
            setTextColor(Color.parseColor("#E65100"))
            setOnClickListener { ForegroundAppTracker.openBatteryOptimizationSettings(this@MainActivity) }
        }
        btnBatteryOptMain = batteryBtn
        val btnFirewall = Button(this).apply {
            text = "앱별 방화벽 상세 설정 (예외·항상 차단/허용)"
            textSize = 13f
            setBackgroundColor(Color.parseColor("#283593"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this@MainActivity, FirewallActivity::class.java), 103)
            }
        }
        fwCard.addView(fwSwitch)
        fwCard.addView(fwStatus)
        fwCard.addView(usageBtn, LinearLayout.LayoutParams(-1, (42 * d).toInt()).apply {
            setMargins(0, 0, 0, (6 * d).toInt())
        })
        fwCard.addView(batteryBtn, LinearLayout.LayoutParams(-1, (42 * d).toInt()).apply {
            setMargins(0, 0, 0, (6 * d).toInt())
        })
        fwCard.addView(btnFirewall, LinearLayout.LayoutParams(-1, (44 * d).toInt()))
        root.addView(fwCard, LinearLayout.LayoutParams(-1, -2).apply { setMargins(4, 0, 4, (8 * d).toInt()) })
        syncFirewallCard()

        root.addView(buildToggleCard(d, "🛡️ DNS 보호 (DoH 1.1.1.1)",
            "토글 ON 시 암호화 DoH DNS 사용, OFF 시 일반 시스템 DNS (서버 무관 즉시 적용)", FeatureFlags.DNS_ENABLED))
        root.addView(buildToggleCard(d, "🚫 광고 차단 (AdGuard)",
            "광고/추적 도메인 차단 (서버 ON/OFF 무관 무중단 즉시 적용)", FeatureFlags.ADBLOCK_ENABLED))
        root.addView(buildUpstreamProxyCard(d), LinearLayout.LayoutParams(-1, -2)
            .apply { setMargins(4, (8 * d).toInt(), 4, 0) })

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.parseColor("#EEF2F7"))
        }
        val adblockStatus = TextView(this).apply {
            text = getAdGuardStatus()
            textSize = 12f
            setTextColor(Color.parseColor("#1565C0"))
            setTypeface(null, Typeface.BOLD)
        }
        val dnsStatus = TextView(this).apply {
            text = getDnsStatus()
            textSize = 11f
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, (4 * d).toInt(), 0, 0)
        }
        adblockStatusTv = adblockStatus
        dnsStatusTv = dnsStatus
        statusCard.addView(adblockStatus)
        statusCard.addView(dnsStatus)

        val refreshBtn = Button(this).apply {
            text = "🔄 상태 갱신"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#1565C0"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                adblockStatus.text = getAdGuardStatus()
                dnsStatus.text = getDnsStatus()
                syncFirewallCard()
            }
        }
        statusCard.addView(refreshBtn, LinearLayout.LayoutParams(-1, (40 * d).toInt())
            .apply { setMargins(0, (8 * d).toInt(), 0, 0) })
        root.addView(statusCard, LinearLayout.LayoutParams(-1, -2)
            .apply { setMargins(4, (8 * d).toInt(), 4, 0) })

        val hint = TextView(this).apply {
            text = "✅ 서버 실행 여부와 관계없이 동작합니다\n" +
                   "  · 한국 일반: WireGuard OFF + 외부 프록시 OFF\n" +
                   "  · 한국 IP 변경: WireGuard만 ON (프록시 OFF)\n" +
                   "  · 중국 사용: v2rayNG/NekoBox 프록시(10808) ON + 외부 프록시 ON"
            textSize = 10f
            setTextColor(Color.parseColor("#2E7D32"))
            setPadding(4, (8 * d).toInt(), 4, 0)
            setLineSpacing(0f, 1.3f)
        }
        root.addView(hint)
    }

    private fun buildUpstreamProxyCard(d: Float): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.WHITE)
        }
        val sw = Switch(this).apply {
            text = "🌏 외부 프록시 우회 (중국 · v2rayNG / NekoBox)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            isChecked = UpstreamProxyManager.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressUpstreamSwitch) return@setOnCheckedChangeListener
                val raw = upstreamHostEt?.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty()) UpstreamProxyManager.setEndpoint(this@MainActivity, raw)
                UpstreamProxyManager.setEnabled(this@MainActivity, isChecked)
                ServerService.serverInstance?.clearDnsCache()
                BraveVPNService.localSocksInstance?.clearDnsCache()
                syncUpstreamCard()
                if (BraveVPNService.running) {
                    reapplyFirewallIfActive()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "외부 프록시 우회 ${if (isChecked) "ON" else "OFF"} 즉시 적용됨",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        swUpstreamMain = sw

        val statusTv = TextView(this).apply {
            textSize = 12f
            setPadding(0, (4 * d).toInt(), 0, (6 * d).toInt())
        }
        upstreamStatusTv = statusTv

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val et = EditText(this).apply {
            hint = "127.0.0.1:10808"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13f
            setText(UpstreamProxyManager.getEndpointText(this@MainActivity))
            setBackgroundColor(Color.parseColor("#F5F7FA"))
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
        }
        upstreamHostEt = et

        val testBtn = Button(this).apply {
            text = "저장/테스트"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#00695C"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                val raw = et.text.toString().trim()
                if (!UpstreamProxyManager.setEndpoint(this@MainActivity, raw)) {
                    Toast.makeText(this@MainActivity, "형식 오류 (예: 127.0.0.1:10808)", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                et.setText(UpstreamProxyManager.getEndpointText(this@MainActivity))
                syncUpstreamCard()
                val h = UpstreamProxyManager.getHost(this@MainActivity)
                val p = UpstreamProxyManager.getPort(this@MainActivity)
                Toast.makeText(this@MainActivity, "연결 테스트 중...", Toast.LENGTH_SHORT).show()
                thread(isDaemon = true) {
                    val res = UpstreamProxyManager.testConnection(h, p)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("외부 SOCKS5 연결 테스트")
                                .setMessage(res)
                                .setPositiveButton("확인", null)
                                .show()
                        }
                    }
                }
                if (UpstreamProxyManager.isEnabled(this@MainActivity) && BraveVPNService.running) {
                    reapplyFirewallIfActive()
                }
            }
        }

        row.addView(et, LinearLayout.LayoutParams(0, -2, 1f).apply {
            setMargins(0, 0, (8 * d).toInt(), 0)
        })
        row.addView(testBtn, LinearLayout.LayoutParams(-2, (40 * d).toInt()))

        val descTv = TextView(this).apply {
            text = "중국에서는 v2rayNG/NekoBox를 프록시 모드(10808)로 켜고 이 스위치를 ON 하세요. WireGuard는 끄세요."
            textSize = 11f
            setTextColor(Color.parseColor("#777777"))
            setPadding(0, (6 * d).toInt(), 0, 0)
        }

        card.addView(sw)
        card.addView(statusTv)
        card.addView(row)
        card.addView(descTv)
        syncUpstreamCard()
        return card
    }

    private fun buildToggleCard(d: Float, title: String, desc: String, key: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.WHITE)
        }
        val sw = Switch(this).apply {
            text = title
            textSize = 14f
            isChecked = FeatureFlags.isEnabled(context, key)
            setOnCheckedChangeListener { _, isChecked ->
                FeatureFlags.setEnabled(context, key, isChecked)
                applyFeatureChange(key, isChecked)
            }
        }
        val descTv = TextView(this).apply {
            text = desc
            textSize = 11f
            setTextColor(Color.parseColor("#888888"))
            setPadding(0, (4 * d).toInt(), 0, 0)
        }
        card.addView(sw)
        card.addView(descTv)
        return card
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
            "🛡️ DNS 보호: ON (DoH 1.1.1.1 암호화)" else "🛡️ DNS 보호: OFF (일반 시스템 DNS)"
    }

    private fun applyFeatureChange(key: String, enabled: Boolean) {
        when (key) {
            FeatureFlags.ADBLOCK_ENABLED -> {
                if (enabled && AdBlockFilterManager.size() == 0) {
                    thread(isDaemon = true) { AdBlockFilterManager.load(applicationContext) }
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
}
