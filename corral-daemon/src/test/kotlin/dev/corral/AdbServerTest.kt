package dev.corral

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdbServerTest {
    private fun refusal(socket: String, host: String, hint: String = host): String =
        "corral: ADB_SERVER_SOCKET ($socket) does not point at the daemon host ($host) - " +
            "failing closed. Unset it or set it to tcp:$hint:5037 so adb acts on the host's devices."

    @Test fun aLoopbackUrlPassesThroughWithNoSocket() {
        assertEquals(AdbServerDecision.Passthrough, decide("http://127.0.0.1:8798", null))
        assertEquals(AdbServerDecision.Passthrough, decide("http://localhost:8798", null))
        assertEquals(AdbServerDecision.Passthrough, decide("http://[::1]:8798", null))
    }

    @Test fun aLoopbackUrlPassesThroughEvenWithAForeignSocket() {
        // today's local behaviour: the local adb server is already the right one
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://127.0.0.1:8798", "tcp:corral-lab:5037"))
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://localhost.:8798", "localabstract:adb"))
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://0.0.0.0:8798", "tcp:elsewhere:9999"))
    }

    @Test fun aRemoteUrlWithNoSocketDerivesTheHostSocket() {
        assertEquals(AdbServerDecision.Derive("tcp:corral-lab:5037"),
            decide("http://corral-lab:8798", null))
        assertEquals(AdbServerDecision.Derive("tcp:corral-lab:5037"),
            decide("http://corral-lab:8798", ""))
    }

    @Test fun aRemoteUrlDerivesABracketedIpv6Socket() {
        assertEquals(AdbServerDecision.Derive("tcp:[2001:db8::1]:5037"),
            decide("http://[2001:db8::1]:8798", null))
    }

    @Test fun anExactlyMatchingSocketPassesThroughCaseInsensitively() {
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://corral-lab:8798", "tcp:corral-lab:5037"))
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://corral-lab:8798", "tcp:CORRAL-LAB:5037"))
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://[2001:db8::1]:8798", "tcp:[2001:DB8::1]:5037"))
    }

    @Test fun aTrailingDotHostAcceptsItsOwnDotSpelling() {
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://corral-lab.:8798", "tcp:corral-lab.:5037"))
    }

    @Test fun aDifferentHostRefusesAndNamesBoth() {
        assertEquals(AdbServerDecision.Refuse(refusal("tcp:other:5037", "corral-lab")),
            decide("http://corral-lab:8798", "tcp:other:5037"))
    }

    @Test fun aWrongPortRefusesEvenForTheRightHost() {
        assertEquals(AdbServerDecision.Refuse(refusal("tcp:corral-lab:9999", "corral-lab")),
            decide("http://corral-lab:8798", "tcp:corral-lab:9999"))
    }

    @Test fun aNonTcpSocketRefuses() {
        assertEquals(AdbServerDecision.Refuse(refusal("localabstract:adb", "corral-lab")),
            decide("http://corral-lab:8798", "localabstract:adb"))
    }

    @Test fun anEmptyAuthorityUrlIsLoopbackLikeTheWrapper() {
        // `http://:8798` parses with a null host, but the wrapper reads the host as '' and treats
        // the empty host as loopback; the CLI must agree or the two readers diverge on one URL
        assertEquals(AdbServerDecision.Passthrough, decide("http://:8798", null))
        assertEquals(AdbServerDecision.Passthrough, decide("https://:8798", null))
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://:8798", "tcp:corral-lab:5037"))
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://:8798", "localabstract:adb"))
    }

    @Test fun aClientRecordLoopbackUrlUsesItsSocket() {
        // a device host reaches a loopback daemon through a tunnel: the socket is the tunnel, not
        // this machine's :5037, so the child must carry it verbatim
        assertEquals(AdbServerDecision.Use("tcp:127.0.0.1:15037"),
            decide("http://127.0.0.1:18798", "tcp:127.0.0.1:15037", clientMode = true))
        assertEquals(AdbServerDecision.Use("localabstract:adb"),
            decide("http://localhost:18798", "localabstract:adb", clientMode = true))
    }

    @Test fun aClientRecordLoopbackUrlWithoutASocketRefuses() {
        // the unit of the fail-closed rule A: no socket anywhere is not "use the local server"
        val decision = decide("http://127.0.0.1:18798", null, clientMode = true,
            recordPath = "/home/agent/.config/corral/url")
        assertTrue(decision is AdbServerDecision.Refuse)
        val message = (decision as AdbServerDecision.Refuse).message
        assertTrue("loopback CORRAL_URL (http://127.0.0.1:18798)" in message, message)
        assertTrue("no ADB_SERVER_SOCKET" in message, message)
        assertTrue("/home/agent/.config/corral/url" in message, message)
    }

    @Test fun anEnvUrlDifferentFromTheRecordRefusesWithTheOverrideMessage() {
        // review 57: the record may name a loopback URL WITH a socket, so the refusal must say the
        // environment overrides the record (and name both fixes), not that the record has no socket.
        val decision = decide("http://127.0.0.1:18999", null, clientMode = true,
            recordPath = "/home/agent/.config/corral/url", recordUrl = "http://127.0.0.1:18798")
        assertTrue(decision is AdbServerDecision.Refuse)
        val message = (decision as AdbServerDecision.Refuse).message
        assertTrue("CORRAL_URL (http://127.0.0.1:18999) differs from the record's " +
            "(http://127.0.0.1:18798)" in message, message)
        assertTrue("the record's ADB_SERVER_SOCKET is not used" in message, message)
        assertTrue("export ADB_SERVER_SOCKET matching the environment URL" in message, message)
        assertTrue("unset CORRAL_URL to use the record" in message, message)
        assertFalse("names a loopback CORRAL_URL" in message, message)

        // a trailing-slash difference is the same misconfiguration: the exact comparison keeps the
        // record's socket out, so the message must report the override the same way.
        val slashed = decide("http://127.0.0.1:18798/", null, clientMode = true,
            recordPath = "/home/agent/.config/corral/url", recordUrl = "http://127.0.0.1:18798")
        assertEquals(AdbServerDecision.Refuse(
            envUrlMismatchMessage("http://127.0.0.1:18798/", "http://127.0.0.1:18798")), slashed)

        // an equal URL is the record's own tunnel case: the record sentence is still right.
        assertEquals(AdbServerDecision.Refuse(clientSocketMissingMessage(
            "http://127.0.0.1:18798", "/home/agent/.config/corral/url")),
            decide("http://127.0.0.1:18798", null, clientMode = true,
                recordPath = "/home/agent/.config/corral/url", recordUrl = "http://127.0.0.1:18798"))
    }

    @Test fun aClientRecordRemoteUrlStillDerivesOrChecksTheSocket() {
        // a non-loopback record URL keeps yesterday's rule byte for byte
        assertEquals(AdbServerDecision.Derive("tcp:corral-lab:5037"),
            decide("http://corral-lab:8798", null, clientMode = true))
        assertEquals(AdbServerDecision.Passthrough,
            decide("http://corral-lab:8798", "tcp:corral-lab:5037", clientMode = true))
        assertTrue(decide("http://corral-lab:8798", "tcp:other:5037", clientMode = true)
            is AdbServerDecision.Refuse)
    }

    @Test fun anUnparseableUrlRefusesFailClosed() {
        // urlHost is null and the URL is no HTTP(S) URL with an empty authority: it cannot be shown
        // to be local, so neither derive nor pass through
        val expected = "corral: ADB_SERVER_SOCKET () does not point at the daemon host () - " +
            "failing closed. Unset it or set it to tcp::5037 so adb acts on the host's devices."
        assertEquals(AdbServerDecision.Refuse(expected), decide("not a url", null))
        assertEquals(AdbServerDecision.Refuse(expected), decide("corral-lab:8798", null))
        // a host the strict URI parser rejects still has a name, so it stays remote and refuses
        // rather than being mistaken for the wrapper's empty host
        assertEquals(AdbServerDecision.Refuse(expected), decide("http://my_host:8798", null))
    }

    @Test fun applyToSetsTheSocketOnlyForDerive() {
        val env = mutableMapOf("KEEP" to "1")
        applyTo(env, AdbServerDecision.Derive("tcp:corral-lab:5037"))
        assertEquals("tcp:corral-lab:5037", env["ADB_SERVER_SOCKET"])
        assertEquals("1", env["KEEP"])
    }

    @Test fun aWhitespaceOnlySocketCountsAsUnsetLikeTheWrapper() {
        // A blank value names no socket (the same blank-check rule CORRAL_URL uses). The wrapper
        // collapses `[[:space:]]` too, so both readers derive/pass through identically instead of
        // the wrapper refusing a "set" socket the CLI ignores.
        assertEquals(AdbServerDecision.Derive("tcp:corral-lab:5037"),
            decide("http://corral-lab:8798", "   "))
        assertEquals(AdbServerDecision.Derive("tcp:corral-lab:5037"),
            decide("http://corral-lab:8798", "\t \n"))
        assertEquals(AdbServerDecision.Passthrough, decide("http://127.0.0.1:8798", "   "))
        // ...and a device host's loopback record refuses for a blank socket, exactly as for none
        assertTrue(decide("http://127.0.0.1:8798", "   ", clientMode = true) is AdbServerDecision.Refuse)
    }

    @Test fun theClientSocketMissingMessageIsPinnedForWrapperParity() {
        // The wrapper prints the same sentence (scripts/adb-wrapper, loopback-record branch); the
        // CLI copy uses ASCII ` - ` for LANG=C terminals (review 62), so only that dash differs.
        assertEquals(
            "corral: this device host's record (/home/agent/.config/corral/url) names a loopback " +
                "CORRAL_URL (http://127.0.0.1:8798) but no ADB_SERVER_SOCKET - the tunnel's adb " +
                "server is unknown; add ADB_SERVER_SOCKET=tcp:<host>:<port> to the record or export " +
                "it, failing closed.",
            clientSocketMissingMessage("http://127.0.0.1:8798", "/home/agent/.config/corral/url"))
        // The wrapper prints the same sentence too (scripts/adb-wrapper, env-differs branch), with
        // an em dash where the CLI copy uses ASCII ` - `.
        assertEquals(
            "corral: CORRAL_URL (http://127.0.0.1:2) differs from the record's " +
                "(http://127.0.0.1:1), so the record's ADB_SERVER_SOCKET is not used - export " +
                "ADB_SERVER_SOCKET matching the environment URL, or unset CORRAL_URL to use the " +
                "record, failing closed.",
            envUrlMismatchMessage("http://127.0.0.1:2", "http://127.0.0.1:1"))
    }

    @Test fun applyToCarriesAClientTunnelSocket() {
        val env = mutableMapOf("KEEP" to "1")
        applyTo(env, AdbServerDecision.Use("tcp:127.0.0.1:15037"))
        assertEquals("tcp:127.0.0.1:15037", env["ADB_SERVER_SOCKET"])
    }

    @Test fun applyToLeavesPassthroughAndRefuseAlone() {
        val passthrough = mutableMapOf("KEEP" to "1")
        applyTo(passthrough, AdbServerDecision.Passthrough)
        assertTrue("ADB_SERVER_SOCKET" !in passthrough)

        val refused = mutableMapOf("KEEP" to "1")
        applyTo(refused, AdbServerDecision.Refuse("nope"))
        assertTrue("ADB_SERVER_SOCKET" !in refused)
        assertEquals("1", refused["KEEP"])
    }
}
