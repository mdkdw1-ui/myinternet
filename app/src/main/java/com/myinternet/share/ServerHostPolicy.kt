package com.myinternet.share

import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * v1.34: 핫스팟 서버 IP 찾기·표시 정책(안드로이드 의존 없는 순수 Kotlin).
 *
 * 배경:
 *  · LocalOnlyHotspot 은 인터넷이 없어 LinkProperties 에 기본 라우트(isDefaultRoute)가 없는 경우가 많고,
 *    삼성 기기에서는 서버 폰 IP 가 .1 이 아닌 .6 / .220 등으로 잡힌다.
 *  · Android 11+ 의 LinkProperties.dhcpServerAddress 가 핫스팟 서버의 실제 IP 를 정확히 알려 준다.
 *  · 클라 주소칸에 예전 핫스팟 대역의 사설 IP 가 남아 있으면 그대로 접속해 ENETUNREACH 가 난다.
 */

/** LinkProperties.routes 한 줄에서 뽑은 게이트웨이. */
data class RouteGateway(val gateway: String?, val isDefault: Boolean)

/** 한 Wi-Fi 인터페이스의 LinkProperties 에서 뽑은 사실들. */
data class WifiLinkFacts(
    val dhcpServer: String? = null,
    val routes: List<RouteGateway> = emptyList(),
    val linkAddresses: List<WifiIpv4Address> = emptyList()
)

/** NetworkInterface 한 개(이름·상태·IPv4 문자열 목록). */
data class NetIfaceAddrs(
    val name: String,
    val up: Boolean = true,
    val loopback: Boolean = false,
    val addresses: List<String> = emptyList()
)

/** [NetUtil.discoverServerHostDetailed] 결과. */
data class DiscoverResult(
    val host: String,
    val portOpen: Boolean,
    val probed: List<String> = emptyList()
)

/** 연결 직전 서버 주소 교정 결과. */
data class HostCorrection(
    val host: String,
    val changed: Boolean,
    val reason: String
)

object ServerHostPolicy {
    const val FALLBACK_HOST = "192.168.43.1"

    fun ipv4Int(host: String?): Int? = ClientNetworkPolicy.parseIpv4(host)

    /** "10.211.49.006" 같은 입력도 "10.211.49.6" 으로 정규화. IPv4 가 아니면 null. */
    fun canonical(host: String?): String? {
        val ip = ClientNetworkPolicy.parseIpv4(host) ?: return null
        return "${(ip ushr 24) and 255}.${(ip ushr 16) and 255}.${(ip ushr 8) and 255}.${ip and 255}"
    }

    fun isAnyOrLoopback(ip: Int): Boolean {
        if (ip == 0) return true
        return ((ip ushr 24) and 255) == 127
    }

    /** RFC1918 사설 IPv4 인가(10/8, 172.16/12, 192.168/16). */
    fun isPrivateIpv4(host: String?): Boolean {
        val ip = ClientNetworkPolicy.parseIpv4(host) ?: return false
        val a = (ip ushr 24) and 255
        val b = (ip ushr 16) and 255
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    /** 서버 주소로 쓸 수 있는 IPv4 인가(0.0.0.0·127.x 아님). */
    fun isUsableServerIpv4(host: String?): Boolean {
        val ip = ClientNetworkPolicy.parseIpv4(host) ?: return false
        return !isAnyOrLoopback(ip)
    }

    /** linkAddress 의 /24 기준 .1 추측(기존 동작 유지). */
    fun guessFromLinkAddress(addr: WifiIpv4Address): String? {
        val ip = addr.address
        val first = (ip ushr 24) and 255
        if (first == 0 || first == 127) return null
        val guessed = (ip and 0xFFFFFF00.toInt()) or 1
        return "${(guessed ushr 24) and 255}.${(guessed ushr 16) and 255}.${(guessed ushr 8) and 255}.${guessed and 255}"
    }

    /**
     * 서버 IP 후보를 우선순위 순으로 중복 없이 나열한다.
     *  1) Android 11+ dhcpServerAddress (IPv4 · loopback/any 아님)
     *  2) 기본 라우트(isDefaultRoute) 게이트웨이 IPv4
     *  3) isDefaultRoute 가 아니어도 모든 라우트의 IPv4 게이트웨이(LocalOnlyHotspot 대응)
     *  4) linkAddress /24 → .1 추측
     */
    fun candidates(facts: WifiLinkFacts): List<String> {
        val out = ArrayList<String>()
        fun add(host: String?) {
            val c = canonical(host) ?: return
            val ip = ClientNetworkPolicy.parseIpv4(c) ?: return
            if (isAnyOrLoopback(ip)) return
            if (out.none { it == c }) out.add(c)
        }
        add(facts.dhcpServer)
        for (r in facts.routes) if (r.isDefault) add(r.gateway)
        for (r in facts.routes) if (!r.isDefault) add(r.gateway)
        for (la in facts.linkAddresses) add(guessFromLinkAddress(la))
        return out
    }

    /** 첫 번째 후보. 후보가 없으면 null. */
    fun resolve(facts: WifiLinkFacts): String? = candidates(facts).firstOrNull()

    /** host 가 이 Wi-Fi 의 서브넷 안이거나 dhcp 서버·게이트웨이와 같은가. */
    fun matchesWifi(host: String, facts: WifiLinkFacts): Boolean {
        val target = ClientNetworkPolicy.parseIpv4(host) ?: return false
        val dhcp = ipv4Int(facts.dhcpServer)
        if (dhcp != null && dhcp == target) return true
        for (r in facts.routes) {
            val g = ipv4Int(r.gateway)
            if (g != null && g == target) return true
        }
        return facts.linkAddresses.any {
            ClientNetworkPolicy.inSubnet(target, it.address, it.prefixLength)
        }
    }

    /**
     * 연결·테스트 직전에 주소칸 값을 교정한다.
     *  · 빈칸 → 현재 Wi-Fi 의 detectedHost(없으면 FALLBACK)
     *  · FALLBACK(192.168.43.1) → detectedHost(다르면)
     *  · 사설 IP 인데 현재 non-VPN Wi-Fi 서브넷/게이트웨이와 전혀 다름 → detectedHost
     *  · 그 외(공인 IP·도메인·같은 서브넷) → 그대로 유지
     */
    fun correction(rawInput: String?, facts: WifiLinkFacts?, detectedHost: String?): HostCorrection {
        val input = rawInput?.trim().orEmpty()
        val rawDetected = detectedHost?.trim().orEmpty()
        val detected = canonical(rawDetected) ?: rawDetected
        if (input.isEmpty()) {
            val h = if (detected.isNotEmpty()) detected else FALLBACK_HOST
            return HostCorrection(h, changed = h != input, reason = "empty")
        }
        if (input == FALLBACK_HOST) {
            if (detected.isNotEmpty() && detected != FALLBACK_HOST) {
                return HostCorrection(detected, changed = true, reason = "fallback")
            }
            return HostCorrection(input, changed = false, reason = "kept-fallback")
        }
        if (facts != null && isPrivateIpv4(input) && !matchesWifi(input, facts)) {
            if (detected.isNotEmpty() && detected != FALLBACK_HOST &&
                detected != input && isUsableServerIpv4(detected)
            ) {
                return HostCorrection(detected, changed = true, reason = "subnet-mismatch")
            }
        }
        return HostCorrection(input, changed = false, reason = "kept")
    }

    /** 후보들을 순서대로 TCP 연결 프로브해 처음 열린 것을 반환. 없으면 null. */
    fun probeHosts(
        candidates: List<String>,
        port: Int,
        timeoutMs: Int,
        connect: (String, Int, Int) -> Boolean
    ): String? {
        for (h in candidates) {
            if (connect(h, port, timeoutMs)) return h
        }
        return null
    }

    /** 지정한 SocketFactory(없으면 기본)로 짧게 TCP 연결만 확인한다. */
    fun tcpProbe(factory: SocketFactory?, host: String, port: Int, timeoutMs: Int): Boolean {
        var s: Socket? = null
        return try {
            val sock = factory?.createSocket() ?: Socket()
            s = sock
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            true
        } catch (_: Throwable) {
            false
        } finally {
            try { s?.close() } catch (_: Throwable) {}
        }
    }
}

object HotspotInterfacePolicy {
    private val EXCLUDE_PREFIXES = listOf(
        "tun", "rmnet", "ccmni", "pdp", "dummy", "sit", "ip6tnl", "ppp", "wg", "ifb", "v4-", "ipsec"
    )

    /** loopback/tun/rmnet/ccmni 등 핫스팟 IP 가 아닌 인터페이스인가. */
    fun isExcluded(name: String): Boolean {
        val n = name.lowercase()
        if (n == "lo" || Regex("^lo\\d+$").matches(n)) return true
        return EXCLUDE_PREFIXES.any { n.startsWith(it) }
    }

    /**
     * 0 = 핫스팟 전용(swlan/softap/ap…), 1 = 일반 Wi-Fi(wlan…), 2 = 그 외.
     */
    fun priority(name: String): Int {
        val n = name.lowercase()
        if (n.startsWith("swlan") || n.startsWith("softap") || n.startsWith("ap")) return 0
        if (n.startsWith("wlan")) return 1
        return 2
    }

    /**
     * 핫스팟/Wi-Fi 인터페이스의 사설 IPv4 주소를 우선순위대로 반환.
     * down·loopback·tun/rmnet/ccmni 등은 제외하고 중복 주소는 하나만 남긴다.
     */
    fun pickHotspotIps(interfaces: List<NetIfaceAddrs>): List<String> {
        val ordered = interfaces.withIndex()
            .filter { it.value.up && !it.value.loopback && !isExcluded(it.value.name) }
            .sortedWith(compareBy({ priority(it.value.name) }, { it.index }))
        val out = ArrayList<String>()
        for (entry in ordered) {
            for (raw in entry.value.addresses) {
                if (!ServerHostPolicy.isPrivateIpv4(raw)) continue
                val c = ServerHostPolicy.canonical(raw) ?: continue
                if (out.none { it == c }) out.add(c)
            }
        }
        return out
    }
}
