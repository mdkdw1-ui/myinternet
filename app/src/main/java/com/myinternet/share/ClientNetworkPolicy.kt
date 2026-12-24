package com.myinternet.share

/**
 * v1.32: 핫스팟 클라이언트(원격 VPN)에서 서버에 닿는 Wi-Fi 네트워크를 고르는 순수 정책.
 *
 * 배경: 클라이언트 폰이 핫스팟 Wi-Fi(인터넷 없음)와 셀룰러를 함께 켜고 있으면
 * Android 기본 망이 셀룰러로 잡혀, Java 소켓(LatencyProbe)과 hev-socks5-tunnel 네이티브
 * 소켓이 10.x / 192.168.x 사설 서버 주소로 셀룰러를 타 버려
 * "프록시 접속 거부"·"응답 없음(시간 초과)"가 난다.
 * 서버 주소와 같은 서브넷(또는 게이트웨이)을 가진 non-VPN Wi-Fi 를 골라
 * 프로세스 기본 망으로 묶으면 두 소켓 모두 Wi-Fi 로 나간다.
 *
 * Android 클래스에 의존하지 않는 계산만 하므로 JVM 단위 테스트로 검증한다.
 */
data class WifiIpv4Address(val address: Int, val prefixLength: Int)

data class WifiNetCandidate(
    val wifi: Boolean = true,
    val vpn: Boolean = false,
    val hasInternet: Boolean = false,
    val hasDefaultRoute: Boolean = false,
    val addresses: List<WifiIpv4Address> = emptyList(),
    val gateways: List<Int> = emptyList(),
    /** v1.34: Android 11+ LinkProperties.dhcpServerAddress (IPv4 정수). 핫스팟 클라에서는 서버 폰 IP. */
    val dhcpServer: Int? = null
)

object ClientNetworkPolicy {
    const val SCORE_SUBNET_MATCH = 100
    const val SCORE_DEFAULT_ROUTE = 20
    const val SCORE_INTERNET = 10

    /** "10.211.49.6" → 32비트 IPv4 정수. 형식이 아니면 null. */
    fun parseIpv4(host: String?): Int? {
        if (host == null) return null
        val parts = host.trim().split('.')
        if (parts.size != 4) return null
        var out = 0
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out = (out shl 8) or v
        }
        return out
    }

    /** target 이 address/prefixLength 서브넷 안에 있는가. */
    fun inSubnet(target: Int, address: Int, prefixLength: Int): Boolean {
        val prefix = prefixLength.coerceIn(0, 32)
        if (prefix == 0) return true
        val mask = -1 shl (32 - prefix)
        return (target and mask) == (address and mask)
    }

    fun isLoopbackHost(host: String?): Boolean {
        val h = host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase() ?: return false
        if (h == "localhost" || h == "::1") return true
        val ip = parseIpv4(h) ?: return false
        return (ip ushr 24) == 127
    }

    /** 127.0.0.1 처럼 자기 자신/내장 코어를 가리키는 대상이 아닌가. */
    fun isRemoteTargetHost(host: String?): Boolean {
        val h = host?.trim().orEmpty()
        return h.isNotEmpty() && !isLoopbackHost(h)
    }

    /** 원격 핫스팟 클라이언트 모드(udp/tcp)인가. ("local" 은 이 폰 보호 VPN) */
    fun isRemoteClientMode(mode: String?): Boolean = mode == "udp" || mode == "tcp"

    /** 원격 클라이언트 VPN 이면 프로세스 기본 망을 Wi-Fi 로 묶어야 한다. */
    fun shouldBindWifi(mode: String?, host: String?): Boolean =
        isRemoteClientMode(mode) && isRemoteTargetHost(host)

    /**
     * v1.37: 원격 클라이언트 VPN 이 기반 망을 비워 선언(builder.setUnderlyingNetworks(emptyArray()))해야 하는가.
     *
     * 배경: 유심/모바일 데이터가 없는 클라이언트 폰(예: 갤럭시 노트20 SM-N981N)은 인터넷 없는
     * 핫스팟 Wi-Fi(AndroidShare_xxxx, NOT_VALIDATED) 하나만 연결돼 있다. 기반 망을 지정하지 않으면
     * (기본값 null = 물리 망 상속) Android 가 이 NOT_VALIDATED 핫스팟 Wi-Fi 를 VPN 의 기반 망으로
     * 상속해 VPN 전체를 '인터넷 불가(NO_INTERNET)'로 판정하고, 크롬·일반 앱이 요청 자체를 보내지 않는다.
     * 원격 클라이언트(udp/tcp)에서는 빈 배열(emptyArray)로 상속을 끊어 ConnectivityService 가
     * VPN 터널 자체로 인터넷 검증(generate_204)을 수행해 VALIDATED 망으로 인정하게 한다.
     *
     * local(이 폰 보호 VPN)은 false — setUnderlyingNetworks 를 호출하지 않아(기본 null)
     * 일반 Wi-Fi/셀룰러를 그대로 따른다.
     */
    fun shouldSetEmptyUnderlyingNetworks(mode: String?): Boolean = isRemoteClientMode(mode)

    /**
     * v1.39: 원격 클라이언트 VPN 을 비과금(unmetered) 망으로 선언(builder.setMetered(false))해야 하는가.
     *
     * 배경: v1.37 에서 setUnderlyingNetworks(emptyArray()) 로 기반 망 상속을 끊으면 Android 는
     * VPN 의 기반 망이 없어 이를 기본 과금(metered) 망으로 취급한다. 모바일 데이터·유심이 없는
     * 클라이언트 폰(핫스팟 Wi-Fi 만 연결)에서는 Play Store(Google Drive 업데이트)와 DownloadManager 가
     * "Wi-Fi 에서만 다운로드" 정책 때문에 VPN 위에서 업데이트를 '대기 중...'으로 멈춰 둔다.
     * 원격 클라이언트(udp/tcp) VPN 을 비과금 망(setMetered(false), API 29+)으로 선언하면
     * NET_CAPABILITY_NOT_METERED 가 부여되어 Play Store 가 VPN 위에서도 다운로드를 내려받는다.
     *
     * local(이 폰 보호 VPN)은 false — 실제 기반 망(Wi-Fi/셀룰러)의 과금 상태를 그대로 따른다.
     */
    fun shouldSetUnmetered(mode: String?): Boolean = isRemoteClientMode(mode)

    /**
     * v1.42: 원격 클라이언트 VPN 에 builder.allowBypass() 를 허용할지.
     *
     * 원격 클라이언트의 기반 망(핫스팟 Wi-Fi)에는 인터넷이 없어 앱이 우회해도 인터넷으로 새지 않는다.
     * 대신 캐스트·프린터·스마트홈 같은 로컬 기기 앱이나 앱이 명시적으로 Wi-Fi 에 소켓을 묶을 때
     * VPN 에 막히지 않는다(VpnService.Builder.allowBypass).
     * local(이 폰 보호 VPN)은 광고차단·방화벽을 우회하지 못하도록 허용하지 않는다.
     */
    fun shouldAllowBypass(mode: String?): Boolean = isRemoteClientMode(mode)

    /**
     * v1.40: 원격 클라이언트 VPN 의 기반 망(underlying networks) 선언 방식.
     *
     *  - WIFI: 서버로 나가는 핫스팟 Wi-Fi(wifiNet)를 기반 망으로 선언(builder.setUnderlyingNetworks(arrayOf(wifiNet))).
     *    Android 10~15 의 ConnectivityService.applyUnderlyingCapabilities 는 기반 망이 '비어 있으면'
     *    (emptyArray 또는 null→기본 망 없음) VPN 을 무조건 과금(metered)으로 판정한다. 이때는
     *    builder.setMetered(false) 를 호출해도 소용없다(기반 망의 NOT_METERED 를 합산하는 구조라서,
     *    기반 망이 하나도 없으면 metered=true 로 덮어쓴다) → v1.39 가 그래서 플레이스토어 대기중을 못 고쳤다.
     *    핫스팟 Wi-Fi 를 기반 망으로 선언하면 그 망의 NET_CAPABILITY_NOT_METERED 와 TRANSPORT_WIFI 가
     *    VPN capabilities 에 합쳐져, 과금 여부를 보는 Play Store·DownloadManager 가 업데이트를 시작한다.
     *    (VPN 자체의 VALIDATED 는 VpnConfig.requiresInternetValidation=false 인 앱 VPN 에서는
     *     기반 망과 무관하게 연결 직후 부여된다 — Android 13 VpnConfig/NetworkMonitor 확인)
     *  - EMPTY: 선언할 핫스팟 Wi-Fi 가 없을 때만 v1.37 처럼 빈 배열(emptyArray)로 상속을 끊는다
     *    (VPN 자체 검증으로 인터넷 가능 상태 유지, 다만 과금으로 남음).
     *  - DEFAULT: local(이 폰 보호 VPN) — setUnderlyingNetworks 를 호출하지 않는다(기본 null, 실제 망을 따름).
     */
    enum class UnderlyingNetworksMode { DEFAULT, WIFI, EMPTY }

    /** 원격 클라이언트(udp/tcp)에서 핫스팟 Wi-Fi 를 찾았으면 WIFI, 없으면 EMPTY, local 이면 DEFAULT. */
    fun underlyingNetworksMode(mode: String?, hasWifiUnderlying: Boolean): UnderlyingNetworksMode = when {
        !isRemoteClientMode(mode) -> UnderlyingNetworksMode.DEFAULT
        hasWifiUnderlying -> UnderlyingNetworksMode.WIFI
        else -> UnderlyingNetworksMode.EMPTY
    }

    /**
     * v1.40: 원격 클라이언트 VPN 의 NetworkCapabilities 관찰값(순수 데이터).
     * [BraveVPNService] 가 ConnectivityManager 에서 읽어 채운다.
     */
    data class VpnCapabilitySnapshot(
        val hasVpn: Boolean = false,
        val hasInternet: Boolean = false,
        val validated: Boolean = false,
        val notMetered: Boolean = false,
        val wifiTransport: Boolean = false
    )

    /** v1.40: Wi-Fi 기반 망 선언을 빈 배열로 되돌릴지 판단한 결과. */
    enum class CapabilityFallback { NONE, EMPTY_UNDERLYING }

    /** v1.40: 핫스팟 Wi-Fi 기반 망을 선언한 뒤 capabilities 를 확인하기 전 유예 시간(ms). */
    const val CAPABILITY_GUARD_GRACE_MS = 5_000L

    /** v1.40: 인터넷 불가 관찰이 이만큼 연속되어야 빈 배열로 폴백한다(일시적 미보고 오탐 방지). */
    const val CAPABILITY_GUARD_BAD_TICKS_TO_FALLBACK = 2

    /** v1.40: 터널 시작 후 capabilities 확인 유예 시간이 지났는가. */
    fun shouldEvaluateCapabilityGuard(elapsedMs: Long, tunnelStartedAtMs: Long): Boolean =
        tunnelStartedAtMs > 0L && elapsedMs - tunnelStartedAtMs >= CAPABILITY_GUARD_GRACE_MS

    /** v1.40: VPN capabilities 가 '인터넷 가능' 상태인가(INTERNET + VALIDATED). */
    fun isVpnInternetHealthy(caps: VpnCapabilitySnapshot?): Boolean =
        caps != null && caps.hasVpn && caps.hasInternet && caps.validated

    /** v1.40: Play Store·DownloadManager 가 업데이트를 시작할 수 있는 VPN 상태인가(인터넷 가능 + 비과금). */
    fun isPlayStoreReady(caps: VpnCapabilitySnapshot?): Boolean =
        isVpnInternetHealthy(caps) && caps!!.notMetered

    /**
     * v1.40: Wi-Fi 기반 망 선언 후 VPN 이 INTERNET/VALIDATED 를 잃었으면 빈 배열로 폴백한다.
     * (크롬·일반 앱 인터넷을 절대 깨뜨리지 않기 위한 런타임 안전장치. v1.37~v1.39 동작으로 복귀)
     *
     * @param currentMode 지금 선언된 기반 망 방식
     * @param caps 방금 관찰한 VPN capabilities (없으면 null)
     * @param consecutiveBadChecks 연속으로 '인터넷 불가'가 관찰된 횟수(이번 판정 포함)
     */
    fun capabilityFallback(
        currentMode: UnderlyingNetworksMode,
        caps: VpnCapabilitySnapshot?,
        consecutiveBadChecks: Int
    ): CapabilityFallback {
        if (currentMode != UnderlyingNetworksMode.WIFI) return CapabilityFallback.NONE
        if (caps == null || !caps.hasVpn) return CapabilityFallback.NONE
        if (isVpnInternetHealthy(caps)) return CapabilityFallback.NONE
        if (consecutiveBadChecks < CAPABILITY_GUARD_BAD_TICKS_TO_FALLBACK) return CapabilityFallback.NONE
        return CapabilityFallback.EMPTY_UNDERLYING
    }

    /** v1.40: 진단 로그용 capabilities 요약. */
    fun capabilitySummary(caps: VpnCapabilitySnapshot?): String {
        if (caps == null || !caps.hasVpn) return "vpn=없음"
        return "vpn=있음 internet=${caps.hasInternet} validated=${caps.validated} notMetered=${caps.notMetered} wifi=${caps.wifiTransport}"
    }

    /** v1.38: local(이 폰 보호 VPN)이 쓰는 기존 mapdns 가상 DNS 주소. */
    const val LOCAL_MAP_DNS_IP = "198.18.0.2"

    /** v1.38: 원격 클라이언트(udp/tcp)가 쓰는 공인 DNS 서버. UDP 53 은 릴레이가 TCP DNS-over-SOCKS5 로 전달한다. */
    val REMOTE_DNS_SERVERS: List<String> = listOf("1.1.1.1", "8.8.8.8")

    /**
     * v1.38: 모드별 VPN DNS 서버 목록.
     *  - 원격 클라이언트(udp/tcp): 1.1.1.1, 8.8.8.8 (mapdns 제거 → UDP 53 을 로컬 릴레이가 TCP DNS 로 포워딩)
     *  - local(이 폰 보호 VPN)·기타: 기존 198.18.0.2 (hev mapdns 유지)
     */
    fun dnsServersForMode(mode: String?): List<String> =
        if (isRemoteClientMode(mode)) REMOTE_DNS_SERVERS else listOf(LOCAL_MAP_DNS_IP)

    /** v1.38: hev.yml 에 mapdns 블록을 넣을지. 원격 클라이언트는 mapdns 를 쓰지 않는다(false). */
    fun useMapDns(mode: String?): Boolean = !isRemoteClientMode(mode)

    /**
     * v1.38: hev.yml 의 socks5.udp 값.
     * 원격 클라이언트는 tcp 모드여도 로컬 릴레이(127.0.0.1)와 통신하므로 항상 'udp' 를 써서
     * hev 가 Socks5Server 의 UDP_ASSOCIATE 경로(UDP 53 → TCP DNS-over-SOCKS5 포함)를 타게 한다.
     */
    fun hevUdpMode(mode: String?): String =
        if (isRemoteClientMode(mode)) "udp" else if (mode == "tcp") "tcp" else "udp"

    /**
     * 후보 점수. Wi-Fi 가 아니거나 VPN 이면 null(부적격).
     * 같은 서브넷/게이트웨이(+100) ≫ 기본 라우트(+20) > 인터넷 capability(+10).
     * 핫스팟 Wi-Fi 는 INTERNET capability 가 없어도 서브넷이 맞으면 최우선으로 뽑힌다.
     */
    fun score(candidate: WifiNetCandidate, targetHost: String?): Int? {
        if (!candidate.wifi || candidate.vpn) return null
        var score = 0
        val target = parseIpv4(targetHost)
        if (target != null) {
            val subnetMatch = candidate.addresses.any { inSubnet(target, it.address, it.prefixLength) }
            val gatewayMatch = candidate.gateways.any { it == target }
            val dhcpMatch = candidate.dhcpServer != null && candidate.dhcpServer == target
            if (subnetMatch || gatewayMatch || dhcpMatch) score += SCORE_SUBNET_MATCH
        }
        if (candidate.hasDefaultRoute) score += SCORE_DEFAULT_ROUTE
        if (candidate.hasInternet) score += SCORE_INTERNET
        return score
    }

    /**
     * targetHost 와 같은 서브넷/게이트웨이를 가진 Wi-Fi 를 최우선으로,
     * 없으면 활성 non-VPN Wi-Fi 를 고른다.
     * @return candidates 인덱스. 고를 Wi-Fi 가 없으면 -1.
     */
    fun pickWifiIndex(targetHost: String?, candidates: List<WifiNetCandidate>): Int {
        var bestIdx = -1
        var bestScore = -1
        for (i in candidates.indices) {
            val s = score(candidates[i], targetHost) ?: continue
            if (s > bestScore) {
                bestScore = s
                bestIdx = i
            }
        }
        return bestIdx
    }
}
