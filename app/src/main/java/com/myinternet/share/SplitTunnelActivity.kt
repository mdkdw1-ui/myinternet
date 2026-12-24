package com.myinternet.share

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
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

/**
 * v1.31: 앱별 분할 터널링 설정 화면.
 *
 *  - 앱별 우회(제외) 모드: 고른 앱 + 국내 금융 앱(자동)은 VPN 을 타지 않고 직통
 *  - 선택 앱만 터널 모드: 고른 앱만 VPN 을 탄다
 *  - 2dust/v2rayNG 의 PerAppProxy 화면처럼 선택 변경 즉시 저장하고,
 *    화면을 닫으면 MainActivity 가 VPN 을 다시 적용한다.
 */
class SplitTunnelActivity : LifecycleActivity() {

    private enum class FilterTab(val label: String) { ALL("전체"), USER("사용자"), SELECTED("선택"), FINANCE("금융") }

    private class Holder(
        val title: TextView,
        val sub: TextView,
        val badge: TextView,
        val sw: Switch
    )

    private lateinit var swEnable: Switch
    private lateinit var btnModeBypass: Button
    private lateinit var btnModeOnly: Button
    private lateinit var swAutoFinance: Switch
    private lateinit var tvSummary: TextView
    private lateinit var tvFinanceHint: TextView
    private lateinit var tvNotice: TextView
    private lateinit var etSearch: EditText
    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView
    private lateinit var tabButtons: Map<FilterTab, Button>

    private var allApps: List<InstalledAppInfo> = emptyList()
    private var filteredApps: List<InstalledAppInfo> = emptyList()
    private var currentTab = FilterTab.USER
    private var searchQuery = ""
    private var hasChanges = false
    private val financeSet = HashSet<String>()
    private val userAppSet = HashSet<String>()
    private lateinit var adapter: BaseAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupSystemBars()
        buildUI()
        loadApps()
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUI() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG)
        }

        // 다크 글래스 헤더
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.gradient(this@SplitTunnelActivity, UiTheme.glassGradient(), 0f, 1f, 0x26FFFFFF)
            elevation = dp(5).toFloat()
            setPadding(dp(10), dp(10), dp(12), dp(10))
        }
        val btnBack = Button(this).apply {
            text = "← 뒤로"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackground(UiKit.withRipple(this@SplitTunnelActivity, UiKit.rounded(this@SplitTunnelActivity, 12f, 0x26FFFFFF, 1f, 0x40FFFFFF)))
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener { finishWithResult() }
        }
        val titleTv = TextView(this).apply {
            text = "🧩 분할 터널링"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        header.addView(btnBack, LinearLayout.LayoutParams(-2, dp(36)))
        header.addView(titleTv, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val controls = UiKit.card(this, radiusDp = 18f, fill = UiKit.SURFACE)
        controls.setPadding(dp(14), dp(12), dp(14), dp(12))

        swEnable = Switch(this).apply {
            text = "분할 터널링 사용"
            textSize = 14f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = SplitTunnelManager.isEnabled(this@SplitTunnelActivity)
            setOnCheckedChangeListener { _, isChecked ->
                SplitTunnelManager.setEnabled(this@SplitTunnelActivity, isChecked)
                hasChanges = true
                updateControls()
            }
        }
        controls.addView(swEnable)

        // v1.42: 모드별 안내 — 핫스팟 클라이언트 모드에서 우회하면 인터넷이 안 된다는 점을 분명히 알린다.
        tvNotice = UiKit.text(
            this,
            SplitTunnelText.bypassNotice(
                isRemoteClientMode(),
                SplitTunnelManager.isEnabled(this),
                SplitTunnelManager.isOnlyMode(this)
            ),
            11f, UiKit.ACCENT_DARK
        ).apply { setPadding(0, dp(6), 0, 0) }
        controls.addView(tvNotice)

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnModeBypass = UiKit.button(
            this, "앱별 우회(제외)", 0xFFE7EDF4.toInt(), UiKit.ACCENT_DARK,
            heightDp = 40f, sizeSp = 12f
        ).apply {
            setOnClickListener {
                if (!SplitTunnelManager.isOnlyMode(this@SplitTunnelActivity)) return@setOnClickListener
                SplitTunnelManager.setOnlyMode(this@SplitTunnelActivity, false)
                hasChanges = true
                updateControls()
            }
        }
        btnModeOnly = UiKit.button(
            this, "선택 앱만 터널", 0xFFE7EDF4.toInt(), UiKit.ACCENT_DARK,
            heightDp = 40f, sizeSp = 12f
        ).apply {
            setOnClickListener {
                if (SplitTunnelManager.isOnlyMode(this@SplitTunnelActivity)) return@setOnClickListener
                SplitTunnelManager.setOnlyMode(this@SplitTunnelActivity, true)
                hasChanges = true
                updateControls()
            }
        }
        modeRow.addView(btnModeBypass, LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(5) })
        modeRow.addView(btnModeOnly, LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(5) })
        controls.addView(modeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val modeDesc = UiKit.text(
            this,
            "앱별 우회(제외): 고른 앱은 VPN 을 타지 않고 직통으로 나갑니다.\n" +
                "선택 앱만 터널: 고른 앱만 VPN 을 타고 나머지는 직통입니다.",
            11f, UiKit.INK_FAINT
        ).apply { setPadding(0, dp(6), 0, 0) }
        controls.addView(modeDesc)

        swAutoFinance = Switch(this).apply {
            text = "국내 금융·은행 앱 자동 제외"
            textSize = 13f
            setTextColor(UiKit.INK)
            setTypeface(null, Typeface.BOLD)
            isChecked = SplitTunnelManager.isAutoFinance(this@SplitTunnelActivity)
            setOnCheckedChangeListener { _, isChecked ->
                SplitTunnelManager.setAutoFinance(this@SplitTunnelActivity, isChecked)
                // v1.42: 핫스팟 클라이언트 모드에서는 우회된 앱이 인터넷에 못 나간다 — 전환 시 바로 알린다.
                if (isChecked && isRemoteClientMode() && !SplitTunnelManager.isOnlyMode(this@SplitTunnelActivity)) {
                    Toast.makeText(
                        this@SplitTunnelActivity,
                        "핫스팟 클라이언트 모드에서는 우회된 금융 앱이 인터넷에 나가지 못합니다",
                        Toast.LENGTH_LONG
                    ).show()
                }
                hasChanges = true
                updateControls()
                applyFilter()
            }
        }
        controls.addView(swAutoFinance, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        tvFinanceHint = UiKit.text(this, "", 11f, UiKit.INK_DIM).apply {
            setPadding(0, dp(2), 0, 0)
        }
        controls.addView(tvFinanceHint)

        tvSummary = UiKit.text(this, "", 11f, UiKit.ACCENT_DARK, bold = true).apply {
            setPadding(0, dp(8), 0, 0)
        }
        controls.addView(tvSummary)

        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSelectFinance = UiKit.button(
            this, "금융 앱만 선택 해제", 0xFFF1F4F8.toInt(), UiKit.INK_DIM, heightDp = 36f, sizeSp = 11f, bold = false
        ).apply {
            setOnClickListener {
                SplitTunnelManager.setAppsSelected(this@SplitTunnelActivity, financeSet, false)
                hasChanges = true
                updateControls()
                applyFilter()
            }
        }
        val btnClear = UiKit.button(
            this, "선택 모두 해제", 0xFFF1F4F8.toInt(), UiKit.INK_DIM, heightDp = 36f, sizeSp = 11f, bold = false
        ).apply {
            setOnClickListener {
                SplitTunnelManager.setSelectedPackages(this@SplitTunnelActivity, emptySet())
                hasChanges = true
                updateControls()
                applyFilter()
            }
        }
        quickRow.addView(btnSelectFinance, LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) })
        quickRow.addView(btnClear, LinearLayout.LayoutParams(0, dp(36), 1f).apply { leftMargin = dp(4) })
        controls.addView(quickRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        root.addView(controls, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = dp(12); rightMargin = dp(12); topMargin = dp(10)
        })

        // 필터 탭 + 검색
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val map = LinkedHashMap<FilterTab, Button>()
        for (tab in FilterTab.values()) {
            val b = Button(this).apply {
                text = tab.label
                textSize = 11f
                isAllCaps = false
                setTypeface(null, Typeface.BOLD)
                stateListAnimator = null
                minHeight = 0
                minimumHeight = 0
                setOnClickListener {
                    currentTab = tab
                    applyFilter()
                    updateControls()
                }
            }
            map[tab] = b
            tabRow.addView(b, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(2); marginEnd = dp(2) })
        }
        tabButtons = map
        root.addView(tabRow, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = dp(10); rightMargin = dp(10); topMargin = dp(10)
        })

        etSearch = EditText(this).apply {
            hint = "앱 이름 또는 패키지 검색"
            textSize = 12f
            isSingleLine = true
            setTextColor(UiKit.INK)
            setHintTextColor(UiKit.INK_FAINT)
            setBackground(UiKit.rounded(this@SplitTunnelActivity, 12f, UiKit.SURFACE, 1f, UiKit.BORDER))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    applyFilter()
                }
            })
        }
        root.addView(etSearch, LinearLayout.LayoutParams(-1, dp(42)).apply {
            leftMargin = dp(12); rightMargin = dp(12); topMargin = dp(8)
        })

        tvEmpty = UiKit.text(this, "", 12f, UiKit.INK_FAINT).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }

        listView = ListView(this).apply {
            divider = null
            dividerHeight = dp(6)
            clipToPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(16))
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        adapter = object : BaseAdapter() {
            override fun getCount(): Int = filteredApps.size
            override fun getItem(position: Int): Any = filteredApps[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
                buildRow(filteredApps[position])
        }
        listView.adapter = adapter
        root.addView(listView, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(tvEmpty, LinearLayout.LayoutParams(-1, -2))

        setContentView(root)
        updateControls()
    }

    private fun buildRow(app: InstalledAppInfo): View {
        val pkg = app.packageName
        val isFinance = pkg in financeSet
        val selected = pkg in SplitTunnelManager.getSelectedPackages(this)
        val autoFinance = SplitTunnelManager.isAutoFinance(this) && !SplitTunnelManager.isOnlyMode(this) && isFinance
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.rounded(this@SplitTunnelActivity, 14f, UiKit.SURFACE, 1f, UiKit.BORDER)
            elevation = dp(1).toFloat()
            setPadding(dp(12), dp(10), dp(10), dp(10))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(UiKit.text(this, app.label, 13f, UiKit.INK, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (isFinance) {
            topRow.addView(UiKit.chip(this, "금융", UiTheme.VIOLET_FG, UiTheme.VIOLET_BG), LinearLayout.LayoutParams(-2, -2).apply {
                leftMargin = dp(6)
            })
        }
        // 내 앱은 선택 불가
        val switch = Switch(this).apply {
            isChecked = selected
            isEnabled = pkg != packageName
            setOnCheckedChangeListener { _, checked ->
                // v1.42: 분할 터널링 스위치가 꺼져 있으면 앱을 골라도 아무 효과가 없었다 → 앱을 고르면 자동으로 켠다.
                if (checked && !SplitTunnelManager.isEnabled(this@SplitTunnelActivity)) {
                    SplitTunnelManager.setEnabled(this@SplitTunnelActivity, true)
                }
                SplitTunnelManager.setPackageSelected(this@SplitTunnelActivity, pkg, checked)
                hasChanges = true
                updateControls()
                if (currentTab == FilterTab.SELECTED) listView.post { applyFilter() }
            }
        }
        col.addView(topRow)
        col.addView(UiKit.text(this, pkg, 10f, UiKit.INK_FAINT, mono = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        val stateText = when {
            autoFinance -> "자동 제외됨 (국내 금융 앱)"
            selected && SplitTunnelManager.isOnlyMode(this) -> "VPN 터널 사용"
            selected -> "VPN 우회 제외"
            else -> ""
        }
        if (stateText.isNotEmpty()) {
            col.addView(UiKit.text(this, stateText, 10f, UiTheme.ACCENT_DARK, bold = true).apply {
                setPadding(0, dp(2), 0, 0)
            })
        }
        card.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(switch, LinearLayout.LayoutParams(-2, -2))
        return card
    }

    private fun loadApps() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val apps = SplitTunnelManager.installedApps(this@SplitTunnelActivity)
                val finance = FinanceAppCatalog.financePackages(apps)
                val users = HashSet<String>()
                try {
                    for (ai in packageManager.getInstalledApplications(0)) {
                        if ((ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0) users.add(ai.packageName)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
                Triple(apps, finance, users)
            }
            if (isFinishing || isDestroyed) return@launch
            allApps = loaded.first
            financeSet.clear()
            financeSet.addAll(loaded.second)
            userAppSet.clear()
            userAppSet.addAll(loaded.third)
            applyFilter()
            updateControls()
        }
    }

    private fun isUserApp(pkg: String): Boolean {
        if (userAppSet.isEmpty()) {
            return try {
                val ai: ApplicationInfo = packageManager.getApplicationInfo(pkg, 0)
                (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0
            } catch (_: Throwable) {
                true
            }
        }
        return pkg in userAppSet
    }

    private fun applyFilter() {
        val selected = SplitTunnelManager.getSelectedPackages(this)
        val q = searchQuery.lowercase()
        var list = allApps.filter { app ->
            when (currentTab) {
                FilterTab.ALL -> true
                FilterTab.USER -> isUserApp(app.packageName) && app.packageName != packageName
                FilterTab.SELECTED -> app.packageName in selected
                FilterTab.FINANCE -> app.packageName in financeSet
            }
        }
        if (q.isNotEmpty()) {
            list = list.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
        // 선택된 앱을 위로, 그다음 일반 앱 → 시스템 앱, 이름순 (v2rayNG PerAppProxy 정렬 패턴)
        filteredApps = list.sortedWith(
            compareBy<InstalledAppInfo> { if (it.packageName in selected) 0 else 1 }
                .thenBy { if (isUserApp(it.packageName)) 0 else 1 }
                .thenBy { it.label.lowercase() }
        )
        adapter.notifyDataSetChanged()
        tvEmpty.text = when {
            allApps.isEmpty() -> "설치된 앱 목록을 읽는 중…"
            filteredApps.isEmpty() && currentTab == FilterTab.SELECTED -> "선택한 앱이 없습니다. [전체] 탭에서 고르세요."
            filteredApps.isEmpty() -> "조건에 맞는 앱이 없습니다."
            else -> ""
        }
        tvEmpty.visibility = if (filteredApps.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (filteredApps.isEmpty()) View.GONE else View.VISIBLE
    }

    /** v1.42: 지금 핫스팟 클라이언트(원격) 모드로 연결돼 있는지 — 우회의 의미가 달라져 안내가 필요하다. */
    private fun isRemoteClientMode(): Boolean =
        BraveVPNService.running && ClientNetworkPolicy.isRemoteClientMode(BraveVPNService.currentActiveMode)

    private fun updateControls() {
        val enabled = SplitTunnelManager.isEnabled(this)
        val only = SplitTunnelManager.isOnlyMode(this)
        val auto = SplitTunnelManager.isAutoFinance(this)
        val remoteClient = isRemoteClientMode()
        swEnable.isChecked = enabled
        tvNotice.text = SplitTunnelText.bypassNotice(remoteClient, enabled, only)
        tvNotice.setTextColor(
            if (remoteClient && enabled && !only) 0xFFB3261E.toInt() else UiKit.ACCENT_DARK
        )
        swAutoFinance.isChecked = auto
        swAutoFinance.isEnabled = enabled
        swAutoFinance.alpha = if (enabled) 1f else 0.55f
        btnModeBypass.isEnabled = enabled
        btnModeOnly.isEnabled = enabled
        btnModeBypass.alpha = if (enabled) 1f else 0.55f
        btnModeOnly.alpha = if (enabled) 1f else 0.55f
        if (!only) {
            UiKit.paintGradient(btnModeBypass, intArrayOf(UiTheme.NAV_ACTIVE_TOP, UiTheme.NAV_ACTIVE_BOTTOM), 16f)
            btnModeBypass.setTextColor(Color.WHITE)
            UiKit.paint(btnModeOnly, 0xFFE7EDF4.toInt())
            btnModeOnly.setTextColor(UiKit.ACCENT_DARK)
        } else {
            UiKit.paintGradient(btnModeOnly, intArrayOf(UiTheme.NAV_ACTIVE_TOP, UiTheme.NAV_ACTIVE_BOTTOM), 16f)
            btnModeOnly.setTextColor(Color.WHITE)
            UiKit.paint(btnModeBypass, 0xFFE7EDF4.toInt())
            btnModeBypass.setTextColor(UiKit.ACCENT_DARK)
        }
        val selectedCount = SplitTunnelManager.getSelectedPackages(this).size
        tvFinanceHint.text = if (auto) {
            if (only) "선택 앱만 터널 모드에서도 금융 앱(${financeSet.size}개)은 자동으로 빠집니다."
            else "국내 금융 앱 ${financeSet.size}개를 자동으로 VPN 에서 제외합니다(목록의 [금융] 배지)."
        } else {
            "금융 앱 자동 제외가 꺼져 있습니다 — 필요하면 직접 선택하세요."
        }
        tvSummary.text = SplitTunnelManager.summaryText(this).also {
            if (selectedCount == 0 && enabled && only) {
                tvSummary.text = "선택 앱만 터널 모드 · 아직 선택한 앱이 없어 모든 앱이 직통입니다"
            }
        }
        val sel = SplitTunnelManager.getSelectedPackages(this)
        for ((tab, b) in tabButtons) {
            val active = tab == currentTab
            val count = when (tab) {
                FilterTab.ALL -> allApps.size
                FilterTab.USER -> allApps.count { isUserApp(it.packageName) && it.packageName != packageName }
                FilterTab.SELECTED -> sel.size
                FilterTab.FINANCE -> financeSet.size
            }
            b.text = "${tab.label} $count"
            b.setTextColor(if (active) Color.WHITE else UiTheme.CHIP_FG)
            b.setBackground(UiKit.rounded(this, 999f, if (active) UiTheme.NAV_ACTIVE_TOP else UiTheme.CHIP_BG))
        }
    }

    private fun finishWithResult() {
        setResult(if (hasChanges) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishWithResult()
    }
}
