package com.myinternet.share

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 빠른 설정(알림창 내리면 나오는 타일)에서 한 번 눌러 이 폰 보호 VPN 을 켜고 끈다. (v1.23)
 *
 * · 켜기: VPN 권한이 이미 승인돼 있으면 곧바로 로컬 모드로 연결하고, 내장 우회 프로필이 있으면
 *   코어도 함께 깨운다. 권한이 없으면 앱 화면을 열어 승인을 받게 한다(권한 창은 액티비티에서만 뜬다).
 * · 끄기: VPN 터널만 정리한다(핫스팟 서버·내장 코어는 그대로 — 사용자가 따로 켠 것을 건드리지 않는다).
 */
class VpnTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
        // 타일을 보는 동안 상태가 바뀌면(연결 완료·끊김) 조금 뒤 다시 반영한다.
        Handler(Looper.getMainLooper()).postDelayed({ updateTile() }, 800)
    }

    override fun onClick() {
        super.onClick()
        if (BraveVPNService.running) {
            stopTunnel()
            scheduleTileRefresh()
            return
        }
        if (WireGuardService.running) {
            // WireGuard 와 동시에 켤 수 없다 — 앱에서 정리하도록 안내한다.
            launchApp()
            return
        }
        if (VpnService.prepare(this) != null) {
            // VPN 권한 승인은 액티비티에서만 가능하다.
            launchApp()
            return
        }
        val hasProfile = EmbeddedXrayManager.getActiveProfile(this) != null
        if (hasProfile && !XrayService.isCoreAlive() && !XrayService.starting && !XrayService.transitioning) {
            XrayService.requestRestart(this)
        }
        try {
            val intent = Intent(this, BraveVPNService::class.java)
                .putExtra("host", "127.0.0.1")
                .putExtra("mode", "local")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
            AppLog.i("tile", "빠른 설정 타일에서 로컬 VPN 시작")
        } catch (t: Throwable) {
            AppLog.e("tile", "타일 시작 실패: ${t.javaClass.simpleName}", t)
            launchApp()
        }
        scheduleTileRefresh()
    }

    private fun stopTunnel() {
        try {
            startService(Intent(this, BraveVPNService::class.java).setAction("stop"))
            AppLog.i("tile", "빠른 설정 타일에서 VPN 정지")
        } catch (t: Throwable) {
            AppLog.e("tile", "타일 정지 실패: ${t.javaClass.simpleName}", t)
        }
    }

    private fun scheduleTileRefresh() {
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({ updateTile() }, 700)
        handler.postDelayed({ updateTile() }, 2000)
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val running = BraveVPNService.running
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "MyInternet"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                running && BraveVPNService.directLocalActive -> "연결됨 · 직결"
                running -> "연결됨 · ${BraveVPNService.currentActiveMode.uppercase()}"
                XrayService.isCoreAlive() -> "우회 준비됨 · 꺼짐"
                else -> "꺼짐"
            }
        }
        tile.updateTile()
    }

    private fun launchApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (t: Throwable) {
            AppLog.e("tile", "앱 열기 실패: ${t.javaClass.simpleName}", t)
        }
    }
}
