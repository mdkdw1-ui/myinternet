package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.24 상단 우측 [연결 끊기] 정책 테스트. */
class ConnectionStopPolicyTest {

    @Test
    fun emptyStateHasNothingToStopAndHeaderIsMuted() {
        val flags = ConnectionFlags()
        val plan = ConnectionStopPolicy.plan(flags)
        assertFalse(plan.needed)
        assertTrue(plan.targets.isEmpty())
        assertFalse(plan.cancelPendingConnect)
        val header = ConnectionStopPolicy.headerState(flags)
        assertEquals("연결 끊기", header.label)
        assertFalse(header.enabled)
        assertFalse(header.highlighted)
    }

    @Test
    fun eachConnectionMapsToItsOwnTarget() {
        assertEquals(listOf(StopTarget.BRAVE_VPN), ConnectionStopPolicy.plan(ConnectionFlags(braveVpn = true)).targets)
        assertEquals(listOf(StopTarget.WIREGUARD), ConnectionStopPolicy.plan(ConnectionFlags(wireGuard = true)).targets)
        assertEquals(listOf(StopTarget.HOTSPOT_SERVER), ConnectionStopPolicy.plan(ConnectionFlags(hotspotServer = true)).targets)
        assertEquals(listOf(StopTarget.EMBEDDED_XRAY), ConnectionStopPolicy.plan(ConnectionFlags(embeddedXray = true)).targets)
        assertEquals(listOf(StopTarget.TEMP_OPENVPN), ConnectionStopPolicy.plan(ConnectionFlags(tempOpenVpn = true)).targets)
    }

    @Test
    fun allConnectionsStopInSafeOrder() {
        val flags = ConnectionFlags(
            braveVpn = true,
            wireGuard = true,
            hotspotServer = true,
            embeddedXray = true,
            tempOpenVpn = true,
            connecting = true
        )
        val plan = ConnectionStopPolicy.plan(flags)
        assertTrue(plan.needed)
        assertTrue(plan.cancelPendingConnect)
        assertEquals(
            listOf(
                StopTarget.TEMP_OPENVPN,
                StopTarget.BRAVE_VPN,
                StopTarget.WIREGUARD,
                StopTarget.EMBEDDED_XRAY,
                StopTarget.HOTSPOT_SERVER
            ),
            plan.targets
        )
        val header = ConnectionStopPolicy.headerState(flags)
        assertEquals("■ 연결 끊기", header.label)
        assertTrue(header.enabled)
        assertTrue(header.highlighted)
    }

    @Test
    fun pendingConnectOnlyCancelsWithoutTargetService() {
        val flags = ConnectionFlags(connecting = true)
        val plan = ConnectionStopPolicy.plan(flags)
        assertTrue(plan.needed)
        assertTrue(plan.targets.isEmpty())
        assertTrue(plan.cancelPendingConnect)
        assertTrue(ConnectionStopPolicy.isAnyActive(flags))
        val header = ConnectionStopPolicy.headerState(flags)
        assertTrue(header.enabled)
        assertTrue(header.highlighted)
    }

    @Test
    fun headerHighlightsForAnyActiveConnection() {
        for (flags in listOf(
            ConnectionFlags(braveVpn = true),
            ConnectionFlags(wireGuard = true),
            ConnectionFlags(hotspotServer = true),
            ConnectionFlags(embeddedXray = true),
            ConnectionFlags(tempOpenVpn = true)
        )) {
            val h = ConnectionStopPolicy.headerState(flags)
            assertTrue(h.enabled)
            assertTrue(h.highlighted)
            assertEquals("■ 연결 끊기", h.label)
        }
    }
}
