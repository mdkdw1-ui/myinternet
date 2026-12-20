package com.myinternet.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import javax.net.SocketFactory

object NetUtil {
    const val FALLBACK = "192.168.43.1"

    /** v1.34: 자동 찾기 TCP 프로브 1개당 대기 시간. */
    const val PROBE_TIMEOUT_MS = 400

    fun serverHostFromNetwork(ctx: Context, network: Network): String {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val lp = cm.getLinkProperties(network) ?: return serverHost(ctx)
            ServerHostPolicy.resolve(factsFromLinkProperties(lp))?.let { return it }
        } catch (_: Throwable) {}
        return serverHost(ctx)
    }

    fun serverHost(ctx: Context): String {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (f in wifiLinkFacts(cm)) {
                ServerHostPolicy.resolve(f)?.let { return it }
            }
        } catch (_: Throwable) {}
        return FALLBACK
    }

    /** v1.34: 현재 연결된 non-VPN Wi-Fi 의 링크 사실(서브넷 불일치 교정용). */
    fun currentWifiFacts(ctx: Context): WifiLinkFacts? {
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val list = wifiLinkFacts(cm)
            return list.firstOrNull { it.linkAddresses.isNotEmpty() && ServerHostPolicy.resolve(it) != null }
                ?: list.firstOrNull { ServerHostPolicy.resolve(it) != null }
                ?: list.firstOrNull()
        } catch (_: Throwable) {}
        return null
    }

    /**
     * v1.34: 백그라운드에서 실제로 1080 포트가 열린 핫스팟 서버 IP 를 찾는다.
     * 각 non-VPN Wi-Fi 의 후보(dhcpServerAddress → 게이트웨이 → .1 추측)를
     * 그 Wi-Fi 의 SocketFactory 로 짧게(기본 400ms) TCP 프로브한다.
     * 열린 곳이 없으면 serverHost(ctx) 와 portOpen=false 를 돌려준다.
     */
    fun discoverServerHostDetailed(
        ctx: Context,
        port: Int = ServerService.PORT,
        timeoutMs: Int = PROBE_TIMEOUT_MS
    ): DiscoverResult {
        val tried = ArrayList<String>()
        try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                val candidates = ServerHostPolicy.candidates(factsFromLinkProperties(lp))
                if (candidates.isEmpty()) continue
                for (c in candidates) if (tried.none { it == c }) tried.add(c)
                val factory: SocketFactory? = try { n.socketFactory } catch (_: Throwable) { null }
                val found = ServerHostPolicy.probeHosts(candidates, port, timeoutMs) { host, p, t ->
                    ServerHostPolicy.tcpProbe(factory, host, p, t)
                }
                if (found != null) return DiscoverResult(found, true, tried)
            }
        } catch (_: Throwable) {}
        return DiscoverResult(serverHost(ctx), false, tried)
    }

    /** v1.34: [discoverServerHostDetailed] 의 host 만. */
    fun discoverServerHost(ctx: Context, port: Int = ServerService.PORT, timeoutMs: Int = PROBE_TIMEOUT_MS): String =
        discoverServerHostDetailed(ctx, port, timeoutMs).host

    /**
     * v1.34: 서버 폰 자신의 핫스팟/Wi-Fi 인터페이스에 잡힌 사설 IPv4 주소.
     * ap/swlan/softap 우선, wlan 다음. loopback/down/tun/rmnet/ccmni 등은 제외.
     */
    fun localHotspotIps(): List<String> {
        val list = ArrayList<NetIfaceAddrs>()
        try {
            val en = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in Collections.list(en)) {
                val addrs = ArrayList<String>()
                try {
                    for (ia in Collections.list(ni.inetAddresses)) {
                        if (ia is Inet4Address) ia.hostAddress?.let { addrs.add(it) }
                    }
                } catch (_: Throwable) {}
                val up = try { ni.isUp } catch (_: Throwable) { false }
                val loopback = try { ni.isLoopback } catch (_: Throwable) { false }
                list.add(NetIfaceAddrs(ni.name ?: "", up = up, loopback = loopback, addresses = addrs))
            }
        } catch (_: Throwable) {
            return emptyList()
        }
        return HotspotInterfacePolicy.pickHotspotIps(list)
    }

    private fun wifiLinkFacts(cm: ConnectivityManager): List<WifiLinkFacts> {
        val out = ArrayList<WifiLinkFacts>()
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            out.add(factsFromLinkProperties(lp))
        }
        return out
    }

    @Suppress("NewApi")
    private fun factsFromLinkProperties(lp: LinkProperties): WifiLinkFacts {
        val dhcp = if (Build.VERSION.SDK_INT >= 30) ipv4Host(lp.dhcpServerAddress) else null
        val routes = ArrayList<RouteGateway>()
        for (r in lp.routes) {
            val g = r.gateway
            routes.add(RouteGateway(if (g is Inet4Address) ipv4Host(g) else null, r.isDefaultRoute))
        }
        val addrs = ArrayList<WifiIpv4Address>()
        for (la in lp.linkAddresses) {
            val a = la.address
            if (a is Inet4Address) {
                ipv4ToInt(a.address)?.let { addrs.add(WifiIpv4Address(it, la.prefixLength)) }
            }
        }
        return WifiLinkFacts(dhcpServer = dhcp, routes = routes, linkAddresses = addrs)
    }

    private fun ipv4Host(a: InetAddress?): String? = if (a is Inet4Address) a.hostAddress else null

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
                var dhcpServer: Int? = null
                if (lp != null) {
                    val facts = factsFromLinkProperties(lp)
                    addrs.addAll(facts.linkAddresses)
                    if (Build.VERSION.SDK_INT >= 30) dhcpServer = ipv4ToIntHost(facts.dhcpServer)
                    for (r in facts.routes) {
                        val g = ipv4ToIntHost(r.gateway)
                        if (g != null) {
                            if (r.isDefault) defaultRoute = true
                            gateways.add(g)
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
                        gateways = gateways,
                        dhcpServer = dhcpServer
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

    private fun ipv4ToIntHost(host: String?): Int? = ClientNetworkPolicy.parseIpv4(host)

    fun saveWgConf(ctx: Context, conf: String) {
        File(ctx.filesDir, "wg.conf").writeText(conf)
    }

    fun loadWgConf(ctx: Context): String {
        val f = File(ctx.filesDir, "wg.conf")
        return if (f.exists()) f.readText() else ""
    }
}
