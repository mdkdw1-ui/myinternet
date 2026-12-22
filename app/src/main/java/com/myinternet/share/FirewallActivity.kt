package com.myinternet.share

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class FirewallActivity : LifecycleActivity() {

    private data class AppEntry(
        val packageName: String,
        val label: String,
        val isSystem: Boolean
    )

    private enum class FilterTab { ALL, USER, SYSTEM, SELECTED }

    private class Holder(
        val icon: ImageView,
        val title: TextView,
        val sub: TextView,
        val stateLabel: TextView,
        val sw: Switch
    )

    private lateinit var swEnable: Switch
    private lateinit var swWg: Switch
    private lateinit var btnModeForeground: Button
    private lateinit var btnModeBlacklist: Button
    private lateinit var btnModeWhitelist: Button
    private lateinit var btnUsageAccess: Button
    private lateinit var tvSummary: TextView
    private lateinit var etSearch: EditText
    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView
    private lateinit var tabButtons: Map<FilterTab, Button>

    private var allApps: List<AppEntry> = emptyList()
    private var filteredApps: List<AppEntry> = emptyList()
    private var currentTab = FilterTab.USER
    private var searchQuery = ""
    private var hasChanges = false

    private val iconCache = ConcurrentHashMap<String, Drawable>()
    private lateinit var adapter: AppListAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupSystemBars()
        buildUI()
        loadInstalledApps()
    }

    @Suppress("DEPRECATION")
    private fun setupSystemBars() {
        try {
            window.statusBarColor = UiTheme.NAVY_DEEP
            window.navigationBarColor = UiKit.BG
            var flags = window.decorView.systemUiVisibility
            flags = flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = flags
        } catch (_: Throwable) {
        }
    }

    override fun onResume() {
        super.onResume()
        updateControlsState()
    }

    private fun buildUI() {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackground(UiKit.gradient(this@FirewallActivity, intArrayOf(UiTheme.NAVY_DEEP, 0xFF143C55.toInt()), 0f))
            elevation = (4 * d)
            setPadding(pad, (12 * d).toInt(), pad, (12 * d).toInt())
        }
        val btnBack = Button(this).apply {
            text = "← 뒤로"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finishWithResult() }
        }
        val titleTv = TextView(this).apply {
            text = "🛡️ 앱별 방화벽 설정"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val btnClear = Button(this).apply {
            text = "초기화"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                FirewallManager.clearCurrentModeApps(this@FirewallActivity)
                hasChanges = true
                updateControlsState()
                applyFilter()
                Toast.makeText(this@FirewallActivity, "현재 모드 목록을 초기화했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        header.addView(btnBack, LinearLayout.LayoutParams(-2, -2))
        header.addView(titleTv, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(btnClear, LinearLayout.LayoutParams(-2, -2))
        root.addView(header)

        val controlCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackground(UiKit.rounded(this@FirewallActivity, 18f, UiKit.SURFACE, 1f, UiKit.BORDER))
            setPadding(pad, (12 * d).toInt(), pad, (12 * d).toInt())
            elevation = (3 * d)
        }

        swEnable = Switch(this).apply {
            text = "방화벽 활성화"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            isChecked = FirewallManager.isEnabled(this@FirewallActivity)
            setOnCheckedChangeListener { _, checked ->
                FirewallManager.setEnabled(this@FirewallActivity, checked)
                hasChanges = true
                updateControlsState()
                adapter.notifyDataSetChanged()
            }
        }

        swWg = Switch(this).apply {
            text = "WireGuard에도 정적 규칙(항상 차단/허용) 적용"
            textSize = 12f
            isChecked = FirewallManager.isApplyToWireGuard(this@FirewallActivity)
            setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
            setOnCheckedChangeListener { _, checked ->
                FirewallManager.setApplyToWireGuard(this@FirewallActivity, checked)
                hasChanges = true
            }
        }

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
        }
        btnModeForeground = Button(this).apply {
            text = "백그라운드 차단\n(실행 중만 허용)"
            textSize = 11f
            setOnClickListener {
                FirewallManager.setMode(this@FirewallActivity, FirewallManager.Mode.FOREGROUND_ONLY)
                hasChanges = true
                updateControlsState()
                applyFilter()
            }
        }
        btnModeBlacklist = Button(this).apply {
            text = "항상 차단\n(선택 앱)"
            textSize = 11f
            setOnClickListener {
                FirewallManager.setMode(this@FirewallActivity, FirewallManager.Mode.BLACKLIST)
                hasChanges = true
                updateControlsState()
                applyFilter()
            }
        }
        btnModeWhitelist = Button(this).apply {
            text = "항상 허용\n(선택 앱만)"
            textSize = 11f
            setOnClickListener {
                FirewallManager.setMode(this@FirewallActivity, FirewallManager.Mode.WHITELIST)
                hasChanges = true
                updateControlsState()
                applyFilter()
            }
        }
        modeRow.addView(btnModeForeground, LinearLayout.LayoutParams(0, (50 * d).toInt(), 1.2f).apply {
            setMargins(0, 0, (3 * d).toInt(), 0)
        })
        modeRow.addView(btnModeBlacklist, LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
            setMargins((3 * d).toInt(), 0, (3 * d).toInt(), 0)
        })
        modeRow.addView(btnModeWhitelist, LinearLayout.LayoutParams(0, (50 * d).toInt(), 1f).apply {
            setMargins((3 * d).toInt(), 0, 0, 0)
        })

        btnUsageAccess = Button(this).apply {
            text = "⚠️ 사용 정보 접근 권한 허용하기 (백그라운드 앱 판별에 필요)"
            textSize = 12f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setBackground(UiKit.withRipple(this@FirewallActivity, UiKit.rounded(this@FirewallActivity, 12f, UiTheme.WARN_BG, 1f, 0xFFF0D3A6.toInt()), onLight = true))
            setTextColor(UiTheme.WARN_FG)
            stateListAnimator = null
            setOnClickListener {
                ForegroundAppTracker.openUsageAccessSettings(this@FirewallActivity)
            }
        }

        tvSummary = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.ACCENT_DARK)
            setPadding(0, (8 * d).toInt(), 0, 0)
        }

        controlCard.addView(swEnable)
        controlCard.addView(swWg)
        controlCard.addView(modeRow)
        controlCard.addView(btnUsageAccess, LinearLayout.LayoutParams(-1, (42 * d).toInt()).apply {
            setMargins(0, (6 * d).toInt(), 0, 0)
        })
        controlCard.addView(tvSummary)
        root.addView(controlCard, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, (10 * d).toInt(), pad, (8 * d).toInt())
        })

        etSearch = EditText(this).apply {
            hint = "앱 이름 또는 패키지명 검색..."
            textSize = 13f
            setSingleLine(true)
            setTextColor(UiKit.INK)
            setHintTextColor(UiKit.INK_FAINT)
            setBackground(UiKit.rounded(this@FirewallActivity, 14f, UiKit.SURFACE, 1f, UiKit.BORDER))
            setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                    applyFilter()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(etSearch, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, 0, pad, (6 * d).toInt())
        })

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val map = LinkedHashMap<FilterTab, Button>()
        fun addTab(tab: FilterTab, label: String) {
            val b = Button(this).apply {
                text = label
                textSize = 11f
                setPadding(2, 4, 2, 4)
                setOnClickListener {
                    currentTab = tab
                    updateTabButtons()
                    applyFilter()
                }
            }
            map[tab] = b
            tabRow.addView(b, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply {
                setMargins(2, 0, 2, 0)
            })
        }
        addTab(FilterTab.USER, "사용자 앱")
        addTab(FilterTab.SYSTEM, "시스템 앱")
        addTab(FilterTab.ALL, "전체")
        addTab(FilterTab.SELECTED, "선택됨")
        tabButtons = map
        root.addView(tabRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, 0, pad, (6 * d).toInt())
        })

        val bulkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSelectAll = Button(this).apply {
            text = "현재 목록 모두 선택"
            textSize = 12f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            stateListAnimator = null
            setBackground(UiKit.withRipple(this@FirewallActivity, UiKit.rounded(this@FirewallActivity, 12f, UiTheme.CHIP_BG), onLight = true))
            setTextColor(UiTheme.CHIP_FG)
            setOnClickListener {
                FirewallManager.setAppsSelected(this@FirewallActivity, filteredApps.map { it.packageName }, true)
                hasChanges = true
                updateControlsState()
                adapter.notifyDataSetChanged()
            }
        }
        val btnUnselectAll = Button(this).apply {
            text = "현재 목록 선택 해제"
            textSize = 12f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            stateListAnimator = null
            setBackground(UiKit.withRipple(this@FirewallActivity, UiKit.rounded(this@FirewallActivity, 12f, UiKit.SURFACE, 1f, UiKit.BORDER), onLight = true))
            setTextColor(UiKit.INK_DIM)
            setOnClickListener {
                FirewallManager.setAppsSelected(this@FirewallActivity, filteredApps.map { it.packageName }, false)
                hasChanges = true
                updateControlsState()
                adapter.notifyDataSetChanged()
            }
        }
        bulkRow.addView(btnSelectAll, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply {
            setMargins(0, 0, (4 * d).toInt(), 0)
        })
        bulkRow.addView(btnUnselectAll, LinearLayout.LayoutParams(0, (38 * d).toInt(), 1f).apply {
            setMargins((4 * d).toInt(), 0, 0, 0)
        })
        root.addView(bulkRow, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(pad, 0, pad, (6 * d).toInt())
        })

        tvEmpty = TextView(this).apply {
            text = "앱 목록을 불러오는 중..."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#666666"))
            setPadding(pad, (32 * d).toInt(), pad, pad)
        }
        root.addView(tvEmpty)

        adapter = AppListAdapter()
        listView = ListView(this).apply {
            this.adapter = this@FirewallActivity.adapter
            dividerHeight = 1
        }
        root.addView(listView, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
        updateControlsState()
        updateTabButtons()
    }

    private fun updateControlsState() {
        val enabled = FirewallManager.isEnabled(this)
        val mode = FirewallManager.getMode(this)
        swWg.isEnabled = enabled && mode != FirewallManager.Mode.FOREGROUND_ONLY

        fun styleBtn(b: Button, active: Boolean, activeColor: String) {
            b.stateListAnimator = null
            if (active) {
                val c = Color.parseColor(activeColor)
                b.setBackground(UiKit.withRipple(this, UiKit.rounded(this, 12f, c)))
                b.setTextColor(Color.WHITE)
                b.elevation = 2 * resources.displayMetrics.density
            } else {
                b.setBackground(UiKit.withRipple(this, UiKit.rounded(this, 12f, UiTheme.CHIP_BG, 1f, UiKit.BORDER), onLight = true))
                b.setTextColor(UiKit.INK_DIM)
                b.elevation = 0f
            }
        }

        styleBtn(btnModeForeground, mode == FirewallManager.Mode.FOREGROUND_ONLY, "#00695C")
        styleBtn(btnModeBlacklist, mode == FirewallManager.Mode.BLACKLIST, "#C62828")
        styleBtn(btnModeWhitelist, mode == FirewallManager.Mode.WHITELIST, "#2E7D32")

        val needUsage = mode == FirewallManager.Mode.FOREGROUND_ONLY && !ForegroundAppTracker.hasUsageAccess(this)
        btnUsageAccess.visibility = if (needUsage) View.VISIBLE else View.GONE

        tvSummary.text = if (mode == FirewallManager.Mode.FOREGROUND_ONLY && enabled) {
            FirewallManager.summaryText(this) + "\n· 스위치 ON 앱은 화면이 꺼져도 백그라운드 허용"
        } else {
            FirewallManager.summaryText(this)
        }
    }

    private fun updateTabButtons() {
        for ((tab, btn) in tabButtons) {
            btn.stateListAnimator = null
            if (tab == currentTab) {
                btn.setBackground(UiKit.withRipple(this, UiKit.rounded(this, 12f, UiKit.ACCENT_DARK)))
                btn.setTextColor(Color.WHITE)
            } else {
                btn.setBackground(UiKit.withRipple(this, UiKit.rounded(this, 12f, UiKit.SURFACE, 1f, UiKit.BORDER), onLight = true))
                btn.setTextColor(UiKit.INK_DIM)
            }
        }
    }

    private fun loadInstalledApps() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                val pm = packageManager
                val apps = try {
                    pm.getInstalledApplications(PackageManager.GET_META_DATA)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
                apps
                    .filter { it.packageName != packageName }
                    .map { info ->
                        val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                            (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                        val label = try {
                            pm.getApplicationLabel(info).toString()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            info.packageName
                        }
                        AppEntry(info.packageName, label, isSys)
                    }
                    .sortedWith(compareBy<AppEntry> { it.isSystem }.thenBy { it.label.lowercase() })
            }
            if (!isFinishing && !isDestroyed) {
                allApps = list
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val selectedSet = FirewallManager.getSelectedApps(this)
        filteredApps = allApps.filter { app ->
            val tabOk = when (currentTab) {
                FilterTab.ALL -> true
                FilterTab.USER -> !app.isSystem
                FilterTab.SYSTEM -> app.isSystem
                FilterTab.SELECTED -> selectedSet.contains(app.packageName)
            }
            if (!tabOk) return@filter false
            if (searchQuery.isEmpty()) return@filter true
            app.label.lowercase().contains(searchQuery) ||
                app.packageName.lowercase().contains(searchQuery)
        }
        tvEmpty.visibility = if (filteredApps.isEmpty()) View.VISIBLE else View.GONE
        tvEmpty.text = if (allApps.isEmpty()) "앱 목록을 불러오는 중..." else "조건에 맞는 앱이 없습니다."
        adapter.notifyDataSetChanged()
    }

    private fun finishWithResult() {
        setResult(if (hasChanges) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishWithResult()
    }

    private inner class AppListAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredApps.size
        override fun getItem(position: Int): AppEntry = filteredApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val d = resources.displayMetrics.density
            val view: View
            val holder: Holder

            if (convertView == null) {
                val row = LinearLayout(this@FirewallActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(Color.WHITE)
                    setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
                }
                val icon = ImageView(this@FirewallActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val textCol = LinearLayout(this@FirewallActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((12 * d).toInt(), 0, (8 * d).toInt(), 0)
                }
                val title = TextView(this@FirewallActivity).apply {
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#212121"))
                }
                val sub = TextView(this@FirewallActivity).apply {
                    textSize = 11f
                    setTextColor(Color.parseColor("#757575"))
                }
                textCol.addView(title)
                textCol.addView(sub)

                val stateLabel = TextView(this@FirewallActivity).apply {
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 0, (6 * d).toInt(), 0)
                }
                val sw = Switch(this@FirewallActivity).apply {
                    isClickable = false
                    isFocusable = false
                }

                row.addView(icon, LinearLayout.LayoutParams((38 * d).toInt(), (38 * d).toInt()))
                row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(stateLabel, LinearLayout.LayoutParams(-2, -2))
                row.addView(sw, LinearLayout.LayoutParams(-2, -2))

                holder = Holder(icon, title, sub, stateLabel, sw)
                row.tag = holder
                view = row
            } else {
                view = convertView
                holder = view.tag as Holder
            }

            val item = getItem(position)
            val fwEnabled = FirewallManager.isEnabled(this@FirewallActivity)
            val mode = FirewallManager.getMode(this@FirewallActivity)
            val selected = FirewallManager.getSelectedApps(this@FirewallActivity).contains(item.packageName)

            holder.title.text = item.label
            holder.sub.text = "${item.packageName} · ${if (item.isSystem) "시스템" else "사용자"}"
            holder.sw.isChecked = selected
            holder.sw.isEnabled = fwEnabled

            if (!fwEnabled) {
                holder.stateLabel.text = "허용"
                holder.stateLabel.setTextColor(Color.parseColor("#9E9E9E"))
            } else if (mode == FirewallManager.Mode.FOREGROUND_ONLY) {
                if (selected) {
                    holder.stateLabel.text = "백그라운드 허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#2E7D32"))
                } else {
                    holder.stateLabel.text = "실행 중만 허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#00695C"))
                }
            } else if (mode == FirewallManager.Mode.BLACKLIST) {
                if (selected) {
                    holder.stateLabel.text = "항상 차단"
                    holder.stateLabel.setTextColor(Color.parseColor("#C62828"))
                } else {
                    holder.stateLabel.text = "허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#2E7D32"))
                }
            } else {
                if (selected) {
                    holder.stateLabel.text = "항상 허용"
                    holder.stateLabel.setTextColor(Color.parseColor("#2E7D32"))
                } else {
                    holder.stateLabel.text = "차단"
                    holder.stateLabel.setTextColor(Color.parseColor("#C62828"))
                }
            }

            val cached = iconCache[item.packageName]
            if (cached != null) {
                holder.icon.setImageDrawable(cached)
            } else {
                holder.icon.setImageResource(android.R.drawable.sym_def_app_icon)
                holder.icon.tag = item.packageName
                lifecycleScope.launch {
                    val dr = try {
                        withContext(Dispatchers.IO) {
                            packageManager.getApplicationIcon(item.packageName)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (dr != null) {
                        iconCache[item.packageName] = dr
                        if (holder.icon.tag == item.packageName && !isFinishing && !isDestroyed) {
                            holder.icon.setImageDrawable(dr)
                        }
                    }
                }
            }

            view.setOnClickListener {
                if (!FirewallManager.isEnabled(this@FirewallActivity)) {
                    Toast.makeText(this@FirewallActivity, "먼저 상단에서 방화벽을 활성화하세요.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val nowSelected = !FirewallManager.getSelectedApps(this@FirewallActivity).contains(item.packageName)
                FirewallManager.setAppSelected(this@FirewallActivity, item.packageName, nowSelected)
                hasChanges = true
                updateControlsState()
                notifyDataSetChanged()
            }

            return view
        }
    }
}
