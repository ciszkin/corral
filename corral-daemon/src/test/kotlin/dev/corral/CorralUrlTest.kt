package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CorralUrlTest {
    private fun record(text: String): Path {
        val p = createTempDirectory("url").resolve("url")
        Files.writeString(p, text)
        return p
    }

    @Test fun envWinsOverTheRecordFile() {
        val file = record("CORRAL_URL=http://recorded:9000\n")
        assertEquals("http://env:1234",
            resolveCorralUrl(mapOf("CORRAL_URL" to "http://env:1234"), file))
    }

    @Test fun blankEnvFallsThroughToTheRecordFile() {
        val file = record("# written by the device-host installer\n\nCORRAL_URL=http://corral-lab:8798\n")
        assertEquals("http://corral-lab:8798",
            resolveCorralUrl(mapOf("CORRAL_URL" to "   "), file))
    }

    @Test fun recordFileValueIsUsedWhenEnvIsUnset() {
        val file = record("CORRAL_URL=http://corral-lab:8798\n")
        assertEquals("http://corral-lab:8798", resolveCorralUrl(emptyMap(), file))
    }

    @Test fun firstRecordedUrlLineWins() {
        val file = record("CORRAL_URL=http://first:1\nCORRAL_URL=http://second:2\n")
        assertEquals("http://first:1", resolveCorralUrl(emptyMap(), file))
    }

    @Test fun theRecordCarriesBothTheUrlAndTheSocket() {
        val file = record("# device host\nCORRAL_URL=http://127.0.0.1:18798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n")
        assertEquals(RecordConfig("http://127.0.0.1:18798", "tcp:127.0.0.1:15037"),
            readRecordConfig(file))
        assertEquals(CorralTarget("http://127.0.0.1:18798", CorralUrlSource.RECORD,
            "tcp:127.0.0.1:15037", clientMode = true, recordUrl = "http://127.0.0.1:18798"),
            resolveCorralTarget(emptyMap(), file))
    }

    @Test fun anEnvUrlIgnoresTheRecordsSocket() {
        // an environment URL for a different address overrides the whole record: its socket was
        // written for another daemon
        val file = record("CORRAL_URL=http://recorded:9000\nADB_SERVER_SOCKET=tcp:recorded:5037\n")
        assertEquals(CorralTarget("http://env:1234", CorralUrlSource.ENV, recordSocket = null,
            recordUrl = "http://recorded:9000"),
            resolveCorralTarget(mapOf("CORRAL_URL" to "http://env:1234"), file))
    }

    @Test fun anEnvLoopbackUrlEqualToTheRecordUsesTheRecordedSocket() {
        // review 56: the headless tunnel case — the caller exports the record's URL but no socket.
        // The record's socket applies, and the CLI treats the URL as client mode so the gate uses it
        // instead of passing through to this machine's own :5037.
        val file = record("CORRAL_URL=http://127.0.0.1:18798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n")
        val target = resolveCorralTarget(
            mapOf("CORRAL_URL" to "http://127.0.0.1:18798"), file)
        assertEquals(CorralTarget("http://127.0.0.1:18798", CorralUrlSource.ENV,
            "tcp:127.0.0.1:15037", clientMode = true, recordUrl = "http://127.0.0.1:18798"), target)
        // parity with the gate: the same Use decision the record-only target produces.
        assertEquals(AdbServerDecision.Use("tcp:127.0.0.1:15037"),
            decide(target.url, target.recordSocket, target.clientMode, "/rec", target.recordUrl))
    }

    @Test fun anEnvLoopbackUrlDifferentFromTheRecordDoesNotInheritItsSocket() {
        // a different loopback address is a misconfiguration: the record's socket names the wrong
        // tunnel, so the target carries no socket and the gate fails closed with the pinned line.
        val file = record("CORRAL_URL=http://127.0.0.1:18798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n")
        val target = resolveCorralTarget(
            mapOf("CORRAL_URL" to "http://127.0.0.1:18999"), file)
        assertEquals(CorralTarget("http://127.0.0.1:18999", CorralUrlSource.ENV,
            recordSocket = null, clientMode = true, recordUrl = "http://127.0.0.1:18798"), target)
        // review 57: the record names a loopback URL WITH a socket, so the refusal must say the
        // environment differs from the record — not that the record has no socket.
        assertEquals(
            AdbServerDecision.Refuse(envUrlMismatchMessage("http://127.0.0.1:18999", "http://127.0.0.1:18798")),
            decide(target.url, target.recordSocket, target.clientMode, "/rec", target.recordUrl))
    }

    @Test fun anEnvLoopbackUrlDifferingOnlyByATrailingSlashIsStillAMismatch() {
        // the socket comparison is exact (the record's line is not inherited for `.../`), so the
        // message must report the override rather than pretend the record has no socket.
        val file = record("CORRAL_URL=http://127.0.0.1:18798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n")
        val target = resolveCorralTarget(
            mapOf("CORRAL_URL" to "http://127.0.0.1:18798/"), file)
        assertEquals(CorralTarget("http://127.0.0.1:18798/", CorralUrlSource.ENV,
            recordSocket = null, clientMode = true, recordUrl = "http://127.0.0.1:18798"), target)
        assertEquals(
            AdbServerDecision.Refuse(envUrlMismatchMessage("http://127.0.0.1:18798/", "http://127.0.0.1:18798")),
            decide(target.url, target.recordSocket, target.clientMode, "/rec", target.recordUrl))
    }

    @Test fun aHostInstallLoopbackEnvUrlIsNotClientMode() {
        // no record file anywhere: today's local-install behaviour, byte for byte.
        val target = resolveCorralTarget(
            mapOf("CORRAL_URL" to "http://127.0.0.1:18798"), null)
        assertEquals(CorralTarget("http://127.0.0.1:18798", CorralUrlSource.ENV, recordSocket = null),
            target)
        assertEquals(AdbServerDecision.Passthrough,
            decide(target.url, target.recordSocket, target.clientMode))
    }

    @Test fun aRecordWithoutASocketStillResolvesItsUrl() {
        val file = record("CORRAL_URL=http://127.0.0.1:18798\n")
        assertEquals(CorralTarget("http://127.0.0.1:18798", CorralUrlSource.RECORD,
            recordSocket = null, clientMode = true, recordUrl = "http://127.0.0.1:18798"),
            resolveCorralTarget(emptyMap(), file))
        assertEquals(CorralTarget("http://127.0.0.1:8798", CorralUrlSource.DEFAULT, recordSocket = null),
            resolveCorralTarget(emptyMap(), null))
    }

    @Test fun theFirstNonBlankSocketLineWinsAndCommentsAreSkipped() {
        val file = record("CORRAL_URL=http://127.0.0.1:1\nADB_SERVER_SOCKET=\n" +
            "# ADB_SERVER_SOCKET=tcp:commented:1\n  ADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n" +
            "ADB_SERVER_SOCKET=tcp:later:2\n")
        assertEquals("tcp:127.0.0.1:15037", readRecordConfig(file).adbSocket)
    }

    @Test fun defaultWhenNeitherIsSet() {
        assertEquals("http://127.0.0.1:8798", resolveCorralUrl(emptyMap(), null))
        assertEquals("http://127.0.0.1:8798", resolveCorralUrl(emptyMap(), record("")))
        assertEquals("http://127.0.0.1:8798",
            resolveCorralUrl(emptyMap(), record("CORRAL_URL=\n")))
    }

    @Test fun missingOrUnreadableRecordIsTolerated() {
        val missing = createTempDirectory("url").resolve("absent")
        assertEquals("http://127.0.0.1:8798", resolveCorralUrl(emptyMap(), missing))
        // A directory at the record path reads as no record, not as a crash.
        val dir = createTempDirectory("url").resolve("url")
        Files.createDirectory(dir)
        assertEquals("http://127.0.0.1:8798", resolveCorralUrl(emptyMap(), dir))
    }

    @Test fun urlHostReadsTheHostOrNothing() {
        assertEquals("corral-lab", urlHost("http://corral-lab:8798"))
        assertEquals("127.0.0.1", urlHost("http://127.0.0.1:8798"))
        assertNull(urlHost("not a url"))
    }

    @Test fun loopbackCoversLocalhostAndBothIpv6Forms() {
        assertTrue(isLoopbackHost("localhost"))
        assertTrue(isLoopbackHost("127.0.0.1"))
        assertTrue(isLoopbackHost("127.1.2.3"))
        assertTrue(isLoopbackHost("::1"))
        assertTrue(isLoopbackHost("[::1]"))
        // an empty host (http://:8798) is local, exactly as the adb wrapper treats it
        assertTrue(isLoopbackHost(""))
    }

    @Test fun loopbackIsCaseInsensitiveLikeTheDnsNameItIs() {
        assertTrue(isLoopbackHost("LOCALHOST"))
        assertTrue(isLoopbackHost("LocalHost"))
    }

    @Test fun wildcardBindAddressCountsAsLoopback() {
        assertTrue(isLoopbackHost("0.0.0.0"))
    }

    @Test fun aBareHostPortRecordGetsTheHttpScheme() {
        // the installer may write a bare host:port; without a scheme every request URL is unparseable
        assertEquals("http://corral-lab:8798",
            resolveCorralUrl(emptyMap(), record("CORRAL_URL=corral-lab:8798\n")))
        // a bare env value gets the same treatment as the record, so export CORRAL_URL=host:port works
        assertEquals("http://env-lab:9000",
            resolveCorralUrl(mapOf("CORRAL_URL" to "env-lab:9000"), record("")))
    }

    @Test fun anUnusableEnvValueIsReportedRatherThanMangled() {
        val file = record("CORRAL_URL=http://recorded:9000\n")
        // a bare IPv6 host is still unparseable after the scheme default: the CLI must refuse it
        assertEquals("fd00::5:8798",
            unusableEnvCorralUrl(mapOf("CORRAL_URL" to "fd00::5:8798")))
        assertEquals("http://recorded:9000",
            resolveCorralUrl(mapOf("CORRAL_URL" to "fd00::5:8798"), file))
        // blank and usable values have no problem to report
        assertNull(unusableEnvCorralUrl(mapOf("CORRAL_URL" to "   ")))
        assertNull(unusableEnvCorralUrl(mapOf("CORRAL_URL" to "corral-lab:8798")))
        assertNull(unusableEnvCorralUrl(emptyMap()))
    }

    @Test fun aRecordLineMayBeIndented() {
        // the adb wrapper trims the line before matching the key; the CLI must honour the same lines
        val file = record("# installer record\n  CORRAL_URL=http://127.0.0.1:1\n")
        assertEquals("http://127.0.0.1:1", resolveCorralUrl(emptyMap(), file))
    }

    @Test fun aBlankRecordValueIsSkippedLikeTheWrapperSkipsIt() {
        // grep -m1 used to stop at the blank line; the wrapper now scans like this: first USABLE line
        val file = record("CORRAL_URL=\nCORRAL_URL=http://real:1\n")
        assertEquals("http://real:1", resolveCorralUrl(emptyMap(), file))
        assertEquals("http://127.0.0.1:8798",
            resolveCorralUrl(emptyMap(), record("CORRAL_URL=   \n")))
    }

    @Test fun anUnparseableRecordValueIsSkippedRatherThanMangled() {
        // "fd00::5:8798" would default to http://fd00::5:8798, whose host is garbage: skip it
        assertEquals("http://real:1", resolveCorralUrl(emptyMap(),
            record("CORRAL_URL=fd00::5:8798\nCORRAL_URL=http://real:1\n")))
        assertEquals("http://127.0.0.1:8798",
            resolveCorralUrl(emptyMap(), record("CORRAL_URL=fd00::5:8798\n")))
        // a BRACKETED IPv6 record is usable and keeps its scheme default
        assertEquals("http://[fd00::5]:8798",
            resolveCorralUrl(emptyMap(), record("CORRAL_URL=[fd00::5]:8798\n")))
    }

    @Test fun aTrailingRootDotHostIsLoopback() {
        assertTrue(isLoopbackHost("localhost."))
        assertTrue(isLoopbackHost("LOCALHOST."))
        assertTrue(isLoopbackHost("[::1]."))
        assertTrue(isLoopbackHost("127.0.0.1."))
    }

    @Test fun anIpv4MappedLoopbackHostIsLoopback() {
        assertTrue(isLoopbackHost("::ffff:127.0.0.1"))
        assertTrue(isLoopbackHost("::FFFF:127.1.2.3"))
        assertTrue(isLoopbackHost("[::ffff:127.0.0.1]"))
        assertTrue(isLoopbackHost("::ffff:0.0.0.0"))
        // the same mapped addresses in their canonical hex spelling
        assertTrue(isLoopbackHost("::ffff:7f00:1"))
        assertTrue(isLoopbackHost("[::ffff:7FFF:FFFF]"))
        assertTrue(isLoopbackHost("::ffff:0:0"))
        // a mapped address outside 127/8 stays remote, as does a malformed mapping
        assertFalse(isLoopbackHost("::ffff:10.0.0.1"))
        assertFalse(isLoopbackHost("::ffff:corral-lab"))
    }

    @Test fun remoteAndUnknownHostsAreNotLoopback() {
        assertFalse(isLoopbackHost(null))
        assertFalse(isLoopbackHost("corral-lab"))
        assertFalse(isLoopbackHost("10.0.0.5"))
    }
}
