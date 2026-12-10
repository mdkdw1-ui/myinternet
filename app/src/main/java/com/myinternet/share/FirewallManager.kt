package com.myinternet.share

import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService

object FirewallManager {
    private const val PREFS = "firewall_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MODE = "mode"
    private const val KEY_BLOCKED = "blocked_apps"
    private const val KEY_ALLOWED = "allowed_apps"
    private const val KEY_APPLY_WG = "apply_wg"

    @Volatile var version: Long = 0L
        private set

    enum class Mode {
        BLACKLIST, // 기본 허용, 선택한 앱만 차단
        WHITELIST  // 기본 차단, 선택한 앱만 허용
    }

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        version++
    }

    fun isApplyToWireGuard(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_APPLY_WG, true)

    fun setApplyToWireGuard(ctx: Context, apply: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_APPLY_WG, apply).apply()
    }

    fun getMode(ctx: Context): Mode {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, Mode.BLACKLIST.name)
        return if (raw == Mode.WHITELIST.name) Mode.WHITELIST else Mode.BLACKLIST
    }

    fun setMode(ctx: Context, mode: Mode) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.name).apply()
        version++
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

    fun getSelectedApps(ctx: Context): Set<String> =
        if (getMode(ctx) == Mode.BLACKLIST) getBlockedApps(ctx) else getAllowedApps(ctx)

    fun setAppSelected(ctx: Context, packageName: String, selected: Boolean) {
        if (packageName == ctx.packageName) return
        val mode = getMode(ctx)
        val key = if (mode == Mode.BLACKLIST) KEY_BLOCKED else KEY_ALLOWED
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
        if (selected) updated.add(packageName) else updated.remove(packageName)
        prefs.edit().putStringSet(key, updated).apply()
        version++
    }

    fun setAppsSelected(ctx: Context, packages: Collection<String>, selected: Boolean) {
        val mode = getMode(ctx)
        val key = if (mode == Mode.BLACKLIST) KEY_BLOCKED else KEY_ALLOWED
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
        for (pkg in packages) {
            if (pkg == ctx.packageName) continue
            if (selected) updated.add(pkg) else updated.remove(pkg)
        }
        prefs.edit().putStringSet(key, updated).apply()
        version++
    }

    fun clearCurrentModeApps(ctx: Context) {
        val key = if (getMode(ctx) == Mode.BLACKLIST) KEY_BLOCKED else KEY_ALLOWED
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(key, emptySet()).apply()
        version++
    }

    fun isAppBlocked(ctx: Context, packageName: String): Boolean {
        if (!isEnabled(ctx)) return false
        if (packageName == ctx.packageName) return false
        return when (getMode(ctx)) {
            Mode.BLACKLIST -> getBlockedApps(ctx).contains(packageName)
            Mode.WHITELIST -> !getAllowedApps(ctx).contains(packageName)
        }
    }

    fun isUidBlocked(ctx: Context, uid: Int): Boolean {
        if (!isEnabled(ctx)) return false
        if (uid <= 0 || uid == android.os.Process.myUid()) return false
        val pkgs = try {
            ctx.packageManager.getPackagesForUid(uid)
        } catch (_: Throwable) {
            null
        }
        if (pkgs.isNullOrEmpty()) return false
        return when (getMode(ctx)) {
            Mode.BLACKLIST -> {
                val blocked = getBlockedApps(ctx)
                pkgs.any { blocked.contains(it) }
            }
            Mode.WHITELIST -> {
                val allowed = getAllowedApps(ctx)
                pkgs.none { allowed.contains(it) }
            }
        }
    }

    fun summaryText(ctx: Context): String {
        if (!isEnabled(ctx)) return "방화벽 꺼짐 · 모든 앱 허용"
        return when (getMode(ctx)) {
            Mode.BLACKLIST -> "차단 모드 · ${getBlockedApps(ctx).size}개 앱 차단"
            Mode.WHITELIST -> "허용 모드 · ${getAllowedApps(ctx).size}개 앱만 허용"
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
     * Android VpnService.Builder에 방화벽 정책 적용.
     * 주의: addAllowedApplication과 addDisallowedApplication은 같은 Builder에 혼용할 수 없습니다.
     */
    fun applyToVpnBuilder(ctx: Context, builder: VpnService.Builder) {
        if (!isEnabled(ctx)) {
            builder.addDisallowedApplication(ctx.packageName)
            AppLog.i("fw", "방화벽 비활성: 전체 앱 VPN 허용(본 앱 제외)")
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
                AppLog.i("fw", "방화벽[차단 모드] 적용: $count 개 앱 차단")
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
                    AppLog.i("fw", "방화벽[허용 모드] 적용: 허용 앱 0개 → 전체 차단")
                } else {
                    AppLog.i("fw", "방화벽[허용 모드] 적용: $count 개 앱만 허용")
                }
            }
        }
    }

    /**
     * WireGuard [Interface] 설정에 ExcludedApplications / IncludedApplications 주입.
     * 주의: ServerService가 동일 프로세스(ctx.packageName)에서 동작하므로 본 앱은 항상 WireGuard를 사용하도록 유지합니다.
     */
    fun applyToWireGuardConfig(ctx: Context, rawConf: String): String {
        if (!isEnabled(ctx) || !isApplyToWireGuard(ctx)) return rawConf

        val lines = rawConf.lines()
        val out = StringBuilder()
        var inInterface = false
        var injected = false

        val ruleLine: String? = when (getMode(ctx)) {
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
