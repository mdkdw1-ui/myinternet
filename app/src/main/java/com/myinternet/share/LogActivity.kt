package com.myinternet.share

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class LogActivity : Activity() {
    private lateinit var tv: TextView
    private lateinit var scroll: ScrollView
    private lateinit var modeBtn: Button
    private var text = ""
    @Volatile private var isLoading = false
    @Volatile private var showRawLogcat = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (8 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(t: String, f: () -> Unit): Button {
            val b = Button(this).apply {
                this.text = t
                textSize = 11f
                setPadding(4, 8, 4, 8)
                setOnClickListener { f() }
            }
            row.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            return b
        }
        btn("새로고침") { load() }
        btn("복사") { copy() }
        btn("공유") { share() }
        btn("지우기") {
            AppLog.clear(this) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) load()
                }
            }
        }
        modeBtn = btn("핵심만") {
            showRawLogcat = !showRawLogcat
            modeBtn.text = if (showRawLogcat) "전체중" else "핵심만"
            load()
        }
        root.addView(row)

        tv = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        scroll = ScrollView(this).apply { addView(tv) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        load()
    }

    private fun load() {
        if (isLoading) return
        isLoading = true
        tv.text = "불러오는 중..."
        val rawMode = showRawLogcat
        Thread {
            try {
                val appLog = AppLog.readFile(this, "app.log")
                val hevLog = AppLog.readFile(this, "hev.log")
                val xrayLog = AppLog.readFile(this, EmbeddedXrayManager.XRAY_LOG)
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
                text = sb.toString().takeLast(200_000)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        tv.text = text
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        tv.text = "로그 불러오기 실패: ${t.message}"
                    }
                }
            } finally {
                isLoading = false
            }
        }.start()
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
