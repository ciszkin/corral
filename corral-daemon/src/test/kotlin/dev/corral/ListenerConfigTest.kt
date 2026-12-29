package dev.corral

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Config-level listener acceptance: default loopback, reserved fail-fast remote knob, POSIX-only
 * optional UDS, and the CORRAL_BIND listener plan (loopback always kept unless the bind is loopback
 * or an all-interfaces wildcard, an off-loopback bind requires an access file).
 */
class ListenerConfigTest {
    private fun cfg(vararg pairs: Pair<String, String>) =
        DaemonConfig(fileValues = pairs.toMap(), inherited = emptyMap())

    @Test fun disabledByDefaultKeepsASingleLoopbackListener() {
        val plan = resolveListenerPlan(cfg(), 8798, tokensPresent = false)
        assertEquals(8798, plan.port)
        assertEquals("127.0.0.1", plan.bindHost)
        assertEquals(listOf("127.0.0.1"), plan.tcpHosts)
        assertNull(plan.extraHost)
        assertNull(plan.udsPath)
    }

    @Test fun remoteEnableWithoutTokensRefusesToStart() {
        val error = assertFailsWith<IllegalStateException> {
            resolveListenerPlan(cfg("CORRAL_REMOTE_ENABLE" to "on"), 8798, tokensPresent = false)
        }
        val message = error.message.orEmpty()
        assertTrue(message.contains("CORRAL_REMOTE_ENABLE"), message)
        assertTrue(message.contains(AccessFile.defaultPath().toString()), message)
        assertTrue(message.contains("tokens"), message)
    }

    @Test fun remoteEnableWithTokensStillRefusesAndNamesTheSupportedProxyPath() {
        val error = assertFailsWith<IllegalStateException> {
            resolveListenerPlan(cfg("CORRAL_REMOTE_ENABLE" to "on"), 8798, tokensPresent = true)
        }
        val message = error.message.orEmpty()
        assertTrue(message.contains("CIO"), message)
        assertTrue(message.contains("HTTPS"), message)
        assertTrue(message.contains("Caddy/nginx"), message)
    }

    @Test fun udsFallsBackToLoopbackOnWindowsWithWarning() {
        val err = ByteArrayOutputStream()
        val original = System.err
        val plan = try {
            System.setErr(PrintStream(err, true, Charsets.UTF_8))
            resolveListenerPlan(cfg("CORRAL_UDS_PATH" to "/run/user/1000/corral.sock"), 8798,
                tokensPresent = false, osName = "Windows 11")
        } finally {
            System.setErr(original)
        }
        val warning = err.toString(Charsets.UTF_8)
        assertNull(plan.udsPath)
        assertEquals(8798, plan.port)
        assertTrue(warning.contains("CORRAL_UDS_PATH"), warning)
        assertTrue(warning.contains("POSIX-only"), warning)
        assertTrue(warning.contains("127.0.0.1"), warning)
    }

    @Test fun udsIsIncludedOnPosix() {
        val plan = resolveListenerPlan(cfg("CORRAL_UDS_PATH" to "/run/user/1000/corral.sock"), 8798,
            tokensPresent = false, osName = "Linux")
        assertEquals("/run/user/1000/corral.sock", plan.udsPath)
        assertEquals(8798, plan.port)
    }

    @Test fun bindAddressDefaultsToLoopbackAndFollowsTheConfig() {
        val loop = resolveListenerPlan(cfg(), 8798, tokensPresent = true, osName = "Linux")
        assertEquals("127.0.0.1", loop.bindHost)
        assertEquals(listOf("127.0.0.1"), loop.tcpHosts)
        assertNull(loop.extraHost)
        assertEquals(8798, loop.port)

        val tailnet = resolveListenerPlan(cfg("CORRAL_BIND" to "100.64.24.55"), 8798,
            tokensPresent = true, osName = "Linux")
        assertEquals("100.64.24.55", tailnet.bindHost)
        assertEquals(listOf("127.0.0.1", "100.64.24.55"), tailnet.tcpHosts,
            "a specific non-loopback bind keeps loopback first and adds a second connector")
        assertEquals("100.64.24.55", tailnet.extraHost)
        assertEquals(8798, tailnet.port)

        val all = resolveListenerPlan(cfg("CORRAL_BIND" to "0.0.0.0"), 8798,
            tokensPresent = true, osName = "Linux")
        assertEquals("0.0.0.0", all.bindHost)
        assertEquals(listOf("0.0.0.0"), all.tcpHosts, "wildcard is a single all-interfaces connector")
        assertNull(all.extraHost)

        val allV6 = resolveListenerPlan(cfg("CORRAL_BIND" to "::"), 8798,
            tokensPresent = true, osName = "Linux")
        assertEquals(listOf("::"), allV6.tcpHosts)
        assertNull(allV6.extraHost)

        val localhost = resolveListenerPlan(cfg("CORRAL_BIND" to "localhost"), 8798,
            tokensPresent = true, osName = "Linux")
        assertEquals(listOf("localhost"), localhost.tcpHosts)
        assertNull(localhost.extraHost)

        // Review 66 nit 1: loopback aliases other than canonical 127.0.0.1/localhost use the dual
        // rule — 127.0.0.1 stays first and the alias is an extra (retried) connector.
        val specificLoopback = resolveListenerPlan(cfg("CORRAL_BIND" to "127.0.0.2"), 8798,
            tokensPresent = true, osName = "Linux")
        assertEquals(listOf("127.0.0.1", "127.0.0.2"), specificLoopback.tcpHosts)
        assertEquals("127.0.0.2", specificLoopback.extraHost)

        val v6Loopback = resolveListenerPlan(cfg("CORRAL_BIND" to "::1"), 8798,
            tokensPresent = false, osName = "Linux")
        assertEquals(listOf("127.0.0.1", "::1"), v6Loopback.tcpHosts,
            "::1 keeps loopback and adds ::1; a host without IPv6 loopback retries it")
        assertEquals("::1", v6Loopback.extraHost)
        val canonicalV6Wildcard = resolveListenerPlan(cfg("CORRAL_BIND" to "::"), 8798,
            tokensPresent = true, osName = "Linux")
        assertEquals(listOf("::"), canonicalV6Wildcard.tcpHosts)
        assertNull(canonicalV6Wildcard.extraHost)

        listOf("127.0.0.1", "localhost", "LOCALHOST", "localhost.").forEach { canonical ->
            val plan = resolveListenerPlan(cfg("CORRAL_BIND" to canonical), 8798,
                tokensPresent = false, osName = "Linux")
            assertEquals(listOf(canonical), plan.tcpHosts, "canonical loopback stays a single connector")
            assertNull(plan.extraHost)
        }
    }

    @Test fun offLoopbackBindWithoutAccessFileFailsFast() {
        listOf("100.64.24.55", "0.0.0.0", "::").forEach { bind ->
            val error = assertFailsWith<IllegalStateException> {
                resolveListenerPlan(cfg("CORRAL_BIND" to bind), 8798, tokensPresent = false)
            }
            val message = error.message.orEmpty()
            assertTrue(message.contains("refusing to bind off-loopback without an access file"), message)
            assertTrue(message.contains("run the installer or create"), message)
            assertTrue(message.endsWith("first"), message)
            assertTrue(message.all { it.code in 0x20..0x7E }, "message must be ASCII: $message")
        }
        // Loopback never needs the access file.
        val loop = resolveListenerPlan(cfg(), 8798, tokensPresent = false)
        assertEquals(listOf("127.0.0.1"), loop.tcpHosts)
        // An existing access file (even without both tokens) satisfies the off-loopback guard.
        val present = resolveListenerPlan(cfg("CORRAL_BIND" to "100.64.24.55"), 8798,
            tokensPresent = false, accessFilePresent = true)
        assertEquals(listOf("127.0.0.1", "100.64.24.55"), present.tcpHosts)
    }

    @Test fun garbageBindAddressFailsFast() {
        val error = assertFailsWith<IllegalStateException> {
            resolveListenerPlan(cfg("CORRAL_BIND" to "not a host!"), 8798, tokensPresent = true)
        }
        val message = error.message.orEmpty()
        assertTrue(message.contains("CORRAL_BIND"), message)
        assertTrue(message.contains("not a valid bind address or host name"), message)
        assertTrue(message.all { it.code < 128 }, "stderr message must be ASCII: $message")
    }
}
