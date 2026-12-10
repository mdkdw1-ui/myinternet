package com.myinternet.share

import android.app.Activity
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import java.util.concurrent.ConcurrentHashMap

object ForegroundAppTracker {
    @Volatile var isScreenActive: Boolean = true
        private set
    @Volatile var currentForegroundPkg: String? = null
        private set
    @Volatile var currentForegroundUid: Int = -1
        private set
    @Volatile private var hasUsageAccessCached: Boolean = false
    @Volatile private var lastPollAt: Long = 0L
    @Volatile private var lastEventTs: Long = 0L
    @Volatile private var receiverRegistered = false

    private val pkgUidCache = ConcurrentHashMap<String, Int>()
    private val pollLock = Any()

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            refreshScreenState(context)
        }
    }

    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        refreshScreenState(appCtx)
        hasUsageAccessCached = hasUsageAccess(appCtx)
        if (!receiverRegistered) {
            synchronized(this) {
                if (!receiverRegistered) {
                    val filter = IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_USER_PRESENT)
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            appCtx.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                        } else {
                            appCtx.registerReceiver(screenReceiver, filter)
                        }
                        receiverRegistered = true
                    } catch (_: Throwable) {}
                }
            }
        }
        lastEventTs = 0L
        lastPollAt = 0L
        tick(appCtx, force = true)
    }

    fun stop(ctx: Context) {
        if (receiverRegistered) {
            synchronized(this) {
                if (receiverRegistered) {
                    try {
                        ctx.applicationContext.unregisterReceiver(screenReceiver)
                    } catch (_: Throwable) {}
                    receiverRegistered = false
                }
            }
        }
    }

    fun refreshScreenState(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            isScreenActive = pm.isInteractive && !km.isKeyguardLocked
        } catch (_: Throwable) {}
    }

    fun hasUsageAccess(ctx: Context): Boolean {
        return try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    ctx.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    ctx.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    fun openUsageAccessSettings(activity: Activity) {
        try {
            val i = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                data = Uri.parse("package:" + activity.packageName)
            }
            activity.startActivity(i)
        } catch (_: Throwable) {
            try {
                activity.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Throwable) {}
        }
    }

    fun isBatteryOptimizationIgnored(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (_: Throwable) {
            true
        }
    }

    fun openBatteryOptimizationSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:" + activity.packageName)
            }
            activity.startActivity(i)
        } catch (_: Throwable) {
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {}
        }
    }

    fun tick(ctx: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPollAt < 250L) return
        synchronized(pollLock) {
            val nowLocked = System.currentTimeMillis()
            if (!force && nowLocked - lastPollAt < 250L) return
            lastPollAt = nowLocked

            refreshScreenState(ctx)
            val granted = hasUsageAccess(ctx)
            hasUsageAccessCached = granted
            if (!granted || !isScreenActive) return

            try {
                val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
                val begin = if (lastEventTs > 0L) {
                    (lastEventTs - 2000L).coerceAtLeast(nowLocked - 600_000L)
                } else {
                    nowLocked - 600_000L
                }
                val events = usm.queryEvents(begin, nowLocked)
                val ev = UsageEvents.Event()
                var latestPkg: String? = null
                var latestTs = lastEventTs

                while (events.hasNextEvent()) {
                    events.getNextEvent(ev)
                    val isFg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                    } else {
                        @Suppress("DEPRECATION")
                        ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                    }
                    if (isFg && ev.timeStamp >= latestTs) {
                        val pkg = ev.packageName ?: continue
                        if (pkg == "com.android.systemui") continue
                        latestPkg = pkg
                        latestTs = ev.timeStamp
                    }
                }

                if (latestPkg == null && currentForegroundPkg == null) {
                    val stats = usm.queryUsageStats(
                        UsageStatsManager.INTERVAL_DAILY,
                        nowLocked - 86_400_000L,
                        nowLocked
                    )
                    val recent = stats
                        ?.filter { it.packageName != null && it.packageName != "com.android.systemui" }
                        ?.maxByOrNull { it.lastTimeUsed }
                    if (recent != null && recent.lastTimeUsed > 0L) {
                        latestPkg = recent.packageName
                        latestTs = recent.lastTimeUsed
                    }
                }

                if (latestPkg != null) {
                    lastEventTs = latestTs
                    if (latestPkg != currentForegroundPkg) {
                        currentForegroundPkg = latestPkg
                        currentForegroundUid = resolvePkgUid(ctx, latestPkg)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun resolvePkgUid(ctx: Context, pkg: String): Int {
        pkgUidCache[pkg]?.let { return it }
        return try {
            val uid = ctx.packageManager.getApplicationInfo(pkg, 0).uid
            if (uid > 0) pkgUidCache[pkg] = uid
            uid
        } catch (_: Throwable) {
            -1
        }
    }

    fun isUidAllowedNow(ctx: Context, uid: Int): Boolean {
        tick(ctx)
        if (!isScreenActive) return false
        if (!hasUsageAccessCached) return true
        val fgUid = currentForegroundUid
        if (fgUid <= 0) return true
        return uid == fgUid
    }
}
