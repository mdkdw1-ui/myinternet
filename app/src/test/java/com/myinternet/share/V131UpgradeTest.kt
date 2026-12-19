package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.31 대규모 업그레이드 단위 테스트 (안드로이드 의존 없는 순수 로직).
 *  - DoH 프리셋/커스텀 URL/응답 파서
 *  - 분할 터널링 정책(앱별 우회·선택 앱만·금융 앱 자동 제외) + WireGuard 병합
 *  - 연결 헬스 워치독 · 자동 페일오버 정책
 *  - 즐겨찾기 핀 고정 · 국가/속도/핑 대시보드 · HUD 문구
 *  - v1.31 다크 글래스/하단 탭 색 대비(WCAG)
 */
class V131UpgradeTest {

    private fun ovpn(ip: String, port: Int = 443, proto: String = "tcp"): String = """
        client
        dev tun
        proto $proto
        remote $ip $port
        <ca>
        -----BEGIN CERTIFICATE-----
        AAAA
        -----END CERTIFICATE-----
        </ca>
    """.trimIndent()

    private fun probe(
        ip: String,
        latencyMs: Int = 50,
        speedMbps: Double = 100.0,
        handshakeOk: Boolean = true,
        countryShort: String = "US",
        countryLong: String = "United States"
    ): ServerProbe {
        val cfg = OvpnConfigParser.parse(ovpn(ip))
        val server = VpnGateServer(
            hostName = "h-$ip", ip = ip, score = 100_000L, pingMs = 20,
            speedBps = (speedMbps * 1_000_000.0).toLong(),
            countryLong = countryLong, countryShort = countryShort,
            sessions = 1, uptimeSec = 3600, operator = "", message = "",
            configBase64 = "", ovpn = cfg
        )
        return ServerProbe(server, reachable = true, handshakeOk = handshakeOk, latencyMs = latencyMs, proto = "tcp")
    }

    // ── 1. DoH 프리셋 ────────────────────────────────────────────────────

    @Test
    fun dohPresetsAreCompleteAndUnique() {
        val ids = DohPresets.ALL.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertTrue(ids.containsAll(listOf("cloudflare", "google", "adguard", "quad9")))
        for (p in DohPresets.ALL) {
            assertTrue(p.label.isNotBlank())
            assertTrue(p.shortLabel.isNotBlank())
            assertTrue(p.queryTemplate.startsWith("https://"))
            assertTrue(p.queryTemplate.contains("{name}"))
            assertTrue(p.xrayServer.startsWith("https://"))
        }
        assertNotNull(DohPresets.find(DohPresets.ADGUARD))
        assertNull(DohPresets.find("nope"))
    }

    @Test
    fun dohQueryUrlUsesPresetAndCustomTemplate() {
        val cf = DohPresets.queryUrl(DohPresets.CLOUDFLARE, null, "www.example.com")
        assertTrue(cf.startsWith("https://1.1.1.1/dns-query?"))
        assertTrue(cf.contains("name=www.example.com"))
        assertTrue(cf.contains("type=A"))

        val g = DohPresets.queryUrl(DohPresets.GOOGLE, null, "a.b.c")
        assertTrue(g.startsWith("https://dns.google/resolve?"))
        assertTrue(g.contains("name=a.b.c"))

        val custom = DohPresets.queryUrl(DohPresets.CUSTOM, "https://doh.example/dns-query?name={name}&type={type}", "x.y")
        assertEquals("https://doh.example/dns-query?name=x.y&type=A", custom)

        // 템플릿에 {name} 이 없으면 쿼리로 붙는다
        val customNoPlaceholder = DohPresets.queryUrl(DohPresets.CUSTOM, "https://doh.example/resolve", "foo.bar")
        assertEquals("https://doh.example/resolve?name=foo.bar&type=A", customNoPlaceholder)

        // 잘못된 커스텀 URL 은 Cloudflare 로 폴백
        val fallback = DohPresets.queryUrl(DohPresets.CUSTOM, "http://insecure.example/dns", "foo.bar")
        assertTrue(fallback.startsWith("https://1.1.1.1/dns-query?"))
        // 알 수 없는 프리셋 id 도 Cloudflare 로 폴백
        assertTrue(DohPresets.queryUrl("unknown", null, "z").startsWith("https://1.1.1.1/dns-query?"))
    }

    @Test
    fun customDohUrlValidationRejectsUnsafeInputs() {
        assertEquals("https://doh.example/dns-query", DohPresets.normalizeCustomUrl("  https://doh.example/dns-query  "))
        assertEquals("https://doh.example/dns-query?name={name}&type=A", DohPresets.normalizeCustomUrl("https://doh.example/dns-query?name={name}&type=A"))
        assertNull(DohPresets.normalizeCustomUrl(""))
        assertNull(DohPresets.normalizeCustomUrl(null))
        assertNull(DohPresets.normalizeCustomUrl("http://doh.example/dns-query"))
        assertNull(DohPresets.normalizeCustomUrl("https://doh.example/ bad"))
        assertNull(DohPresets.normalizeCustomUrl("https://"))
        assertNull(DohPresets.normalizeCustomUrl("https:///path"))
        assertNull(DohPresets.normalizeCustomUrl("https://user@host/dns"))
        assertNull(DohPresets.normalizeCustomUrl("https://.bad.host/dns"))
    }

    @Test
    fun dohXrayServersFollowPresetAndCustom() {
        assertEquals(listOf("https://1.1.1.1/dns-query"), DohPresets.xrayServers(DohPresets.CLOUDFLARE, null))
        assertEquals(listOf("https://94.140.14.14/dns-query"), DohPresets.xrayServers(DohPresets.ADGUARD, null))
        assertEquals(
            listOf("https://my.doh.example/dns-query"),
            DohPresets.xrayServers(DohPresets.CUSTOM, "https://my.doh.example/dns-query?name={name}&type=A")
        )
        // 잘못된 커스텀은 Cloudflare 로 폴백
        assertEquals(listOf(DohPresets.CLOUDFLARE_XRAY), DohPresets.xrayServers(DohPresets.CUSTOM, "http://bad"))
    }

    @Test
    fun dohLabelsDescribeSelection() {
        assertEquals("AdGuard", DohPresets.shortLabel(DohPresets.ADGUARD, null))
        assertTrue(DohPresets.label(DohPresets.GOOGLE, null).contains("Google"))
        assertTrue(DohPresets.shortLabel(DohPresets.CUSTOM, "https://doh.example/dns-query").contains("doh.example"))
        assertTrue(DohPresets.shortLabel(DohPresets.CUSTOM, "bad").contains("미입력"))
    }

    @Test
    fun dohResponseParserHandlesAllJsonShapes() {
        val cloudflare = """{"Status":0,"Answer":[{"name":"a.com","type":1,"TTL":60,"data":"1.2.3.4"},{"name":"a.com","type":28,"TTL":60,"data":"2606:4700::1"}]}"""
        assertEquals(listOf("1.2.3.4"), DohResponseParser.parseIpv4(cloudflare))

        val googleLike = """{"status":0,"answers":[{"name":"b.com","type":1,"data":"5.6.7.8"},{"name":"b.com","type":5,"data":"cname.example"}]}"""
        assertEquals(listOf("5.6.7.8"), DohResponseParser.parseIpv4(googleLike))

        assertEquals(emptyList<String>(), DohResponseParser.parseIpv4("not json"))
        assertEquals(emptyList<String>(), DohResponseParser.parseIpv4("""{"Status":2}"""))
        assertTrue(DohResponseParser.isIpv4("255.255.255.255"))
        assertFalse(DohResponseParser.isIpv4("256.1.1.1"))
        assertFalse(DohResponseParser.isIpv4("1.2.3"))
    }

    // ── 2. 분할 터널링 · 금융 앱 자동 제외 ───────────────────────────────

    private val installed = listOf(
        InstalledAppInfo("com.android.chrome", "Chrome"),
        InstalledAppInfo("com.kakaobank.channel", "카카오뱅크"),
        InstalledAppInfo("com.kbstar.kbbank", "KB스타뱅킹"),
        InstalledAppInfo("com.unknown.finance", "우리WON뱅킹"),
        InstalledAppInfo("com.example.game", "제2의나라"),
        InstalledAppInfo("com.example.notes", "메모장 Display"),
        InstalledAppInfo("com.myinternet.share", "MyInternet")
    )

    @Test
    fun financeDetectorFindsKoreanFinanceAppsOnly() {
        assertTrue(FinanceAppCatalog.isFinanceApp("com.kakaobank.channel", "카카오뱅크"))
        assertTrue(FinanceAppCatalog.isFinanceApp("com.kbstar.kbbank", "KB스타뱅킹"))
        // 패키지는 모르지만 이름에 '은행'/'증권'/'카드' 등이 있으면 금융 앱
        assertTrue(FinanceAppCatalog.isFinanceApp("com.unknown.finance", "우리WON뱅킹"))
        assertTrue(FinanceAppCatalog.isFinanceApp("com.x.y", "미래에셋증권"))
        assertTrue(FinanceAppCatalog.isFinanceApp("com.x.z", "현대카드"))
        assertTrue(FinanceAppCatalog.isFinanceApp("viva.republica.toss", "Toss"))
        // 일반 앱 오탐 방지
        assertFalse(FinanceAppCatalog.isFinanceApp("com.android.chrome", "Chrome"))
        assertFalse(FinanceAppCatalog.isFinanceApp("com.example.game", "제2의나라"))
        assertFalse(FinanceAppCatalog.isFinanceApp("com.example.notes", "메모장 Display"))
        assertFalse(FinanceAppCatalog.isFinanceApp("", ""))

        val found = FinanceAppCatalog.financePackages(installed)
        assertEquals(setOf("com.kakaobank.channel", "com.kbstar.kbbank", "com.unknown.finance"), found)
    }

    @Test
    fun splitDisabledLeavesOnlyOwnPackageDisallowed() {
        val plan = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share",
            installed = installed,
            localOrBridge = true,
            firewallEnabled = false, firewallWhitelist = false,
            firewallBlocked = emptySet(), firewallAllowed = emptySet(),
            splitEnabled = false, splitOnly = false, splitSelected = emptySet(), autoFinance = true
        )
        assertFalse(plan.useAllowed)
        assertEquals(listOf("com.myinternet.share"), plan.disallowed)
        assertFalse(plan.splitActive)
    }

    @Test
    fun splitBypassExcludesSelectedAndFinanceAutomatically() {
        val plan = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share",
            installed = installed,
            localOrBridge = true,
            firewallEnabled = false, firewallWhitelist = false,
            firewallBlocked = emptySet(), firewallAllowed = emptySet(),
            splitEnabled = true, splitOnly = false,
            splitSelected = setOf("com.android.chrome", "com.example.game", "com.myinternet.share"),
            autoFinance = true
        )
        assertFalse(plan.useAllowed)
        assertTrue(plan.splitActive)
        assertTrue(plan.disallowed.containsAll(listOf(
            "com.myinternet.share", "com.android.chrome", "com.example.game",
            "com.kakaobank.channel", "com.kbstar.kbbank", "com.unknown.finance"
        )))
        assertFalse(plan.disallowed.contains("com.example.notes"))
        // 자기 앱은 항상 한 번만
        assertEquals(1, plan.disallowed.count { it == "com.myinternet.share" })
    }

    @Test
    fun splitBypassWithoutAutoFinanceKeepsFinanceAppsInTunnel() {
        val plan = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share",
            installed = installed,
            localOrBridge = true,
            firewallEnabled = false, firewallWhitelist = false,
            firewallBlocked = emptySet(), firewallAllowed = emptySet(),
            splitEnabled = true, splitOnly = false,
            splitSelected = setOf("com.android.chrome"),
            autoFinance = false
        )
        assertFalse(plan.disallowed.any { it == "com.kakaobank.channel" })
        assertTrue(plan.disallowed.contains("com.android.chrome"))
    }

    @Test
    fun splitOnlyAllowsSelectedAppsAndDropsFinanceWhenAuto() {
        val plan = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share",
            installed = installed,
            localOrBridge = true,
            firewallEnabled = false, firewallWhitelist = false,
            firewallBlocked = emptySet(), firewallAllowed = emptySet(),
            splitEnabled = true, splitOnly = true,
            splitSelected = setOf("com.android.chrome", "com.example.game", "com.kakaobank.channel"),
            autoFinance = true
        )
        assertTrue(plan.useAllowed)
        assertEquals(listOf("com.android.chrome", "com.example.game"), plan.allowed)
        assertTrue(plan.disallowed.isEmpty())
    }

    @Test
    fun splitOnlyWithEmptySelectionBlocksEveryInstalledApp() {
        val plan = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share",
            installed = installed,
            localOrBridge = true,
            firewallEnabled = false, firewallWhitelist = false,
            firewallBlocked = emptySet(), firewallAllowed = emptySet(),
            splitEnabled = true, splitOnly = true, splitSelected = emptySet(), autoFinance = true
        )
        assertFalse(plan.useAllowed)
        assertTrue(plan.disallowed.containsAll(installed.map { it.packageName }))
        assertTrue(plan.disallowed.contains("com.myinternet.share"))
    }

    @Test
    fun clientModeComposesFirewallAndSplitRules() {
        // 화이트리스트 + 우회: 허용 목록에서 우회 앱을 뺀다
        val wl = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share", installed = installed,
            localOrBridge = false,
            firewallEnabled = true, firewallWhitelist = true,
            firewallBlocked = emptySet(),
            firewallAllowed = setOf("com.android.chrome", "com.kakaobank.channel", "com.example.game"),
            splitEnabled = true, splitOnly = false,
            splitSelected = setOf("com.example.game"), autoFinance = true
        )
        assertTrue(wl.useAllowed)
        assertEquals(listOf("com.android.chrome"), wl.allowed)

        // 화이트리스트 + 선택 앱만: 교집합
        val inter = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share", installed = installed,
            localOrBridge = false,
            firewallEnabled = true, firewallWhitelist = true,
            firewallBlocked = emptySet(),
            firewallAllowed = setOf("com.android.chrome", "com.example.game"),
            splitEnabled = true, splitOnly = true,
            splitSelected = setOf("com.example.game", "com.example.notes"), autoFinance = true
        )
        assertTrue(inter.useAllowed)
        assertEquals(listOf("com.example.game"), inter.allowed)

        // 화이트리스트가 모두 우회로 빠지면 전체 차단
        val empty = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share", installed = installed,
            localOrBridge = false,
            firewallEnabled = true, firewallWhitelist = true,
            firewallBlocked = emptySet(),
            firewallAllowed = setOf("com.example.game"),
            splitEnabled = true, splitOnly = false,
            splitSelected = setOf("com.example.game"), autoFinance = false
        )
        assertFalse(empty.useAllowed)
        assertTrue(empty.disallowed.containsAll(installed.map { it.packageName }))

        // 블랙리스트 + 우회: 합집합
        val bl = AppRoutingPolicy.plan(
            ownPackage = "com.myinternet.share", installed = installed,
            localOrBridge = false,
            firewallEnabled = true, firewallWhitelist = false,
            firewallBlocked = setOf("com.example.notes"), firewallAllowed = emptySet(),
            splitEnabled = true, splitOnly = false,
            splitSelected = setOf("com.android.chrome"), autoFinance = false
        )
        assertFalse(bl.useAllowed)
        assertTrue(bl.disallowed.containsAll(listOf(
            "com.myinternet.share", "com.example.notes", "com.android.chrome"
        )))
    }

    @Test
    fun wireGuardMergeAddsAndPreservesAppRules() {
        val raw = "[Interface]\nPrivateKey = secret\nAddress = 10.0.0.2/32\n[Peer]\nPublicKey = peer\nAllowedIPs = 0.0.0.0/0\n"
        val merged = WireGuardRouting.merge(raw, setOf("com.android.chrome", "com.example.game"), emptySet(), "com.myinternet.share")
        assertTrue(merged.contains("ExcludedApplications = com.android.chrome, com.example.game"))
        assertTrue(merged.contains("PrivateKey = secret"))
        assertTrue(merged.contains("[Peer]"))
        // 자기 앱은 제외 목록에 넣지 않는다
        assertFalse(merged.contains("ExcludedApplications = com.myinternet.share"))

        // 기존 방화벽 화이트리스트가 있으면 유지하고 우회 앱을 빼 준다
        val fwConf = "[Interface]\nPrivateKey = secret\nIncludedApplications = com.android.chrome, com.example.game, com.myinternet.share\n[Peer]\nPublicKey = peer\n"
        val merged2 = WireGuardRouting.merge(fwConf, setOf("com.example.game"), emptySet(), "com.myinternet.share")
        assertTrue(merged2.contains("IncludedApplications = com.android.chrome, com.myinternet.share"))
        assertFalse(merged2.contains("IncludedApplications = com.android.chrome, com.example.game"))
        assertTrue(merged2.contains("ExcludedApplications = com.example.game"))

        // 선택 앱만 모드: IncludedApplications 에 자기 앱 포함
        val only = WireGuardRouting.merge(raw, emptySet(), setOf("com.android.chrome"), "com.myinternet.share")
        assertTrue(only.contains("IncludedApplications = com.android.chrome, com.myinternet.share"))
        assertFalse(only.contains("ExcludedApplications"))
    }

    @Test
    fun splitTunnelTextSummarizesState() {
        assertTrue(SplitTunnelText.summary(false, false, 0, true, 3).contains("꺼짐"))
        val s = SplitTunnelText.summary(true, false, 2, true, 5)
        assertTrue(s.contains("우회"))
        assertTrue(s.contains("직접 선택 2개"))
        assertTrue(s.contains("금융 앱 자동 제외 5개"))
        assertEquals("선택 앱만", SplitTunnelText.badge(true, true))
        assertEquals("앱별 우회", SplitTunnelText.badge(true, false))
        assertEquals("꺼짐", SplitTunnelText.badge(false, true))
    }

    // ── 3. 연결 헬스 워치독 · 자동 페일오버 ─────────────────────────────

    @Test
    fun healthWatchdogReportsHealthyAfterSuccess() {
        val wd = ConnectionHealthWatchdog(failThreshold = 2, recoverCooldownMs = 60_000L)
        val d0 = wd.onProbe(true, 42, 1_000L)
        assertEquals(LinkHealth.HEALTHY, d0.health)
        assertFalse(d0.shouldRecover)
        assertEquals(42, wd.lastLatencyMs)
        assertEquals(0, wd.consecutiveFailures)
        assertEquals(LinkHealth.HEALTHY, wd.health)
    }

    @Test
    fun healthWatchdogTriggersRecoveryOnConsecutiveFailuresWithCooldown() {
        val wd = ConnectionHealthWatchdog(failThreshold = 2, recoverCooldownMs = 60_000L)
        val first = wd.onProbe(false, 0, 1_000L)
        assertEquals(LinkHealth.DEGRADED, first.health)
        assertFalse(first.shouldRecover)
        assertEquals(1, wd.consecutiveFailures)

        val second = wd.onProbe(false, 0, 16_000L)
        assertEquals(LinkHealth.FAILING, second.health)
        assertTrue(second.shouldRecover)
        assertEquals(16_000L, wd.lastRecoverAtMs)

        // 쿨다운 안에서는 다시 복구 요청하지 않는다
        val third = wd.onProbe(false, 0, 30_000L)
        assertEquals(LinkHealth.FAILING, third.health)
        assertFalse(third.shouldRecover)

        // 쿨다운이 지나면 다시 한 번 요청
        val fourth = wd.onProbe(false, 0, 80_000L)
        assertTrue(fourth.shouldRecover)

        // 성공하면 즉시 정상으로 되돌아간다
        val ok = wd.onProbe(true, 30, 90_000L)
        assertEquals(LinkHealth.HEALTHY, ok.health)
        assertEquals(0, wd.consecutiveFailures)
    }

    @Test
    fun healthTextBadgeReflectsStateAndAutoReconnect() {
        assertEquals("연결 정상", HealthText.badge(LinkHealth.HEALTHY, true))
        assertEquals("자동 복구 중", HealthText.badge(LinkHealth.FAILING, true))
        assertEquals("끊김 의심", HealthText.badge(LinkHealth.FAILING, false))
        assertEquals("응답 지연", HealthText.badge(LinkHealth.DEGRADED, true))
    }

    @Test
    fun failoverPolicyHonorsAttemptsCooldownAndUserStop() {
        // 연결된 적 없으면 페일오버 없음
        assertFalse(FailoverPolicy.shouldFailover(false, true, false, 0, 3, 1000L, 0L).shouldFailover)
        // 사용자가 끈 경우 없음
        assertFalse(FailoverPolicy.shouldFailover(true, true, true, 0, 3, 1000L, 0L).shouldFailover)
        // 쿨다운 중 없음
        assertFalse(FailoverPolicy.shouldFailover(true, true, false, 1, 3, 5_000L, 1_000L, 30_000L).shouldFailover)
        // 최대 횟수 도달 없음
        assertFalse(FailoverPolicy.shouldFailover(true, true, false, 3, 3, 100_000L, 1_000L, 30_000L).shouldFailover)
        // 조건 충족 시 다음 시도 번호를 올린다
        val d = FailoverPolicy.shouldFailover(true, true, false, 1, 3, 100_000L, 1_000L, 30_000L)
        assertTrue(d.shouldFailover)
        assertEquals(2, d.nextAttempt)
        assertTrue(d.reason.contains("자동 전환"))
    }

    // ── 4. 즐겨찾기 핀 고정 · 대시보드 · HUD ────────────────────────────

    private val probes = listOf(
        probe("1.1.1.1", latencyMs = 50, speedMbps = 30.0, countryShort = "US"),
        probe("2.2.2.2", latencyMs = 300, speedMbps = 40.0, countryShort = "JP", countryLong = "Japan"),
        probe("3.3.3.3", latencyMs = 60, speedMbps = 25.0, countryShort = "US"),
        probe("4.4.4.4", latencyMs = 90, speedMbps = 12.0, countryShort = "JP", countryLong = "Japan"),
        probe("5.5.5.5", latencyMs = 100, speedMbps = 15.0, countryShort = "DE", countryLong = "Germany")
    )

    @Test
    fun pinnedOrderPutsFavoritesFirstAndPreservesQualityOrder() {
        val fav = setOf(probes[3].server.id, probes[2].server.id)
        val ordered = ServerDashboard.pinnedOrder(probes, fav)
        assertEquals(listOf("3.3.3.3", "4.4.4.4", "1.1.1.1", "2.2.2.2", "5.5.5.5"), ordered.map { it.server.ip })
        assertEquals(probes, ServerDashboard.pinnedOrder(probes, emptySet()))
        assertEquals(
            listOf("3.3.3.3", "4.4.4.4"),
            ServerDashboard.favoriteProbes(probes, fav).map { it.server.ip }
        )
    }

    @Test
    fun countryStatsAggregateCountsAndBestServer() {
        val stats = ServerDashboard.countryStats(probes)
        assertEquals(3, stats.size)
        // US 2개 · JP 2개 · DE 1개 — 개수 내림차순, 동률은 최고 지연 순
        assertEquals(listOf("US", "JP", "DE"), stats.map { it.code })
        assertEquals(2, stats[0].count)
        assertEquals(50, stats[0].bestLatencyMs)
        assertEquals(VpnSpeedGrade.FAST, stats[0].bestGrade)
        assertEquals(2, stats[1].count)
        // JP 최고는 90ms·12Mbps → 보통
        assertEquals(90, stats[1].bestLatencyMs)

        val summary = ServerDashboard.countrySummary(probes, 2)
        assertEquals("US 2 · JP 2", summary)
        assertEquals("국가 정보 없음", ServerDashboard.countrySummary(emptyList()))
    }

    @Test
    fun dashboardSummaryAndProbeLine() {
        val fav = setOf(probes[0].server.id)
        val dash = ServerDashboard.summary(probes, fav)
        assertEquals(5, dash.total)
        assertEquals(1, dash.favoriteCount)
        assertEquals(3, dash.countryCount)
        assertEquals("1.1.1.1", dash.fastest?.server?.ip)

        val line = ServerDashboard.probeLine(probes[0])
        assertTrue(line.contains("US"))
        assertTrue(line.contains("1.1.1.1"))
        assertTrue(line.contains("50ms"))
        assertTrue(line.contains("빠름"))
        assertTrue(line.contains("30Mbps"))
        assertTrue(ServerDashboard.favoriteRow(probes[0]).startsWith("★ "))
    }

    @Test
    fun favoritesFilterWorksAndOldFiltersAreUnchanged() {
        val fav = setOf(probes[0].server.id, probes[4].server.id)
        assertEquals(listOf(probes[0], probes[4]), TempCandidateFilter.apply(probes, TempGradeFilter.FAVORITES, fav))
        assertEquals(2, TempCandidateFilter.filterCount(probes, TempGradeFilter.FAVORITES, fav))
        assertEquals(listOf(probes[0], probes[2]), TempCandidateFilter.apply(probes, TempGradeFilter.FAST))
        assertTrue(TempCandidateFilter.apply(probes, TempGradeFilter.FAVORITES).isEmpty())
    }

    @Test
    fun hudFormatBuildsSpeedLatencySessionAndTotalLines() {
        assertEquals("누적 ↓ 1.5 KB · ↑ 2 KB", HudFormat.totalLine(1536, 2048))
        assertEquals("누적 ↓ 0 B · ↑ 0 B", HudFormat.totalLine(-5, -1))
        assertTrue(HudFormat.sessionLine(75_000L, 50).contains("세션 1분 15초"))
        assertTrue(HudFormat.sessionLine(75_000L, 50).contains("품질 아주 좋음"))
        assertTrue(HudFormat.sessionLine(0L, 0).contains("세션 —"))
        val notif = HudFormat.notificationLine(2048, 1024, 50, 1024, 1024)
        assertTrue(notif.contains("↓ 2 KB/s"))
        assertTrue(notif.contains("↑ 1 KB/s"))
        assertTrue(notif.contains("50ms"))
        assertTrue(notif.contains("총 2 KB"))
        assertTrue(HudFormat.gradeBreakdown(probes).contains("빠름"))
    }

    // ── 5. v1.31 다크 글래스 · 하단 탭 색 대비 ───────────────────────────

    @Test
    fun glassPanelsAndTabBarMeetWcagContrast() {
        for (soft in listOf(false, true)) {
            for (stop in UiTheme.glassGradient(soft)) {
                val ratio = UiTheme.contrastRatio(UiTheme.GLASS_TEXT, stop)
                assertTrue("글래스 흰 글씨 대비 $ratio < 4.5", ratio >= 4.5)
                val dim = UiTheme.compositeOver(UiTheme.GLASS_TEXT_DIM, stop)
                assertTrue("글래스 보조 글씨 대비 < 4.5", UiTheme.contrastRatio(dim, stop) >= 4.5)
                assertTrue("글래스 강조색 대비 < 4.5", UiTheme.contrastRatio(UiTheme.GLASS_ACCENT, stop) >= 4.5)
            }
        }
        for (stop in UiTheme.navGradient()) {
            assertTrue("탭바 흰 글씨 대비 < 4.5", UiTheme.contrastRatio(UiTheme.GLASS_TEXT, stop) >= 4.5)
            assertTrue("탭바 보조 글씨 대비 < 4.5", UiTheme.contrastRatio(UiTheme.NAV_TEXT, stop) >= 4.5)
        }
        for (stop in UiTheme.navActiveGradient()) {
            assertTrue("선택 탭 흰 글씨 대비 < 4.5", UiTheme.contrastRatio(UiTheme.GLASS_TEXT, stop) >= 4.5)
        }
        // 그라디언트는 방어적 복사
        val g = UiTheme.glassGradient(false)
        g[0] = 0
        assertTrue(UiTheme.glassGradient(false)[0] != 0)
        assertTrue(UiTheme.toneBreathes(HeroTone.CONNECTED))
        assertTrue(UiTheme.toneBreathes(HeroTone.TEMP_VPN))
        assertFalse(UiTheme.toneBreathes(HeroTone.IDLE))
        assertFalse(UiTheme.toneBreathes(HeroTone.CONNECTING))
    }
}
