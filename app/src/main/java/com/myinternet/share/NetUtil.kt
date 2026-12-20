package com.myinternet.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.File
import java.net.Inet4Address
import javax.net.SocketFactory

object NetUtil {
    const val FALLBACK = "192.168.43.1"

    fun serverHostFromNetwork(ctx: Context, network: Network): String {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val lp = cm.getLinkProperties(network) ?: return serverHost(ctx)
            for (r in lp.routes) {
                val g = r.gateway
                if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress!!
            }
            for (la in lp.linkAddresses) {
                val a = la.address
                if (a is Inet4Address && !a.isLoopbackAddress) {
                    val b = a.address
                    return "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.1"
                }
            }
        } catch (_: Throwable) {}
        return serverHost(ctx)
    }

    fun serverHost(ctx: Context): String {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (r in lp.routes) {
                    val g = r.gateway
                    if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress!!
                }
                for (la in lp.linkAddresses) {
                    val a = la.address
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val b = a.address
                        return "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.1"
                    }
                }
            }
        } catch (_: Throwable) {}
        return FALLBACK
    }

    /**
     * v1.32: 원격 서버(targetHost)로 가는 non-VPN Wi-Fi 네트워크를 고른다.
     *
     * · INTERNET capability 를 요구하지 않는다 — 핫스팟 Wi-Fi 는 인터넷이 없어
     *   Android 기본 망에서 밀려나지만, 서버(10.x / 192.168.x)와 같은 서브넷/게이트웨이면
     *   바로 그 Wi-Fi 로 가야 한다.
     * · 후보 선택 규칙은 [ClientNetworkPolicy] (순수 Kotlin).
     */
    fun findWifiNetwork(ctx: Context, targetHost: String?): Network? {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val entries = ArrayList<Pair<Network, WifiNetCandidate>>()
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val lp = cm.getLinkProperties(n)
                val addrs = ArrayList<WifiIpv4Address>()
                val gateways = ArrayList<Int>()
                var defaultRoute = false
                if (lp != null) {
                    for (la in lp.linkAddresses) {
                        val a = la.address
                        if (a is Inet4Address) {
                            ipv4ToInt(a.address)?.let { addrs.add(WifiIpv4Address(it, la.prefixLength)) }
                        }
                    }
                    for (r in lp.routes) {
                        val g = r.gateway
                        if (g is Inet4Address && !g.isAnyLocalAddress) {
                            if (r.isDefaultRoute) defaultRoute = true
                            ipv4ToInt(g.address)?.let { gateways.add(it) }
                        }
                    }
                }
                entries.add(
                    n to WifiNetCandidate(
                        wifi = true,
                        vpn = false,
                        hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        hasDefaultRoute = defaultRoute,
                        addresses = addrs,
                        gateways = gateways
                    )
                )
            }
            val idx = ClientNetworkPolicy.pickWifiIndex(targetHost, entries.map { it.second })
            if (idx in entries.indices) return entries[idx].first
        } catch (_: Throwable) {}
        return null
    }

    /** v1.32: [findWifiNetwork] 로 고른 Wi-Fi 에 묶인 SocketFactory (네트워크별 소켓 생성용). */
    fun findWifiSocketFactory(ctx: Context, targetHost: String?): SocketFactory? =
        findWifiNetwork(ctx, targetHost)?.socketFactory

    private fun ipv4ToInt(bytes: ByteArray): Int? {
        if (bytes.size != 4) return null
        return ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
    }

    fun saveWgConf(ctx: Context, conf: String) {
        File(ctx.filesDir, "wg.conf").writeText(conf)
    }

    fun loadWgConf(ctx: Context): String {
        val f = File(ctx.filesDir, "wg.conf")
        return if (f.exists()) f.readText() else ""
    }
}
