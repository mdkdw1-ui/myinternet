package com.myinternet.share

import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Process
import java.util.concurrent.ConcurrentHashMap

object FirewallManager {
    private const val PREFS = "firewall_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MODE = "mode"
    private const val KEY_BLOCKED = "blocked_apps"
    private const val KEY_ALLOWED = "allowed_apps"
    private const val KEY_BG_EXEMPT = "bg_exempt_apps"
    private const val KEY_APPLY_WG = "apply_wg"

    @Volatile var version: Long = 0L
        private set

    enum class Mode {
        FOREGROUND_ONLY, // 실행 중(화면 ON + 포그라운드 앱)만 허용, 백그라운드·화면 OFF 시 차단
        BLACKLIST,       // 선택 앱 항상 차단
        WHITELIST        // 선택 앱만 항상 허용
    }

    private class RuleSnapshot(
        val version: Long,
        val enabled: Boolean,
        val mode: Mode,
        val blockedPkgs: Set<String>,
        val allowedPkgs: Set<String>,
        val exemptPkgs: Set<String>
    )

    @Volatile private var cachedSnapshot: RuleSnapshot? = null
    private val uidMatchCache = ConcurrentHashMap<Int, Boolean>()

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        invalidateCache()
    }

    fun isApplyToWireGuard(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_APPLY_WG, true)

    fun setApplyToWireGuard(ctx: Context, apply: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_APPLY_WG, apply).apply()
    }

    fun getMode(ctx: Context): Mode {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, Mode.FOREGROUND_ONLY.name)
        return when (raw) {
            Mode.BLACKLIST.name -> Mode.BLACKLIST
            Mode.WHITELIST.name -> Mode.WHITELIST
            else -> Mode.FOREGROUND_ONLY
        }
    }

    fun setMode(ctx: Context, mode: Mode) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.name).apply()
        invalidateCache()
    }

    fun getBlockedApps(ctx: Context): Set<String> {
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_BLOCKED, emptySet()) ?: emptySet()
        return HashSet(set)
    }

    fun getAllowedApps(ctx: Context): Set<String> {
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_ALLOWED, emptySet()) ?: emptySet()
        return HashSet(set)
    }

    fun getBgExemptApps(ctx: Context): Set<String> {
        val set = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_BG_EXEMPT, emptySet()) ?: emptySet()
        return HashSet(set)
    }

    private fun keyForMode(mode: Mode): String = when (mode) {
        Mode.FOREGROUND_ONLY -> KEY_BG_EXEMPT
        Mode.BLACKLIST -> KEY_BLOCKED
        Mode.WHITELIST -> KEY_ALLOWED
    }

    fun getSelectedApps(ctx: Context): Set<String> = when (getMode(ctx)) {
        Mode.FOREGROUND_ONLY -> getBgExemptApps(ctx)
        Mode.BLACKLIST -> getBlockedApps(ctx)
        Mode.WHITELIST -> getAllowedApps(ctx)
    }

    fun setAppSelected(ctx: Context, packageName: String, selected: Boolean) {
        if (packageName == ctx.packageName) return
        val key = keyForMode(getMode(ctx))
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
        if (selected) updated.add(packageName) else updated.remove(packageName)
        prefs.edit().putStringSet(key, updated).apply()
        invalidateCache()
    }

    fun setAppsSelected(ctx: Context, packages: Collection<String>, selected: Boolean) {
        val key = keyForMode(getMode(ctx))
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
        for (pkg in packages) {
            if (pkg == ctx.packageName) continue
            if (selected) updated.add(pkg) else updated.remove(pkg)
        }
        prefs.edit().putStringSet(key, updated).apply()
        invalidateCache()
    }

    fun clearCurrentModeApps(ctx: Context) {
        val key = keyForMode(getMode(ctx))
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(key, emptySet()).apply()
        invalidateCache()
    }

    private fun invalidateCache() {
        version++
        uidMatchCache.clear()
        cachedSnapshot = null
    }

    private fun getSnapshot(ctx: Context): RuleSnapshot {
        val ver = version
        val existing = cachedSnapshot
        if (existing != null && existing.version == ver) return existing
        val snap = RuleSnapshot(
            version = ver,
            enabled = isEnabled(ctx),
            mode = getMode(ctx),
            blockedPkgs = getBlockedApps(ctx),
            allowedPkgs = getAllowedApps(ctx),
            exemptPkgs = getBgExemptApps(ctx)
        )
        cachedSnapshot = snap
        uidMatchCache.clear()
        return snap
    }

    fun isUidBlockedDynamic(ctx: Context, uid: Int): Boolean {
        if (uid <= 0 || uid == Process.myUid()) return false
        val snap = getSnapshot(ctx)
        if (!snap.enabled) return false

        return when (snap.mode) {
            Mode.BLACKLIST -> {
                uidMatchCache.getOrPut(uid) {
                    val pkgs = try { ctx.packageManager.getPackagesForUid(uid) } catch (_: Throwable) { null }
                    !pkgs.isNullOrEmpty() && pkgs.any { snap.blockedPkgs.contains(it) }
                }
            }
            Mode.WHITELIST -> {
                uidMatchCache.getOrPut(uid) {
                    val pkgs = try { ctx.packageManager.getPackagesForUid(uid) } catch (_: Throwable) { null }
                    pkgs.isNullOrEmpty() || pkgs.none { snap.allowedPkgs.contains(it) }
                }
            }
            Mode.FOREGROUND_ONLY -> {
                if (uid < Process.FIRST_APPLICATION_UID) return false
                val isExempt = uidMatchCache.getOrPut(uid) {
                    val pkgs = try { ctx.packageManager.getPackagesForUid(uid) } catch (_: Throwable) { null }
                    !pkgs.isNullOrEmpty() && pkgs.any { snap.exemptPkgs.contains(it) }
                }
                if (isExempt) return false
                !ForegroundAppTracker.isUidAllowedNow(ctx, uid)
            }
        }
    }

    fun summaryText(ctx: Context): String {
        if (!isEnabled(ctx)) return "방화벽 꺼짐 · 모든 앱 허용"
        return when (getMode(ctx)) {
            Mode.FOREGROUND_ONLY -> {
                val perm = if (ForegroundAppTracker.hasUsageAccess(ctx)) "" else " · 사용정보 권한 필요"
                "백그라운드 차단 (실행 중만 허용) · 예외 ${getBgExemptApps(ctx).size}개$perm"
            }
            Mode.BLACKLIST -> "항상 차단 모드 · ${getBlockedApps(ctx).size}개 앱 차단"
            Mode.WHITELIST -> "항상 허용 모드 · ${getAllowedApps(ctx).size}개 앱만 허용"
        }
    }

    private fun isPackageInstalled(ctx: Context, pkg: String): Boolean {
        return try {
            ctx.packageManager.getApplicationInfo(pkg, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 정적 VpnService.Builder 방화벽 정책 적용 (핫스팟 클라이언트 모드에서 BLACKLIST/WHITELIST 용도).
     */
    fun applyToVpnBuilder(ctx: Context, builder: VpnService.Builder) {
        if (!isEnabled(ctx) || getMode(ctx) == Mode.FOREGROUND_ONLY) {
            builder.addDisallowedApplication(ctx.packageName)
            return
        }

        when (getMode(ctx)) {
            Mode.BLACKLIST -> {
                builder.addDisallowedApplication(ctx.packageName)
                var count = 0
                for (pkg in getBlockedApps(ctx)) {
                    if (pkg == ctx.packageName) continue
                    try {
                        builder.addDisallowedApplication(pkg)
                        count++
                    } catch (_: PackageManager.NameNotFoundException) {
                    } catch (t: Throwable) {
                        AppLog.e("fw", "차단 앱 추가 실패: $pkg", t)
                    }
                }
                AppLog.i("fw", "방화벽[항상 차단] 적용: $count 개 앱 차단")
            }

            Mode.WHITELIST -> {
                val allowed = getAllowedApps(ctx).filter { it != ctx.packageName }
                var count = 0
                for (pkg in allowed) {
                    try {
                        builder.addAllowedApplication(pkg)
                        count++
                    } catch (_: PackageManager.NameNotFoundException) {
                    } catch (t: Throwable) {
                        AppLog.e("fw", "허용 앱 추가 실패: $pkg", t)
                    }
                }
                if (count == 0) {
                    try {
                        builder.addDisallowedApplication(ctx.packageName)
                        val installed = ctx.packageManager.getInstalledApplications(0)
                        for (app in installed) {
                            if (app.packageName == ctx.packageName) continue
                            try {
                                builder.addDisallowedApplication(app.packageName)
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                    AppLog.i("fw", "방화벽[항상 허용] 적용: 허용 앱 0개 → 전체 차단")
                } else {
                    AppLog.i("fw", "방화벽[항상 허용] 적용: $count 개 앱만 허용")
                }
            }

            Mode.FOREGROUND_ONLY -> {
                builder.addDisallowedApplication(ctx.packageName)
            }
        }
    }

    /**
     * WireGuard [Interface] 설정에 ExcludedApplications / IncludedApplications 주입.
     */
    fun applyToWireGuardConfig(ctx: Context, rawConf: String): String {
        if (!isEnabled(ctx) || !isApplyToWireGuard(ctx)) return rawConf
        val mode = getMode(ctx)
        if (mode == Mode.FOREGROUND_ONLY) return rawConf

        val lines = rawConf.lines()
        val out = StringBuilder()
        var inInterface = false
        var injected = false

        val ruleLine: String? = when (mode) {
            Mode.BLACKLIST -> {
                val blocked = getBlockedApps(ctx)
                    .filter { it != ctx.packageName && isPackageInstalled(ctx, it) }
                if (blocked.isEmpty()) null
                else "ExcludedApplications = ${blocked.joinToString(", ")}"
            }
            Mode.WHITELIST -> {
                val allowed = (getAllowedApps(ctx).filter { isPackageInstalled(ctx, it) } + ctx.packageName)
                    .distinct()
                "IncludedApplications = ${allowed.joinToString(", ")}"
            }
            Mode.FOREGROUND_ONLY -> null
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (inInterface && !injected && ruleLine != null) {
                    out.append(ruleLine).append('\n')
                    injected = true
                }
                inInterface = trimmed.equals("[Interface]", ignoreCase = true)
                out.append(line).append('\n')
                continue
            }
            if (inInterface) {
                val lower = trimmed.lowercase()
                if (lower.startsWith("excludedapplications") || lower.startsWith("includedapplications")) {
                    continue
                }
            }
            out.append(line).append('\n')
        }
        if (inInterface && !injected && ruleLine != null) {
            out.append(ruleLine).append('\n')
        }
        return out.toString()
    }
}
