package com.myinternet.share

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import java.util.concurrent.ConcurrentHashMap

/**
 * v1.31: 앱별 분할 터널링 설정 저장 + VpnService.Builder / WireGuard 적용.
 *
 * 정책 계산은 [AppRoutingPolicy] (순수 Kotlin), 여기서는 SharedPreferences(\"split_tunnel\") 입출력과
 * PackageManager 조회, VpnService.Builder 호출만 한다.
 */
object SplitTunnelManager {
    private const val PREFS = "split_tunnel"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ONLY = "only_mode"
    private const val KEY_PACKAGES = "selected_packages"
    private const val KEY_AUTO_FINANCE = "auto_finance"

    @Volatile var version: Long = 0L
        private set

    private var cachedApps: List<InstalledAppInfo>? = null
    private val financeCountCache = ConcurrentHashMap<String, Int>()

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        invalidate()
    }

    fun isOnlyMode(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ONLY, false)

    fun setOnlyMode(ctx: Context, only: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ONLY, only)
            .putString("mode", if (only) SplitTunnelMode.ONLY.prefValue else SplitTunnelMode.BYPASS.prefValue)
            .apply()
        invalidate()
    }

    fun mode(ctx: Context): SplitTunnelMode =
        SplitTunnelMode.fromPref(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("mode", "bypass"))

    fun setMode(ctx: Context, mode: SplitTunnelMode) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("mode", mode.prefValue)
            .putBoolean(KEY_ONLY, mode == SplitTunnelMode.ONLY)
            .apply()
        invalidate()
    }

    /** 기본값 true — 국내 은행·카드·증권·보험·간편결제 앱은 자동으로 VPN 에서 뺀다. */
    fun isAutoFinance(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_FINANCE, true)

    fun setAutoFinance(ctx: Context, auto: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_FINANCE, auto).apply()
        invalidate()
    }

    fun getSelectedPackages(ctx: Context): Set<String> {
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_PACKAGES, emptySet()) ?: emptySet()
        return HashSet(set)
    }

    fun setSelectedPackages(ctx: Context, packages: Set<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_PACKAGES, HashSet(packages)).apply()
        invalidate()
    }

    fun setPackageSelected(ctx: Context, packageName: String, selected: Boolean) {
        if (packageName == ctx.packageName) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(KEY_PACKAGES, emptySet()) ?: emptySet())
        if (selected) updated.add(packageName) else updated.remove(packageName)
        prefs.edit().putStringSet(KEY_PACKAGES, updated).apply()
        invalidate()
    }

    fun setAppsSelected(ctx: Context, packages: Collection<String>, selected: Boolean) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(KEY_PACKAGES, emptySet()) ?: emptySet())
        for (p in packages) {
            if (p == ctx.packageName) continue
            if (selected) updated.add(p) else updated.remove(p)
        }
        prefs.edit().putStringSet(KEY_PACKAGES, updated).apply()
        invalidate()
    }

    fun invalidate() {
        version++
        financeCountCache.clear()
    }

    /** 설치된 앱 목록 캐시를 버리고 백그라운드로 다시 읽는다(앱 설치/삭제 후 등). */
    fun refreshInstalledApps(ctx: Context) {
        cachedApps = null
        financeCountCache.clear()
        prefetchInstalledAppsAsync(ctx)
    }

    /** 설치된 앱 목록(라벨 포함). 한 번 읽고 캐시, invalidate() 시 다시 읽는다. */
    fun installedApps(ctx: Context): List<InstalledAppInfo> {
        cachedApps?.let { return it }
        val list = ArrayList<InstalledAppInfo>()
        try {
            val pm = ctx.packageManager
            val apps = pm.getInstalledApplications(0)
            for (app in apps) {
                val label = try { pm.getApplicationLabel(app).toString() } catch (_: Throwable) { app.packageName }
                list += InstalledAppInfo(app.packageName, label)
            }
        } catch (_: Throwable) {
        }
        val sorted = list.sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
        cachedApps = sorted
        return sorted
    }

    @Suppress("UNUSED_PARAMETER")
    fun financeCount(ctx: Context): Int {
        // 캐시된 앱 목록만 사용한다(UI 스레드에서 PackageManager 전수 조회 금지).
        return try {
            val apps = cachedApps ?: return 0
            FinanceAppCatalog.financePackages(apps).size
        } catch (_: Throwable) {
            0
        }
    }

    /** 앱 목록을 백그라운드에서 미리 캐시한다(설치 앱 목록 조회로 UI 가 멈추지 않게). */
    fun prefetchInstalledAppsAsync(ctx: Context) {
        if (cachedApps != null) return
        Thread {
            try {
                installedApps(ctx.applicationContext)
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; name = "split-prefetch" }.start()
    }

    fun buildPlan(ctx: Context, localOrBridge: Boolean): AppRoutingPlan {
        val fwEnabled = FirewallManager.isEnabled(ctx)
        val fwWhitelist = fwEnabled && FirewallManager.getMode(ctx) == FirewallManager.Mode.WHITELIST
        return AppRoutingPolicy.plan(
            ownPackage = ctx.packageName,
            installed = installedApps(ctx),
            localOrBridge = localOrBridge,
            firewallEnabled = fwEnabled,
            firewallWhitelist = fwWhitelist,
            firewallBlocked = if (fwEnabled) FirewallManager.getBlockedApps(ctx) else emptySet(),
            firewallAllowed = if (fwWhitelist) FirewallManager.getAllowedApps(ctx) else emptySet(),
            splitEnabled = isEnabled(ctx),
            splitOnly = isOnlyMode(ctx),
            splitSelected = getSelectedPackages(ctx),
            autoFinance = isAutoFinance(ctx)
        )
    }

    /**
     * VpnService.Builder 에 방화벽 + 분할 터널 정책을 함께 적용한다.
     * @return 실제 적용된 계획(로그·요약용)
     */
    fun applyToVpnBuilder(ctx: Context, builder: VpnService.Builder, localOrBridge: Boolean): AppRoutingPlan {
        val plan = buildPlan(ctx, localOrBridge)

        var allowedCount = 0
        var disallowedCount = 0
        if (plan.useAllowed) {
            for (pkg in plan.allowed) {
                try {
                    builder.addAllowedApplication(pkg)
                    allowedCount++
                } catch (_: PackageManager.NameNotFoundException) {
                    // 이미 삭제된 앱 — 무시
                } catch (t: Throwable) {
                    AppLog.e("split", "허용 앱 추가 실패: $pkg", t)
                }
            }
            if (allowedCount == 0) {
                // 허용 목록이 모두 사라졌으면 자기 앱만 빼고 전부 막는다(트래픽 누수 방지).
                try { builder.addDisallowedApplication(ctx.packageName) } catch (_: Throwable) {}
                AppLog.i("split", "분할 터널[선택 앱만]: 유효한 허용 앱 0개")
            } else {
                AppLog.i("split", "분할 터널[선택 앱만]: ${plan.allowed.size}개 중 $allowedCount 개 앱만 터널")
            }
        } else {
            for (pkg in plan.disallowed) {
                try {
                    builder.addDisallowedApplication(pkg)
                    disallowedCount++
                } catch (_: PackageManager.NameNotFoundException) {
                    // 이미 삭제된 앱 — 무시 (자기 앱은 항상 존재)
                    if (pkg == ctx.packageName) AppLog.e("split", "자기 앱 제외 실패: $pkg")
                } catch (t: Throwable) {
                    AppLog.e("split", "제외 앱 추가 실패: $pkg", t)
                }
            }
            AppLog.i(
                "split",
                "분할 터널[우회 제외]: 제외 $disallowedCount 개 (분할=${plan.splitActive}, 금융자동=${isAutoFinance(ctx)}, 자기앱포함=true)"
            )
        }
        return plan
    }

    /** WireGuard 설정에 방화벽 + 분할 터널을 함께 합친다. */
    fun applyToWireGuardConfig(ctx: Context, rawConf: String): String {
        val fwConf = FirewallManager.applyToWireGuardConfig(ctx, rawConf)
        if (!isEnabled(ctx)) return fwConf
        val installed = installedApps(ctx)
        val installedSet = installed.map { it.packageName }.toSet()
        val selected = getSelectedPackages(ctx).filter { it in installedSet && it != ctx.packageName }.toSet()
        val autoFinance = isAutoFinance(ctx)
        val finance = if (autoFinance) FinanceAppCatalog.financePackages(installed) else emptySet()
        return if (isOnlyMode(ctx)) {
            val incl = LinkedHashSet(selected)
            if (autoFinance) incl.removeAll(finance)
            if (incl.isEmpty()) fwConf
            else WireGuardRouting.merge(fwConf, emptySet(), incl, ctx.packageName)
        } else {
            val excl = LinkedHashSet(selected)
            excl += finance
            excl.remove(ctx.packageName)
            if (excl.isEmpty()) fwConf
            else WireGuardRouting.merge(fwConf, excl, emptySet(), ctx.packageName)
        }
    }

    fun summaryText(ctx: Context): String =
        SplitTunnelText.summary(
            enabled = isEnabled(ctx),
            only = isOnlyMode(ctx),
            selectedCount = getSelectedPackages(ctx).size,
            autoFinance = isAutoFinance(ctx),
            financeCount = financeCount(ctx)
        )

    /** 앱 라벨 조회(목록 UI 용). */
    fun labelOf(ctx: Context, pkg: String): String {
        return try {
            val ai: ApplicationInfo = ctx.packageManager.getApplicationInfo(pkg, 0)
            ctx.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            pkg
        }
    }
}
