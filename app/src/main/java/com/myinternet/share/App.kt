package com.myinternet.share

import android.app.Application
import android.os.Build

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        AppLog.init(this)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, ex ->
            AppLog.e("CRASH", "thread=${th.name}", ex)
            prev?.uncaughtException(th, ex)
        }
        AppLog.i("app", "시작 pid=${android.os.Process.myPid()} ${Build.MANUFACTURER} ${Build.MODEL} SDK=${Build.VERSION.SDK_INT}")
        // 이전 세션이 남긴 업스트림(내장 우회) 설정을 정리해, 꺼진 127.0.0.1:10808 로 붙지 않게 한다.
        try {
            UpstreamProxyManager.disableIfXrayStopped(this)
        } catch (_: Throwable) {}
        // 저장된 우회 프로필의 중복·깨진 항목을 한 번 정리한다(앱 업데이트를 거치며 쌓인 것).
        try {
            EmbeddedXrayManager.repairProfiles(this)
        } catch (_: Throwable) {}
        // v1.31: 분할 터널링용 설치 앱 목록을 백그라운드에서 미리 읽어 둔다.
        try {
            SplitTunnelManager.prefetchInstalledAppsAsync(this)
        } catch (_: Throwable) {}
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
