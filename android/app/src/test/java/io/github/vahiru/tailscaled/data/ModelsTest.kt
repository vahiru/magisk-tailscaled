package io.github.vahiru.tailscaled.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {

    private val statusJson = Fixtures.STATUS_JSON

    @Test
    fun parsesStatus() {
        val s = TsStatus.parse(statusJson)
        assertTrue(s.running)
        assertFalse(s.needsLogin)
        assertEquals("1.98.8", s.version)
        assertEquals("pixel", s.self?.displayName)
        assertEquals("100.64.0.5", s.self?.ipv4)
        assertEquals("fd7a:115c:a1e0::5", s.self?.ipv6)
        assertNull(s.self?.lastSeen)
        assertEquals("me@example.com", s.selfUser?.loginName)
        assertEquals(listOf("Tailscale DNS is not configured"), s.health)
        assertTrue(s.magicDnsEnabled)

        // Online peers first.
        assertEquals(listOf("nas", "old-laptop"), s.peers.map { it.displayName })
        val nas = s.peers[0]
        assertEquals(listOf("192.168.1.0/24"), nas.subnetRoutes)
        assertEquals("direct", nas.connection)
        assertEquals(listOf("tag:server"), nas.tags)
        assertEquals("nas", s.currentExitNode?.displayName)
        val laptop = s.peers[1]
        assertFalse(laptop.online)
        assertNull(laptop.ipv6)
        assertTrue(laptop.tags.isEmpty())
        assertEquals(1790848800L, laptop.lastSeen?.epochSecond)
    }

    @Test
    fun parsesLoggedOutStatus() {
        val s = TsStatus.parse("""{"BackendState":"NeedsLogin","AuthURL":"https://login.tailscale.com/a/x","Self":null,"Peer":null,"User":null}""")
        assertTrue(s.needsLogin)
        assertNull(s.self)
        assertTrue(s.peers.isEmpty())
        assertEquals("https://login.tailscale.com/a/x", s.authUrl)
    }

    @Test
    fun parsesPrefs() {
        val p = TsPrefs.parse(
            """
            {"ControlURL":"https://headscale.example.com","RouteAll":true,"ExitNodeID":"","CorpDNS":false,
             "RunSSH":true,"WantRunning":true,"LoggedOut":false,"ShieldsUp":false,"ExitNodeAllowLANAccess":true,
             "AdvertiseRoutes":["0.0.0.0/0","::/0","10.0.0.0/8"],"Hostname":"phone"}
            """.trimIndent(),
        )
        assertEquals("https://headscale.example.com", p.controlUrl)
        assertTrue(p.routeAll)
        assertFalse(p.corpDns)
        assertTrue(p.runSsh)
        assertTrue(p.advertiseExitNode)
        assertEquals(listOf("10.0.0.0/8"), p.advertiseRoutes)
        assertTrue(p.exitNodeAllowLan)
        assertEquals("phone", p.hostname)
    }

    @Test
    fun parsesProbeOutput() {
        val kv = parseKv("INSTALLED=1\nVERSION=v3.0.0.0\nPID=\nMGR=KernelSU\nnoise line")
        assertEquals("1", kv["INSTALLED"])
        assertEquals("v3.0.0.0", kv["VERSION"])
        assertEquals("", kv["PID"])
        assertEquals("KernelSU", kv["MGR"])
    }

    @Test
    fun detectsStaleExitNodeAllowLan() {
        val p = TsPrefs.parse("""{"ControlURL":"https://controlplane.tailscale.com","ExitNodeID":"","ExitNodeIP":"","ExitNodeAllowLANAccess":true,"RouteAll":true,"RunSSH":true,"CorpDNS":true}""")
        assertTrue(p.staleExitNodeAllowLan)
        assertFalse(p.hasExitNode)
        // Exit node settings are never mentioned, so login cannot hit the allow-LAN dead end.
        assertEquals(listOf("--accept-routes", "--ssh"), p.loginFlags())

        val withNode = TsPrefs.parse("""{"ExitNodeID":"nX","ExitNodeAllowLANAccess":true}""")
        assertFalse(withNode.staleExitNodeAllowLan)
    }

    @Test
    fun loginFlagsCoverNonDefaults() {
        val p = TsPrefs.parse(
            """{"CorpDNS":false,"ShieldsUp":true,"AdvertiseRoutes":["0.0.0.0/0","::/0","192.168.1.0/24","10.0.0.0/8"]}""",
        )
        assertEquals(
            listOf("--accept-dns=false", "--shields-up", "--advertise-exit-node", "--advertise-routes=192.168.1.0/24,10.0.0.0/8"),
            p.loginFlags(),
        )
        assertEquals(emptyList<String>(), TsPrefs.parse("{}").loginFlags())
    }

    @Test
    fun picksCliErrorLine() {
        val revert = """
            Error: changing settings via 'tailscale up' requires mentioning all
            non-default flags. To proceed, either re-run your command with --reset or
            use the command below to explicitly mention the current value of
            all non-default settings:

            	tailscale login --accept-routes --exit-node-allow-lan-access --ssh
        """.trimIndent()
        assertTrue(isAccidentalRevertError(revert))
        assertTrue(cliErrorLine(revert).startsWith("Error: changing settings"))
        assertEquals(
            "--exit-node-allow-lan-access can only be used with --exit-node",
            cliErrorLine("--exit-node-allow-lan-access can only be used with --exit-node\n"),
        )
        assertEquals("last", cliErrorLine("first\n\nlast\n"))
        assertFalse(isAccidentalRevertError("context deadline exceeded"))
    }

    @Test
    fun parsesControlCheck() {
        val c = ControlCheck.parse(
            """
            HOST=controlplane.tailscale.com
            ADDR=198.18.0.21
            FAKEIP=1
            RANGE=198.18.0.0/15
            VPNIF=tun0 
            COEXIST=1
            FAKEIP_VIA_VPN=1
            FAKEIP_RULE=tun0
            DAEMON=1
            LOGERR=control: fetch control key: dial tcp 198.18.0.21:443: i/o timeout
            """.trimIndent(),
        )
        assertTrue(c.fakeIp)
        assertEquals("198.18.0.21", c.address)
        assertEquals(listOf("tun0"), c.vpnInterfaces)
        assertEquals("tun0", c.fakeIpRule)
        assertTrue(c.daemonRunning)
        assertEquals("control: fetch control key: dial tcp 198.18.0.21:443: i/o timeout", c.logError)
    }
}
