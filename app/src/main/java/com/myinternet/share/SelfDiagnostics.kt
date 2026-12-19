package com.myinternet.share

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 원터치 자가 진단·복구. (v1.23)
 *
 * 화면 [진단] 버튼 → 이 객체가 지금 상태를 항목별로 확인하고(코어·SOCKS 포트·UDP·터널·절전),
 * 문제가 있으면 [autoFix] 로 실제 조치(프로필 정리, 코어 재시작, 터널 재부착)를 한다.
 *
 * 무거운 확인(소켓 접속)은 호출한 쪽의 작업 스레드에서 실행된다. 메인 스레드에서 부르지 말 것.
 */
object SelfDiagnostics {

    /** 진단에 걸리는 최대 시간은 대략 1.5초(포트 400ms + UDP 1.2초) 수준으로 묶는다. */
    fun run(ctx: Context): List<DiagCheck> {
        val checks = ArrayList<DiagCheck>(10)

        // 1) 프로필
        val profiles = EmbeddedXrayManager.getProfiles(ctx)
        val active = EmbeddedXrayManager.getActiveProfile(ctx)
        val sanitized = EmbeddedXrayManager.pendingCleanup(ctx)
        when {
            profiles.isEmpty() -> checks.add(
                DiagCheck(
                    "profile", "우회 프로필", CheckState.SKIP,
                    "저장된 링크가 없습니다 — [링크 붙여넣기]로 추가하세요"
                )
            )
            active == null -> checks.add(
                DiagCheck(
                    "profile", "우회 프로필", CheckState.WARN,
                    "${profiles.size}개 저장됨 · 활성 프로필을 고를 수 없음", FixAction.REPAIR_PROFILES
                )
            )
            else -> {
                val configError = try {
                    EmbeddedXrayManager.buildXrayConfigJson(
                        active.uri, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, null,
                        DohSettings.xrayServers(ctx)
                    )
                    ""
                } catch (t: Throwable) {
                    t.message ?: t.javaClass.simpleName
                }
                checks.add(
                    if (configError.isEmpty()) {
                        DiagCheck(
                            "profile", "우회 프로필", CheckState.OK,
                            "${active.name} · ${active.summary.ifEmpty { active.protocol }}"
                        )
                    } else {
                        DiagCheck(
                            "profile", "우회 프로필", CheckState.FAIL,
                            "${active.name} 설정을 만들 수 없습니다: $configError", FixAction.REPAIR_PROFILES
                        )
                    }
                )
            }
        }

        // 2) 프로필 목록 정리 상태
        checks.add(
            if (sanitized.changed) {
                DiagCheck(
                    "profile-clean", "프로필 목록 정리", CheckState.WARN,
                    "중복 ${sanitized.duplicateCount}건 · 깨진 항목 ${sanitized.dropped.size}건을 정리할 수 있습니다",
                    FixAction.REPAIR_PROFILES
                )
            } else {
                DiagCheck("profile-clean", "프로필 목록 정리", CheckState.OK, "${sanitized.kept.size}개 정상")
            }
        )

        // 3) 내장 코어
        val coreAlive = XrayService.isCoreAlive()
        val coreBusy = XrayService.starting || XrayService.transitioning
        val socksOpen = isPortOpen(EmbeddedXrayManager.DEFAULT_SOCKS_HOST, EmbeddedXrayManager.DEFAULT_SOCKS_PORT, 400)
        checks.add(
            when {
                coreAlive -> DiagCheck("core", "내장 코어", CheckState.OK, "${XrayService.activeProfileName} 실행 중")
                coreBusy -> DiagCheck(
                    "core", "내장 코어", CheckState.WARN,
                    "시작·전환 중입니다(잠시 후 다시 진단)", FixAction.NONE
                )
                XrayService.lastError.isNotEmpty() -> DiagCheck(
                    "core", "내장 코어", CheckState.FAIL,
                    XrayService.lastError.take(140), FixAction.RESTART_CORE
                )
                active != null -> DiagCheck(
                    "core", "내장 코어", CheckState.FAIL,
                    "꺼져 있습니다", FixAction.START_CORE
                )
                else -> DiagCheck("core", "내장 코어", CheckState.SKIP, "프로필이 없어 확인하지 않았습니다")
            }
        )

        // 4) 로컬 SOCKS5 포트 (코어가 살아 있으면 반드시 열려 있어야 한다)
        if (coreAlive) {
            checks.add(
                if (socksOpen) {
                    DiagCheck(
                        "socks", "로컬 SOCKS5", CheckState.OK,
                        "${EmbeddedXrayManager.DEFAULT_SOCKS_HOST}:${EmbeddedXrayManager.DEFAULT_SOCKS_PORT} 열림"
                    )
                } else {
                    DiagCheck(
                        "socks", "로컬 SOCKS5", CheckState.FAIL,
                        "포트 응답 없음 — 코어가 멈춘 상태입니다", FixAction.RESTART_CORE
                    )
                }
            )
            // 5) UDP(QUIC·DNS) 릴레이
            val udpOk = LatencyProbe.udpAssociate(
                EmbeddedXrayManager.DEFAULT_SOCKS_HOST,
                EmbeddedXrayManager.DEFAULT_SOCKS_PORT,
                1200
            )
            checks.add(
                if (udpOk) {
                    DiagCheck("udp", "UDP 릴레이", CheckState.OK, "UDP ASSOCIATE 응답 정상")
                } else {
                    DiagCheck(
                        "udp", "UDP 릴레이", CheckState.WARN,
                        "UDP 응답 없음 — 게임·영상통화가 막힐 수 있습니다", FixAction.RESTART_CORE
                    )
                }
            )
        }

        // 6) 터널(hev) 상태
        val tunnelOn = BraveVPNService.running
        checks.add(
            when {
                tunnelOn && BraveVPNService.directLocalActive ->
                    DiagCheck("tunnel", "VPN 터널", CheckState.OK, "이 폰 보호 VPN · 내장 우회 직결")
                tunnelOn -> DiagCheck(
                    "tunnel", "VPN 터널", CheckState.OK,
                    "${BraveVPNService.currentActiveMode.uppercase()} 모드 · 상대 ${BraveVPNService.activeHostText}"
                )
                else -> DiagCheck("tunnel", "VPN 터널", CheckState.SKIP, "꺼져 있습니다")
            }
        )

        // 7) 터널 통계(hev 스레드가 살아 있는지)
        checks.add(
            DiagCheck(
                "split", "분할 터널링",
                if (SplitTunnelManager.isEnabled(ctx)) CheckState.OK else CheckState.SKIP,
                SplitTunnelManager.summaryText(ctx)
            )
        )
        checks.add(
            DiagCheck(
                "doh", "DoH 프리셋",
                if (FeatureFlags.isEnabled(ctx, FeatureFlags.DNS_ENABLED)) CheckState.OK else CheckState.SKIP,
                DohSettings.label(ctx)
            )
        )
        if (tunnelOn) {
            val health = BraveVPNService.linkHealth
            checks.add(
                DiagCheck(
                    "health", "연결 헬스",
                    if (health == LinkHealth.FAILING) CheckState.WARN else CheckState.OK,
                    "${HealthText.badge(health, ConnectionSettings.isAutoReconnect(ctx))} · ${BraveVPNService.healthSummary()}"
                )
            )
            val stats = BraveVPNService.getStatsSafe()
            checks.add(
                if (stats != null && stats.size >= 4) {
                    DiagCheck(
                        "stats", "터널 통계", CheckState.OK,
                        "↓ ${SpeedFormat.bytes(stats[3])} ↑ ${SpeedFormat.bytes(stats[1])}"
                    )
                } else {
                    DiagCheck(
                        "stats", "터널 통계", CheckState.FAIL,
                        "hev 통계가 오지 않습니다 — 터널이 멈췄습니다", FixAction.REATTACH_TUNNEL
                    )
                }
            )
            // 8) 지연시간
            val latency = LatencyMonitor.last
            checks.add(
                if (latency.ms > 0) {
                    DiagCheck(
                        "latency", "지연시간", CheckState.OK,
                        "${SpeedFormat.latency(latency.ms)} (${SpeedFormat.qualityOf(latency.ms).label})"
                    )
                } else {
                    DiagCheck("latency", "지연시간", CheckState.SKIP, "아직 측정 전")
                }
            )
        }

        // 9) 절전 방지
        val batteryOk = ForegroundAppTracker.isBatteryOptimizationIgnored(ctx)
        checks.add(
            if (batteryOk) {
                DiagCheck("battery", "절전 방지", CheckState.OK, "배터리 최적화 제외됨")
            } else {
                DiagCheck(
                    "battery", "절전 방지", CheckState.WARN,
                    "화면이 꺼지면 끊길 수 있습니다", FixAction.OPEN_BATTERY_SETTINGS
                )
            }
        )

        // 10) 알림 표시 권한
        checks.add(
            if (notificationsEnabled(ctx)) {
                DiagCheck("notif", "상태 알림", CheckState.OK, "표시 중")
            } else {
                DiagCheck(
                    "notif", "상태 알림", CheckState.WARN,
                    "알림이 꺼져 있어 연결 상태를 볼 수 없습니다", FixAction.OPEN_NOTIFICATION_SETTINGS
                )
            }
        )

        // 11) 최근 xray.log 오류
        val logTail = AppLog.readTail(ctx, EmbeddedXrayManager.XRAY_LOG, 40)
        val errorLine = logTail.lineSequence()
            .map { it.trim() }
            .firstOrNull { line ->
                line.isNotEmpty() &&
                    (line.contains("failed", ignoreCase = true) || line.contains("error", ignoreCase = true))
            }
            .orEmpty()
        checks.add(
            if (errorLine.isEmpty()) {
                DiagCheck("xraylog", "코어 로그", CheckState.OK, "최근 오류 없음")
            } else {
                DiagCheck("xraylog", "코어 로그", CheckState.WARN, errorLine.take(160))
            }
        )

        return checks
    }

    /**
     * 진단에서 찾은 문제를 실제로 고친다. 실행한 조치를 사람이 읽는 문장으로 돌려준다.
     * 소켓·설정 조작만 하고, 사용자 동의가 필요한 파괴적 작업은 하지 않는다.
     */
    fun autoFix(ctx: Context, checks: List<DiagCheck>, activity: Activity? = null): List<String> {
        val done = ArrayList<String>()
        val fixes = DiagVerdict.actionable(checks).map { it.fix }.distinct()
        for (fix in fixes) {
            when (fix) {
                FixAction.REPAIR_PROFILES -> {
                    val note = EmbeddedXrayManager.repairProfiles(ctx)
                    done.add(note)
                }
                FixAction.START_CORE -> {
                    val ok = XrayService.requestRestart(ctx)
                    done.add(if (ok) "내장 코어를 다시 켰습니다" else "내장 코어를 켜지 못했습니다(로그 확인)")
                }
                FixAction.RESTART_CORE -> {
                    val ok = XrayService.restartCore(ctx)
                    done.add(if (ok) "내장 코어를 새 소켓으로 다시 시작했습니다" else "코어 재시작 요청 실패")
                    if (BraveVPNService.running && BraveVPNService.currentActiveMode == "local") {
                        BraveVPNService.requestReattach(ctx)
                        done.add("VPN 터널을 코어에 다시 붙이도록 요청했습니다")
                    }
                }
                FixAction.REATTACH_TUNNEL -> {
                    val ok = BraveVPNService.requestReattach(ctx)
                    AppLog.i("diag", "터널 재부착 요청=$ok")
                    done.add(if (ok) "VPN 터널을 다시 만들었습니다" else "터널 재부착 요청 실패")
                }
                FixAction.OPEN_BATTERY_SETTINGS -> {
                    val target = activity ?: (ctx as? Activity)
                    if (target != null) {
                        ForegroundAppTracker.openBatteryOptimizationSettings(target)
                        done.add("배터리 최적화 제외 설정 화면을 열었습니다")
                    } else {
                        done.add("배터리 최적화 제외는 앱 화면에서 설정하세요")
                    }
                }
                FixAction.OPEN_NOTIFICATION_SETTINGS -> {
                    openNotificationSettings(ctx)
                    done.add("알림 설정 화면을 열었습니다")
                }
                FixAction.NONE -> {}
            }
        }
        return done
    }

    /** 복구 후 짧게 기다렸다 다시 진단하기 위한 권장 대기 시간(ms). */
    fun settleMillis(checks: List<DiagCheck>): Long {
        val fixes = DiagVerdict.actionable(checks).map { it.fix }.toSet()
        return when {
            FixAction.RESTART_CORE in fixes || FixAction.START_CORE in fixes -> 2600L
            FixAction.REATTACH_TUNNEL in fixes -> 1500L
            else -> 0L
        }
    }

    fun openNotificationSettings(ctx: Context) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + ctx.packageName))
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    private fun notificationsEnabled(ctx: Context): Boolean {
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.areNotificationsEnabled()
        } catch (_: Throwable) {
            true
        }
    }

    private fun isPortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        var socket: Socket? = null
        return try {
            val s = Socket()
            socket = s
            s.connect(InetSocketAddress(host, port), timeoutMs)
            true
        } catch (_: Throwable) {
            false
        } finally {
            try { socket?.close() } catch (_: Throwable) {}
        }
    }
}
