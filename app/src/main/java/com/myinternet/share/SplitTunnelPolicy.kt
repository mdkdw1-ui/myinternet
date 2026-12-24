package com.myinternet.share

/**
 * v1.31: 앱별 분할 터널링(Split Tunneling) 정책 — 순수 Kotlin(안드로이드 의존 없음).
 *
 * 참고한 오픈소스 패턴
 *  - 2dust/v2rayNG: PerAppProxyActivity — enabled / bypassApps / blacklist(패키지 집합) 3개 상태,
 *    변경 시 VPN 서비스 재시작. (검색한 예: 체크 앱만 프록시 or 체크 앱만 우회)
 *  - romanvht/ByeByeDPI · dovecoteescapee/ByeDPIAndroid: VPN 모드에서 앱별 화이트/블랙리스트.
 *  - schwabe/ics-openvpn: VpnService.Builder 의 addAllowedApplication / addDisallowedApplication.
 *  - celzero/rethink-app: 앱별 방화벽 + 분할 터널.
 *
 * 이 파일은 VpnService.Builder 에 어떤 패키지를 허용/제외할지 계산만 한다.
 * 실제 Builder 호출과 SharedPreferences 입출력은 [SplitTunnelManager] 가 맡는다.
 */

enum class SplitTunnelMode(val prefValue: String, val label: String) {
    BYPASS("bypass", "선택 앱 우회(제외)"),
    ONLY("only", "선택 앱만 터널");

    companion object {
        fun fromPref(raw: String?): SplitTunnelMode =
            if (raw == ONLY.prefValue) ONLY else BYPASS
    }
}

data class InstalledAppInfo(val packageName: String, val label: String)

/** 국내 은행·카드·증권·보험·간편결제 앱 자동 감지. */
object FinanceAppCatalog {
    /** 패키지 이름으로 확실한 주요 국내 금융 앱. (라벨이 영문이어도 잡는다) */
    val KNOWN_PACKAGES: Set<String> = setOf(
        // 은행
        "com.kbstar.kbbank",
        "com.shinhan.sbanking",
        "com.wooribank.smart.npib",
        "com.hanabank.ebk.channel.android.hananbank",
        "com.ibk.android.ionebank",
        "com.kakaobank.channel",
        "com.kbankwith.smartbank",
        "viva.republica.toss",
        "com.epost.psf.smart",
        "com.kfcc.mobilebank",
        "nh.smart.banking",
        "com.nh.banking.nhsmartbanking",
        "com.suhyup.banking",
        "com.shinhan.sbanking.global",
        // 카드
        "com.kbcard.cxh.appcard",
        "com.shinhancard.smartshinhan",
        "com.hanacard.mobilecard",
        "com.hyundaicard.appcard",
        "com.samsung.android.samsungcard",
        "com.lcacard.locacard",
        "com.bccard.gppay",
        "kr.co.lottecard.mobile",
        // 증권
        "com.kiwoom.herom",
        "com.miraeasset.mstock",
        "com.samsung.android.samsungsecurities",
        "com.nh.smart.nhqv",
        "com.koreainvestment.mts",
        "com.toss.investments",
        // 간편결제 · 핀테크
        "com.nhn.android.naverpay",
        "com.kakaopay.app",
        "com.nhncorp.payco",
        "com.samsung.android.spay",
        "com.kakao.talk.pay"
    )

    /** 앱 이름에 들어가면 금융 앱으로 보는 키워드(소문자 비교). */
    val LABEL_KEYWORDS: List<String> = listOf(
        "은행", "뱅크", "뱅킹", "증권", "보험", "카드", "저축", "신협", "새마을", "우체국",
        "캐피탈", "환전", "핀테크", "간편결제", "송금",
        "bank", "banking", "securities", "insurance", "capital", "fintech",
        "toss", "pay"
    )

    fun isFinanceApp(packageName: String, label: String): Boolean {
        val pkg = packageName.trim().lowercase()
        if (pkg.isEmpty()) return false
        if (pkg in KNOWN_PACKAGES) return true
        val text = (label + " " + pkg).lowercase()
        // "pay" 는 단독 단어/끝부분일 때만(예: "display" 오탐 방지)
        for (kw in LABEL_KEYWORDS) {
            if (kw == "pay") {
                if (text.contains("pay") && !text.contains("display") && !text.contains("playback")) return true
            } else if (text.contains(kw)) {
                return true
            }
        }
        return false
    }

    fun financePackages(installed: List<InstalledAppInfo>): Set<String> =
        installed.asSequence()
            .filter { isFinanceApp(it.packageName, it.label) }
            .map { it.packageName }
            .toSet()
}

/**
 * VpnService.Builder 에 적용할 최종 앱 라우팅 계획.
 *  - useAllowed = true  → allowed 목록의 앱만 터널을 탄다(addAllowedApplication).
 *  - useAllowed = false → disallowed 목록의 앱만 터널에서 빠진다(addDisallowedApplication).
 */
data class AppRoutingPlan(
    val useAllowed: Boolean,
    val allowed: List<String>,
    val disallowed: List<String>,
    val splitActive: Boolean,
    /** 분할 터널로 인해 터널에서 제외된 앱 수(화면·로그용). */
    val splitExcludedCount: Int
) {
    fun summary(): String = when {
        !splitActive -> "분할 없음"
        useAllowed -> "선택 앱만 터널 (${allowed.size}개)"
        else -> "우회 제외 ${splitExcludedCount}개"
    }
}

object AppRoutingPolicy {

    /**
     * @param localOrBridge 이 폰 보호 VPN(로컬)이거나 TunFirewallBridge 를 거치는 모드.
     *        이때는 방화벽의 WHITELIST/BLACKLIST 대신 동적 방화벽이 흐름마다 검사하므로
     *        정적으로는 자기 자신 + 분할 터널 규칙만 적용한다.
     * @param firewallWhitelist firewallEnabled=true 일 때만 의미가 있다(화이트리스트 vs 블랙리스트).
     */
    fun plan(
        ownPackage: String,
        installed: List<InstalledAppInfo>,
        localOrBridge: Boolean,
        firewallEnabled: Boolean,
        firewallWhitelist: Boolean,
        firewallBlocked: Set<String>,
        firewallAllowed: Set<String>,
        splitEnabled: Boolean,
        splitOnly: Boolean,
        splitSelected: Set<String>,
        autoFinance: Boolean
    ): AppRoutingPlan {
        val installedSet = installed.map { it.packageName }.filter { it.isNotEmpty() }.toSet()
        val own = ownPackage
        val finance = if (splitEnabled && autoFinance) FinanceAppCatalog.financePackages(installed) else emptySet()
        val selectedInstalled = splitSelected.asSequence()
            .filter { it != own && (installedSet.isEmpty() || it in installedSet) }
            .toSet()

        val splitBypass = LinkedHashSet<String>()
        val splitOnlyAllowed = LinkedHashSet<String>()
        if (splitEnabled) {
            if (splitOnly) {
                splitOnlyAllowed += selectedInstalled
                if (autoFinance) splitOnlyAllowed.removeAll(finance)
            } else {
                splitBypass += selectedInstalled
                splitBypass += finance
                splitBypass.remove(own)
            }
        }

        var useAllowed = false
        val allowed = LinkedHashSet<String>()
        val disallowed = LinkedHashSet<String>()
        disallowed += own

        if (!localOrBridge) {
            if (firewallEnabled && firewallWhitelist) {
                val fwAllowed = firewallAllowed.filter {
                    it != own && (installedSet.isEmpty() || it in installedSet)
                }
                if (fwAllowed.isNotEmpty()) {
                    useAllowed = true
                    allowed += fwAllowed
                } else {
                    // 허용 앱 0개 → 모든 앱 차단 (기존 FirewallManager 동작 유지)
                    disallowed += installedSet
                    return AppRoutingPlan(
                        useAllowed = false,
                        allowed = emptyList(),
                        disallowed = disallowed.toList(),
                        splitActive = splitEnabled && splitBypass.isNotEmpty(),
                        splitExcludedCount = splitBypass.size
                    )
                }
            } else if (firewallEnabled) {
                disallowed += firewallBlocked.filter {
                    it != own && (installedSet.isEmpty() || it in installedSet)
                }
            }
        }

        if (splitEnabled) {
            if (splitOnly) {
                if (useAllowed) {
                    allowed.retainAll(splitOnlyAllowed)
                } else {
                    allowed += splitOnlyAllowed
                }
                if (allowed.isEmpty()) {
                    // 선택한 앱이 없으면 아무 앱도 터널을 타지 않게 전체 제외.
                    val all = LinkedHashSet<String>()
                    all += installedSet
                    all += own
                    return AppRoutingPlan(
                        useAllowed = false,
                        allowed = emptyList(),
                        disallowed = all.toList(),
                        splitActive = true,
                        splitExcludedCount = installedSet.size
                    )
                }
                // useAllowed 모드에서는 허용 목록만 전달한다(자기 앱은 목록에 없어 자동 제외).
                return AppRoutingPlan(
                    useAllowed = true,
                    allowed = allowed.toSortedSet().toList(),
                    disallowed = emptyList(),
                    splitActive = true,
                    splitExcludedCount = (installedSet.size - (if (own in installedSet) 1 else 0) - allowed.count { it in installedSet }).coerceAtLeast(0)
                )
            } else {
                if (useAllowed) {
                    allowed.removeAll(splitBypass)
                    if (allowed.isEmpty()) {
                        val all = LinkedHashSet<String>()
                        all += installedSet
                        all += own
                        return AppRoutingPlan(
                            useAllowed = false,
                            allowed = emptyList(),
                            disallowed = all.toList(),
                            splitActive = true,
                            splitExcludedCount = splitBypass.size
                        )
                    }
                } else {
                    disallowed += splitBypass
                }
            }
        }

        return AppRoutingPlan(
            useAllowed = useAllowed && allowed.isNotEmpty(),
            allowed = if (useAllowed) allowed.toSortedSet().toList() else emptyList(),
            disallowed = if (useAllowed) emptyList() else disallowed.toSortedSet().toList(),
            splitActive = splitEnabled && (splitBypass.isNotEmpty() || (splitOnly && selectedInstalled.isNotEmpty())),
            splitExcludedCount = if (splitOnly) (installedSet.size - (if (useAllowed) allowed.size else 0)).coerceAtLeast(0)
            else splitBypass.size
        )
    }
}

/** WireGuard [Interface] 의 ExcludedApplications / IncludedApplications 줄을 합쳐 넣는다. */
object WireGuardRouting {
    private fun parseList(value: String): Set<String> =
        value.split(',').asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun merge(
        rawConf: String,
        excludedApps: Set<String>,
        includedApps: Set<String>,
        ownPackage: String
    ): String {
        val lines = rawConf.lines()
        val existingExcluded = LinkedHashSet<String>()
        val existingIncluded = LinkedHashSet<String>()
        var inIface = false
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                inIface = trimmed.equals("[Interface]", ignoreCase = true)
                continue
            }
            if (inIface) {
                val lower = trimmed.lowercase()
                when {
                    lower.startsWith("excludedapplications") ->
                        existingExcluded += parseList(trimmed.substringAfter('=', ""))
                    lower.startsWith("includedapplications") ->
                        existingIncluded += parseList(trimmed.substringAfter('=', ""))
                }
            }
        }

        val incl = LinkedHashSet<String>()
        if (includedApps.isNotEmpty()) {
            if (existingIncluded.isNotEmpty()) incl += existingIncluded.intersect(includedApps)
            else incl += includedApps
            if (ownPackage.isNotEmpty()) incl += ownPackage
        } else {
            // 분할 터널이 우회(제외)만 지정한 경우에도 기존 방화벽 화이트리스트는 유지한다.
            incl += existingIncluded
        }
        // 우회 지정 앱은 화이트리스트에서도 빼야 실제로 VPN 을 타지 않는다.
        if (incl.isNotEmpty() && excludedApps.isNotEmpty()) incl.removeAll(excludedApps)
        val excl = LinkedHashSet<String>()
        excl += existingExcluded
        excl += excludedApps
        excl.remove(ownPackage)
        excl.removeAll(incl)

        val out = StringBuilder()
        var inInterface = false
        var injected = false
        fun injectLine() {
            if (injected) return
            if (incl.isNotEmpty()) out.append("IncludedApplications = ${incl.joinToString(", ")}\n")
            if (excl.isNotEmpty()) out.append("ExcludedApplications = ${excl.joinToString(", ")}\n")
            injected = true
        }
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (inInterface) injectLine()
                inInterface = trimmed.equals("[Interface]", ignoreCase = true)
                out.append(line).append('\n')
                continue
            }
            if (inInterface) {
                val lower = trimmed.lowercase()
                if (lower.startsWith("excludedapplications") || lower.startsWith("includedapplications")) continue
            }
            out.append(line).append('\n')
        }
        if (inInterface) injectLine()
        return out.toString()
    }
}

/** 화면 요약 문구. */
object SplitTunnelText {
    fun summary(enabled: Boolean, only: Boolean, selectedCount: Int, autoFinance: Boolean, financeCount: Int): String {
        if (!enabled) return "꺼짐 · 모든 앱이 VPN 을 탑니다"
        val mode = if (only) "선택 앱만 터널" else "선택 앱 우회(제외)"
        val parts = ArrayList<String>()
        parts += mode
        parts += "직접 선택 ${selectedCount}개"
        if (autoFinance) parts += "금융 앱 자동 제외 ${financeCount}개"
        return parts.joinToString(" · ")
    }

    fun badge(enabled: Boolean, only: Boolean): String = when {
        !enabled -> "꺼짐"
        only -> "선택 앱만"
        else -> "앱별 우회"
    }

    /**
     * v1.42: 분할 터널링 화면 상단 안내 — 같은 '우회(제외)'라도 모드에 따라 의미가 달라진다.
     *  · 핫스팟 클라이언트(원격) 모드: 이 폰에는 데이터가 없어(핫스팟 Wi-Fi 에 인터넷이 없어)
     *    우회한 앱은 인터넷이 아예 안 된다 — 반드시 안내한다.
     *  · local(이 폰 보호 VPN) 모드: 우회한 앱은 VPN 없이 직통으로 나온다(VPN 을 거부하는 앱 구제).
     */
    fun bypassNotice(isRemoteClient: Boolean, enabled: Boolean, only: Boolean): String = when {
        isRemoteClient && enabled && !only ->
            "지금은 핫스팟 클라이언트 모드입니다 — 이 폰에는 인터넷(모바일 데이터)이 없어서 우회(제외)한 앱은 " +
                "인터넷에 나가지 못합니다. VPN 을 거부하는 앱은 [선택 앱만 터널]을 쓰거나, 클라이언트 VPN 을 잠시 끄고 쓰세요."
        isRemoteClient ->
            "핫스팟 클라이언트 모드에서는 앱을 우회(제외)하면 그 앱은 인터넷이 되지 않습니다(이 폰에 데이터 없음)."
        enabled && !only ->
            "VPN 을 거부하는 앱(금융·게임·로컬 기기 앱)은 [우회(제외)]로 빼면 VPN 없이 직통으로 동작합니다."
        enabled && only ->
            "고른 앱만 VPN 을 타고, 나머지 앱은 VPN 없이 직통으로 동작합니다."
        else ->
            "분할 터널링을 켜고 앱을 고르면 VPN 을 타지 않는 앱을 지정할 수 있습니다. (앱을 하나 고르면 자동으로 켜집니다)"
    }
}
