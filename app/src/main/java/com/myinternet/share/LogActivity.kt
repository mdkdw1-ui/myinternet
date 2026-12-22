package com.myinternet.share

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 로그 화면. (v1.30 고급화: 어두운 콘솔 패널 + 그라디언트 헤더 + 칩형 버튼)
 */
class LogActivity : LifecycleActivity() {
    private lateinit var tv: TextView
    private lateinit var scroll: ScrollView
    private lateinit var modeBtn: Button
    private var text = ""
    @Volatile private var isLoading = false
    @Volatile private var showRawLogcat = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupSystemBars()
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackground(UiKit.gradient(this@LogActivity, intArrayOf(UiTheme.NAVY_DEEP, 0xFF143C55.toInt()), 0f))
            elevation = dp(4).toFloat()
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        header.addView(UiKit.text(this, "로그", 19f, android.graphics.Color.WHITE, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(UiKit.chip(this, "app · hev · xray · logcat", android.graphics.Color.WHITE, 0x26FFFFFF, 0x40FFFFFF))
        root.addView(header)

        // 동작 버튼 — 작은 화면에서도 잘리지 않게 가로 스크롤
        val actionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(14), dp(10), dp(14), dp(4))
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun pill(label: String, bg: Int, fg: Int, bordered: Boolean = false, action: () -> Unit): Button {
            val b = Button(this).apply {
                this.text = label
                textSize = 12f
                isAllCaps = false
                setTypeface(null, Typeface.BOLD)
                setTextColor(fg)
                stateListAnimator = null
                val content = if (bordered) UiKit.rounded(this@LogActivity, 13f, bg, 1f, UiKit.BORDER)
                else UiKit.rounded(this@LogActivity, 13f, bg)
                setBackground(UiKit.withRipple(this@LogActivity, content, onLight = UiTheme.relativeLuminance(bg) > 0.55))
                minHeight = 0
                minimumHeight = 0
                minWidth = dp(64)
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { action() }
            }
            row.addView(b, LinearLayout.LayoutParams(-2, dp(40)).apply { rightMargin = dp(8) })
            return b
        }
        pill("새로고침", UiTheme.ACCENT_DARK, android.graphics.Color.WHITE) { load() }
        pill("복사", UiKit.SURFACE, UiKit.ACCENT_DARK, bordered = true) { copy() }
        pill("공유", UiKit.SURFACE, UiKit.ACCENT_DARK, bordered = true) { share() }
        pill("지우기", UiTheme.FAIL_BG, UiTheme.FAIL_FG) {
            AppLog.clear(this) {
                lifecycleScope.launch(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) load()
                }
            }
        }
        modeBtn = pill("핵심만", UiTheme.CHIP_BG, UiTheme.CHIP_FG) {
            showRawLogcat = !showRawLogcat
            modeBtn.text = if (showRawLogcat) "전체(원본)" else "핵심만"
            load()
        }
        actionScroll.addView(row, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(actionScroll, LinearLayout.LayoutParams(-1, -2))

        // 어두운 콘솔형 로그 패널(둥근 모서리 + 보더 + 그림자)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(UiKit.gradient(this@LogActivity, intArrayOf(0xFF0F1B2A.toInt(), 0xFF16283A.toInt()), 18f, 1f, 0xFF22384E.toInt()))
            elevation = dp(3).toFloat()
            setPadding(dp(12), dp(10), dp(8), dp(10))
        }
        tv = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFD7E3EE.toInt())
            setTextIsSelectable(true)
            includeFontPadding = false
            setLineSpacing(0f, 1.15f)
            setPadding(0, 0, dp(4), 0)
        }
        scroll = ScrollView(this).apply { addView(tv) }
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(panel, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            setMargins(dp(14), dp(6), dp(14), dp(14))
        })

        setContentView(root)
        load()
    }

    @Suppress("DEPRECATION")
    private fun setupSystemBars() {
        try {
            window.statusBarColor = UiTheme.NAVY_DEEP
            window.navigationBarColor = UiTheme.BG
            var flags = window.decorView.systemUiVisibility
            flags = flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = flags
        } catch (_: Throwable) {
        }
    }

    private fun load() {
        if (isLoading) return
        isLoading = true
        tv.text = "불러오는 중..."
        val rawMode = showRawLogcat
        lifecycleScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val appLog = AppLog.readFile(this@LogActivity, "app.log")
                    val hevLog = AppLog.readFile(this@LogActivity, "hev.log")
                    val xrayLog = AppLog.readFile(this@LogActivity, EmbeddedXrayManager.XRAY_LOG)
                    val crashLog = AppLog.readCrashBuffer()
                    val logcatText = if (rawMode) AppLog.readLogcat() else AppLog.readLogcatFiltered()
                    val errorSummary = AppLog.extractErrorSummary(appLog, hevLog, xrayLog, crashLog, logcatText)

                    val sb = StringBuilder()
                    sb.append("=== crash 버퍼 ===\n").append(crashLog)
                    sb.append("\n=== xray.log (내장 코어 · 끝 400줄) ===\n")
                        .append(xrayLog.lineSequence().toList().takeLast(400).joinToString("\n"))
                    sb.append("\n=== hev.log ===\n").append(hevLog.takeLast(30_000))
                    sb.append(if (rawMode) "\n=== logcat (전체 원본) ===\n" else "\n=== logcat (MyInternet · 에러) ===\n").append(logcatText)
                    sb.append("\n=== app.log ===\n").append(appLog.takeLast(80_000))
                    sb.append("\n\n=== 최근 오류 요약 ===\n").append(errorSummary)
                    sb.toString().takeLast(200_000)
                }
                text = loaded
                if (!isFinishing && !isDestroyed) {
                    tv.text = text
                    scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!isFinishing && !isDestroyed) {
                    tv.text = "로그 불러오기 실패: ${t.message}"
                }
            } finally {
                isLoading = false
            }
        }
    }

    private fun copy() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("myinternet log", text))
        Toast.makeText(this, "로그를 복사했습니다", Toast.LENGTH_SHORT).show()
    }

    private fun share() {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(i, "로그 공유"))
    }
}
