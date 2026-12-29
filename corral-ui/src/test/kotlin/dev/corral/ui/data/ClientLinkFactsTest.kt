package dev.corral.ui.data

import dev.corral.ui.app.Role
import dev.corral.ui.config.versionMismatchHint
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientLinkFactsTest {

    private fun snapshot(
        doctor: String,
        record: RecordFact = RecordFact.Absent,
        daemon: ProbeOutcome? = null,
        hint: String? = null,
    ) = clientLinkLines(record, Result.success(doctor), daemon, hint)

    private fun ClientLinkSnapshot.only(key: ClientLinkKey): ClientLinkLine =
        lines.single { it.key == key }

    @Test fun tunnelUpSocketDownKeepsTwoDistinctLines() {
        val socket = "adb server: FAIL - unreachable at tcp:127.0.0.1:15037 (Connection refused)"
        val snapshot = snapshot("daemon: ok (http://lab:8798, 3 device(s))\n$socket")

        assertEquals(ClientLinkStatus.OK, snapshot.only(ClientLinkKey.DAEMON).status)
        assertEquals(ClientLinkStatus.FAIL, snapshot.only(ClientLinkKey.SOCKET_REACH).status)
        assertEquals(socket, snapshot.only(ClientLinkKey.SOCKET_REACH).detail)
        assertFalse(snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_UNREACHABLE })
        assertFalse(snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_TIMEOUT })
        assertTrue(snapshot.lines.any { it.copy == ClientLinkCopy.HINT_SOCKET_REACH })
    }

    @Test fun noSocketFromDoctorStaysItsOwnLine() {
        val text = "adb server: FAIL - no ADB_SERVER_SOCKET " +
            "(set it, or add ADB_SERVER_SOCKET=tcp:<host>:<port> to ~/.config/corral/url)"
        val snapshot = snapshot(text)

        val socket = snapshot.lines.filter {
            it.key == ClientLinkKey.SOCKET_SOURCE || it.key == ClientLinkKey.SOCKET_REACH
        }
        assertEquals(1, socket.size)
        assertEquals(ClientLinkKey.SOCKET_SOURCE, socket.single().key)
        assertEquals(ClientLinkStatus.FAIL, socket.single().status)
        assertEquals(text, socket.single().detail)
        assertTrue(snapshot.lines.any { it.copy == ClientLinkCopy.HINT_NO_SOCKET })
    }

    @Test fun adbVersionLineIsVerbatim() {
        val text = "adb server: ok (127.0.0.1:15037, version 41)"

        val snapshot = snapshot(text)

        assertEquals(text, snapshot.only(ClientLinkKey.SOCKET_REACH).detail)
        assertEquals(ClientLinkStatus.OK, snapshot.only(ClientLinkKey.SOCKET_REACH).status)
    }

    @Test fun unavailableDoctorReportsOneHonestLine() {
        val snapshot = clientLinkLines(
            RecordFact.Absent, Result.failure(IllegalStateException("corral doctor is not installed")), null, null,
        )

        assertFalse(snapshot.available)
        assertEquals(ClientLinkStatus.INFO, snapshot.only(ClientLinkKey.LINK).status)
        assertEquals(ClientLinkCopy.UNAVAILABLE, snapshot.only(ClientLinkKey.LINK).copy)
        assertTrue(snapshot.lines.any { it.copy == ClientLinkCopy.HINT_UNAVAILABLE })
        assertFalse(snapshot.lines.any { it.status == ClientLinkStatus.FAIL }, "a missing CLI is not proof of a broken link")
    }

    @Test fun recordParseResultIsPassedThrough() {
        val usable = snapshot("", record = RecordFact.Usable("lab:8798"))
        assertEquals(ClientLinkStatus.INFO, usable.only(ClientLinkKey.RECORD).status)
        assertEquals(ClientLinkCopy.RECORD_PARSED, usable.only(ClientLinkKey.RECORD).copy)

        val unusable = snapshot("", record = RecordFact.Unusable)
        assertEquals(ClientLinkStatus.WARN, unusable.only(ClientLinkKey.RECORD).status)
        assertEquals(ClientLinkCopy.RECORD_UNPARSED, unusable.only(ClientLinkKey.RECORD).copy)
        assertTrue(unusable.lines.any { it.copy == ClientLinkCopy.HINT_RECORD })

        assertTrue(snapshot("").lines.none { it.key == ClientLinkKey.RECORD })
    }

    @Test fun theRecordFactDoesNotDependOnWhichUrlSourceWon() {
        // The env URL may be unusable while the record itself is fine; the row must still say so.
        val snapshot = snapshot("daemon: FAIL - unreachable at http://fd00::5:8798", record = RecordFact.Usable("lab:8798"))
        assertEquals(ClientLinkStatus.INFO, snapshot.only(ClientLinkKey.RECORD).status)
        assertEquals(ClientLinkStatus.FAIL, snapshot.only(ClientLinkKey.DAEMON).status)
    }

    @Test fun theProbeOwnsTheSingleDaemonLineAndCarriesTheVersion() {
        val snapshot = snapshot(
            "daemon: ok (http://lab:8798, 2 device(s))",
            daemon = ProbeOutcome.DaemonOk("0.1.9"),
        )

        val daemon = snapshot.lines.filter { it.key == ClientLinkKey.DAEMON }
        assertEquals(1, daemon.size)
        assertEquals(ClientLinkStatus.OK, daemon.single().status)
        assertEquals(ClientLinkCopy.DAEMON_REACHABLE, daemon.single().copy)
        assertEquals("0.1.9", daemon.single().copyArg)
    }

    @Test fun hostGuard403IsItsOwnLine() {
        val snapshot = snapshot(
            "",
            daemon = ProbeOutcome.DaemonFailed("HTTP 403 — the daemon refused the request", hostGuard = true),
        )

        val daemon = snapshot.only(ClientLinkKey.DAEMON)
        assertEquals(ClientLinkStatus.FAIL, daemon.status)
        assertEquals(ClientLinkCopy.DAEMON_HOST_GUARD, daemon.copy)
        assertTrue(snapshot.lines.any { it.copy == ClientLinkCopy.HINT_HOST_GUARD })
        assertFalse(snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_UNREACHABLE })
    }

    @Test fun other403IsNotHostGuard() {
        val snapshot = snapshot(
            "",
            daemon = ProbeOutcome.DaemonFailed("HTTP 403 — the daemon refused the request"),
        )

        assertEquals(ClientLinkCopy.DAEMON_UNREACHABLE, snapshot.only(ClientLinkKey.DAEMON).copy)
        assertFalse(snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_HOST_GUARD })
        assertTrue(snapshot.lines.any { it.copy == ClientLinkCopy.HINT_UNREACHABLE })
    }

    /** F3: a screenshot-policy 403 gets the policy line, never "the daemon did not answer". */
    @Test fun screenshotPolicy403SelectsThePolicyLine() {
        val snapshot = snapshot(
            "",
            daemon = ProbeOutcome.DaemonFailed(
                "HTTP 403 — the daemon refused the request",
                screenshotPolicy = true,
            ),
        )

        val daemon = snapshot.only(ClientLinkKey.DAEMON)
        assertEquals(ClientLinkStatus.FAIL, daemon.status)
        assertEquals(ClientLinkCopy.DAEMON_SCREENSHOT_POLICY, daemon.copy)
        assertFalse(snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_UNREACHABLE })
        assertFalse(snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_HOST_GUARD })
        assertFalse(snapshot.lines.any { it.copy == ClientLinkCopy.HINT_UNREACHABLE })
    }

    @Test fun versionSkewUsesExistingHint() {
        val hint = assertNotNull(versionMismatchHint("0.1.8", "0.1.9", Role.HOST))

        val skewed = snapshot("daemon: ok", hint = hint)
        assertEquals(ClientLinkStatus.WARN, skewed.only(ClientLinkKey.VERSION).status)
        assertEquals(hint, skewed.only(ClientLinkKey.VERSION).detail)

        assertTrue(snapshot("daemon: ok").lines.none { it.key == ClientLinkKey.VERSION })
    }

    @Test fun unknownDoctorLinesArePreservedVerbatim() {
        val snapshot = snapshot("update: current\nsomething new: 7")

        assertEquals(2, snapshot.lines.count { it.key == ClientLinkKey.NOTE })
        assertEquals("something new: 7", snapshot.lines.last().detail)
    }

    @Test fun eachFailureGetsItsOwnRow() {
        val snapshot = snapshot(
            "daemon: ok\nadb server: FAIL - unreachable at tcp:127.0.0.1:15037 (Connection refused)",
            record = RecordFact.Unusable,
            daemon = ProbeOutcome.DaemonFailed("HTTP 500"),
            hint = "console v0.1.8 differs from daemon v0.1.9",
        )

        val keys = snapshot.lines.map { it.key }
        assertEquals(1, keys.count { it == ClientLinkKey.RECORD })
        assertEquals(1, keys.count { it == ClientLinkKey.SOCKET_REACH })
        assertEquals(1, keys.count { it == ClientLinkKey.DAEMON })
        assertEquals(1, keys.count { it == ClientLinkKey.VERSION })
        assertTrue(keys.count { it == ClientLinkKey.HINT } >= 2, "each failure keeps its own next step")
        assertTrue(
            snapshot.lines.none { it.detail.contains("Next step") },
            "no advice is folded into a fact's verbatim detail",
        )
    }

    @Test fun consoleAuthoredLinesCarryNoSocketTarget() {
        val snapshot = snapshot(
            "adb server: ok (127.0.0.1:15037, version 41)",
            record = RecordFact.Usable("lab:8798"),
            daemon = ProbeOutcome.DaemonOk("0.1.9"),
        )

        snapshot.lines.filter { it.copy != null }.forEach { line ->
            assertEquals("", line.detail, "authored line ${line.key}/${line.copy} must not carry raw detail")
            assertFalse(line.copyArg.contains("tcp:"), "no socket target in authored copy")
        }
    }

    @Test fun theInstalledCliIsFoundThroughCorralJarOrTheHomeInstall() {
        val jar = createTempDirectory("cli").resolve("corral-daemon-all.jar")
        Files.writeString(jar, "x")

        val command = assertNotNull(
            installedDoctorCommand(
                mapOf("CORRAL_JAR" to jar.toString()),
                home = createTempDirectory("home").toString(),
                javaHome = createTempDirectory("jdk").toString(),
                windows = false,
            ),
        )
        assertEquals(jar.toString(), command[2])
        assertEquals("dev.corral.CorralCli", command[3])
        assertEquals("doctor", command[4])
        assertTrue(command[0].endsWith("java"), command[0])

        val missing = installedDoctorCommand(
            emptyMap(), home = createTempDirectory("home").toString(), javaHome = "/jdk",
        )
        assertNull(missing, "no installed jar means no process to run")
    }

    @Test fun theSourceRunsTheInjectedRunner() = runTest {
        val source = CliDoctorClientLinkSource(command = { listOf("java") }, runner = { Result.success("daemon: ok") })
        assertEquals("daemon: ok", source.read().getOrThrow())

        val failed = CliDoctorClientLinkSource(
            command = { listOf("java") },
            runner = { Result.failure(IllegalStateException("no jar")) },
        )
        assertTrue(failed.read().isFailure)
        assertTrue(runInstalledDoctor(null).isFailure, "a missing command never spawns anything")
    }
}
