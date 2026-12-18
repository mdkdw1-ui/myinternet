package com.myinternet.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.24 임시 OpenVPN: .ovpn 설정 파싱·검증·엔진용 보정 테스트. */
class OvpnConfigParserTest {

    private fun validConfig(
        proto: String = "tcp",
        remote: String = "remote 1.2.3.4 443",
        extra: String = ""
    ) = """
        # OpenVPN sample
        dev tun
        proto $proto
        $remote
        cipher AES-128-CBC
        data-ciphers AES-128-CBC
        auth SHA1
        resolv-retry infinite
        nobind
        persist-key
        persist-tun
        client
        verb 3
        #auth-user-pass
        <ca>
        -----BEGIN CERTIFICATE-----
        AAAA
        -----END CERTIFICATE-----
        </ca>
        <cert>
        -----BEGIN CERTIFICATE-----
        BBBB
        -----END CERTIFICATE-----
        </cert>
        <key>
        -----BEGIN RSA PRIVATE KEY-----
        CCCC
        -----END RSA PRIVATE KEY-----
        </key>
        $extra
    """.trimIndent()

    @Test
    fun parsesVpnGateStyleTcpConfig() {
        val c = OvpnConfigParser.parse(validConfig())
        assertTrue(c.isValid)
        assertEquals(1, c.remotes.size)
        assertEquals("1.2.3.4", c.remotes[0].host)
        assertEquals(443, c.remotes[0].port)
        assertEquals("tcp", c.remotes[0].proto)
        assertEquals("tun", c.dev)
        assertTrue(c.isClient)
        assertTrue(c.inlineTags.containsAll(listOf("ca", "cert", "key")))
        assertTrue(c.externalFiles.isEmpty())
        assertEquals("1.2.3.4:443/tcp", c.endpointLabel())
    }

    @Test
    fun parsesUdpAndDefaultPort() {
        val c = OvpnConfigParser.parse(validConfig(proto = "udp", remote = "remote 5.6.7.8"))
        assertTrue(c.isValid)
        assertEquals(1194, c.remotes[0].port)
        assertEquals("udp", c.remotes[0].proto)
        assertEquals("udp", c.proto)
    }

    @Test
    fun remoteCanOverrideProto() {
        val c = OvpnConfigParser.parse(validConfig(proto = "udp", remote = "remote 9.9.9.9 443 tcp"))
        assertTrue(c.isValid)
        assertEquals("tcp", c.remotes[0].proto)
    }

    @Test
    fun rejectsExternalCertificateFileWithoutInlineBlock() {
        val config = """
            dev tun
            proto tcp
            remote 1.2.3.4 443
            client
            ca ca.crt
            cert client.crt
            key client.key
        """.trimIndent()
        val c = OvpnConfigParser.parse(config)
        assertFalse(c.isValid)
        assertTrue(c.errors.any { it.contains("외부 파일") })
        assertTrue(c.externalFiles.any { it.startsWith("ca:") })
    }

    @Test
    fun rejectsMissingRemoteBadPortAndTapDevice() {
        val noRemote = OvpnConfigParser.parse(validConfig(remote = "# remote removed")).copy()
        assertFalse(noRemote.isValid)
        assertTrue(noRemote.errors.any { it.contains("remote") })

        val badPort = OvpnConfigParser.parse(validConfig(remote = "remote 1.2.3.4 99999"))
        assertFalse(badPort.isValid)

        val tap = OvpnConfigParser.parse(validConfig().replace("dev tun", "dev tap"))
        assertFalse(tap.isValid)
        assertTrue(tap.errors.any { it.contains("tun") })
    }

    @Test
    fun rejectsNonClientConfigAndMissingCa() {
        val noClient = OvpnConfigParser.parse(validConfig().replace("client", "server"))
        assertFalse(noClient.isValid)
        assertTrue(noClient.errors.any { it.contains("client") })

        val noCa = OvpnConfigParser.parse(validConfig().replace("<ca>", "<foo>").replace("</ca>", "</foo>"))
        assertFalse(noCa.isValid)
        assertTrue(noCa.errors.any { it.contains("ca") })
    }

    @Test
    fun blankConfigIsInvalid() {
        val c = OvpnConfigParser.parse("   \n\n")
        assertFalse(c.isValid)
        assertTrue(c.errors.any { it.contains("비어") })
    }

    @Test
    fun prepareForEngineInjectsVpnGateCredentialsOnce() {
        val raw = validConfig()
        val prepared = OvpnConfigParser.prepareForEngine(raw)
        val directiveCount = Regex("(?m)^\\s*auth-user-pass\\s*$").findAll(prepared).count()
        val blockCount = Regex("(?is)<auth-user-pass>").findAll(prepared).count()
        assertEquals(1, directiveCount)
        assertEquals(1, blockCount)
        assertTrue(prepared.contains("<auth-user-pass>\nvpn\nvpn\n</auth-user-pass>"))

        // 멱등: 두 번 돌려도 중복 추가되지 않는다.
        val again = OvpnConfigParser.prepareForEngine(prepared)
        assertEquals(1, Regex("(?m)^\\s*auth-user-pass\\s*$").findAll(again).count())
        assertEquals(1, Regex("(?is)<auth-user-pass>").findAll(again).count())
        assertEquals(prepared, again)
    }

    @Test
    fun prepareForEngineKeepsExistingInlineCredentials() {
        val raw = validConfig(extra = "<auth-user-pass>\nmyuser\nmypass\n</auth-user-pass>")
        val prepared = OvpnConfigParser.prepareForEngine(raw)
        assertTrue(prepared.contains("myuser"))
        assertTrue(prepared.contains("mypass"))
        assertFalse(prepared.contains("\nvpn\nvpn\n"))
        // 지시어는 없었으므로 한 번 추가된다.
        assertEquals(1, Regex("(?m)^\\s*auth-user-pass\\s*$").findAll(prepared).count())
    }
}
