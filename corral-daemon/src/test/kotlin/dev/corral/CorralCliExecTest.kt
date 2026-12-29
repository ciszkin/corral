package dev.corral

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.net.ConnectException
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CorralCliExecTest {
    // --- Windows .bat/.cmd launch: pinned on the constructed argv, meaningful on Linux CI too ---

    @Test fun windowsBatchRunsThroughCmd() {
        val argv = commandArgv(
            listOf("adb", "-s", "dev1", "shell", "echo", "hi"),
            windows = true,
            resolve = { "C:\\Users\\me\\bin\\adb.bat" })
        assertEquals(
            listOf("cmd.exe", "/c", "\"\"C:\\Users\\me\\bin\\adb.bat\" -s dev1 shell echo hi\""),
            argv)
    }

    @Test fun windowsSpacedProgramAndSpacedArgumentKeepsBoundary() {
        // One /c command string; the outer pair is what rule 2 strips, so the arg keeps its own
        // quotes and a batch shim's %1 is the whole "-Pmsg=a b", not "-Pmsg=a" plus "b".
        val argv = commandArgv(
            listOf("adb", "-Pmsg=a b"),
            windows = true,
            resolve = { "C:\\Program Files\\x\\adb.bat" })
        assertEquals(
            listOf("cmd.exe", "/c", "\"\"C:\\Program Files\\x\\adb.bat\" \"-Pmsg=a b\"\""),
            argv)
    }

    @Test fun windowsPlainProgramAndSpacedArgumentKeepsBoundary() {
        val argv = commandArgv(
            listOf("adb", "-Pmsg=a b"),
            windows = true,
            resolve = { "C:\\sdk\\adb.bat" })
        assertEquals(
            listOf("cmd.exe", "/c", "\"\"C:\\sdk\\adb.bat\" \"-Pmsg=a b\"\""),
            argv)
    }

    @Test fun windowsPlainProgramAndPlainArgsStayUnquoted() {
        val argv = commandArgv(
            listOf("adb", "-s", "dev1", "shell", "echo", "hi"),
            windows = true,
            resolve = { "C:\\sdk\\adb.bat" })
        assertEquals(
            listOf("cmd.exe", "/c", "\"\"C:\\sdk\\adb.bat\" -s dev1 shell echo hi\""),
            argv)
    }

    @Test fun windowsCmdFileAlsoRunsThroughCmd() {
        val argv = commandArgv(listOf("gradlew", "installDebug"), windows = true,
            resolve = { "C:\\proj\\gradlew.cmd" })
        assertEquals(
            listOf("cmd.exe", "/c", "\"\"C:\\proj\\gradlew.cmd\" installDebug\""),
            argv)
    }

    @Test fun windowsExeRunsDirectly() {
        val argv = commandArgv(listOf("adb", "devices"), windows = true,
            resolve = { "C:\\sdk\\adb.exe" })
        assertEquals(listOf("C:\\sdk\\adb.exe", "devices"), argv)
    }

    @Test fun linuxArgvIsUnchanged() {
        var notified = false
        val argv = commandArgv(listOf("adb", "-s", "dev1", "shell", "echo", "hi"), windows = false,
            resolve = { error("must not resolve on a non-Windows host") },
            onResolved = { notified = true })
        assertEquals(listOf("adb", "-s", "dev1", "shell", "echo", "hi"), argv)
        assertFalse(notified, "the resolver and its callback must not run on a non-Windows host")
    }

    @Test fun commandArgvReportsUnresolvedWindowsProgram() {
        var resolved: Boolean? = null
        commandArgv(listOf("adb", "devices"), windows = true, resolve = { null },
            onResolved = { resolved = it })
        assertEquals(false, resolved)
    }

    @Test fun commandArgvReportsResolvedWindowsProgram() {
        var resolved: Boolean? = null
        commandArgv(listOf("adb", "devices"), windows = true, resolve = { "C:\\sdk\\adb.exe" },
            onResolved = { resolved = it })
        assertEquals(true, resolved)
    }

    // --- launch-failure wording: "not found" and "found but refused" must read apart, and neither
    // --- may reprint the JDK's `Cannot run program "X"` phrase that once read as an unreachable daemon.

    @Test fun notFoundLaunchFailureNamesShimDirectory() {
        val msg = launchFailure("adb", resolved = false, detail = "CreateProcess error=2")
        assertTrue(msg.contains("cannot find adb"), msg)
        assertTrue(msg.contains("%USERPROFILE%\\bin"), msg)
        assertFalse(msg.contains("Cannot run program"), msg)
    }

    @Test fun foundButRefusedLaunchFailureKeepsErrorCode() {
        val msg = launchFailure("adb", resolved = true, detail = "CreateProcess error=2")
        assertTrue(msg.contains("found adb but could not start it"), msg)
        assertTrue(msg.contains("CreateProcess error=2"), msg)
        assertFalse(msg.contains("Cannot run program"), msg)
    }

    @Test fun unknownResolutionLaunchFailureDoesNotClaimFound() {
        val msg = launchFailure("adb", resolved = null, detail = "error=2, No such file or directory")
        assertTrue(msg.contains("could not start adb"), msg)
        assertFalse(msg.contains("found"), msg)
        assertFalse(msg.contains("Cannot run program"), msg)
    }

    @Test fun bareNameResolvesToBatOnPath() {
        val dir = Files.createTempDirectory("corral-path")
        val bat = Files.createFile(dir.resolve("adb.bat"))
        val resolved = resolvePathProgram("adb",
            mapOf("PATH" to dir.toString(), "PATHEXT" to ".EXE;.BAT;.CMD"),
            cwd = Files.createTempDirectory("corral-cwd").toString())
        assertEquals(bat.toString(), resolved)
    }

    @Test fun bareNameWithNoMatchIsNull() {
        val dir = Files.createTempDirectory("corral-path")
        assertEquals(null, resolvePathProgram("adb",
            mapOf("PATH" to dir.toString(), "PATHEXT" to ".EXE;.BAT;.CMD"),
            cwd = Files.createTempDirectory("corral-cwd").toString()))
    }

    @Test fun programResolvesFromCurrentDirectoryBeforePath() {
        // Windows resolves the CWD first; a shim that lives only there is found by cmd.exe.
        val cwd = Files.createTempDirectory("corral-cwd")
        val bat = Files.createFile(cwd.resolve("adb.bat"))
        val path = Files.createTempDirectory("corral-path")
        val resolved = resolvePathProgram("adb",
            mapOf("PATH" to path.toString(), "PATHEXT" to ".EXE;.BAT;.CMD"),
            cwd = cwd.toString())
        assertEquals(bat.toString(), resolved)
    }

    @Test fun currentDirectoryWinsOverPath() {
        val cwd = Files.createTempDirectory("corral-cwd")
        val fromCwd = Files.createFile(cwd.resolve("adb.bat"))
        val path = Files.createTempDirectory("corral-path")
        Files.createFile(path.resolve("adb.bat"))
        val resolved = resolvePathProgram("adb",
            mapOf("PATH" to path.toString(), "PATHEXT" to ".EXE;.BAT;.CMD"),
            cwd = cwd.toString())
        assertEquals(fromCwd.toString(), resolved)
    }

    @Test fun programExistsNowhereDoesNotResolve() {
        assertEquals(null, resolvePathProgram("adb",
            mapOf("PATH" to Files.createTempDirectory("corral-path").toString(), "PATHEXT" to ".EXE;.BAT;.CMD"),
            cwd = Files.createTempDirectory("corral-cwd").toString()))
    }

    @Test fun unresolvedProgramKeepsBareName() {
        // The caller falls back to the bare name when the resolver finds nothing, launching it directly.
        val argv = commandArgv(listOf("adb", "devices"), windows = true, resolve = { null })
        assertEquals(listOf("adb", "devices"), argv)
    }

    // --- doctor: the empty-pool hint reaches the CLI only for a reachable, genuinely empty pool ---

    @Test fun emptyPoolHintOnlyForAnEmptyReachablePool() {
        assertNull(emptyPoolHint(null))
        assertNull(emptyPoolHint(listOf(Device("dev1", "device"))))
        assertEquals(EMPTY_POOL_HINT, emptyPoolHint(emptyList()))
    }

    @Test fun parseAdbServerSocketUnderstandsTcpAndBracketedIpv6() {
        assertEquals(AdbServerTarget("127.0.0.1", 15037), parseAdbServerSocket("tcp:127.0.0.1:15037"))
        assertEquals(AdbServerTarget("::1", 15037), parseAdbServerSocket("tcp:[::1]:15037"))
        assertEquals(AdbServerTarget("localhost", 5037), parseAdbServerSocket("localhost:5037"))
        assertNull(parseAdbServerSocket(null))
        assertNull(parseAdbServerSocket(""))
        assertNull(parseAdbServerSocket("tcp:127.0.0.1"))
        assertNull(parseAdbServerSocket("tcp:127.0.0.1:0"))
    }

    @Test fun adbServerVersionReadsTheRawHostVersionReply() {
        ServerSocket(0).use { server ->
            val responder = Thread {
                server.accept().use { s ->
                    val input = s.getInputStream()
                    val length = input.readNBytes(4).decodeToString().toInt(16)
                    input.readNBytes(length)
                    val out = s.getOutputStream()
                    out.write("OKAY".toByteArray())
                    out.write("0004".toByteArray())
                    out.write("0029".toByteArray())
                    out.flush()
                }
            }
            responder.start()
            assertEquals(41, adbServerVersion(AdbServerTarget("127.0.0.1", server.localPort)))
            responder.join(2_000)
        }
    }

    // --- the lease is handed back however the wrapped command ends ---

    @Test fun leaseReleasedWhenChildFailsToStart() {
        val err = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(err))
        var released = false
        val cmd = listOf("/no/such/corral-program")
        val rc = try {
            runLeased(cmd, true,
                { ProcessBuilder("/no/such/corral-program") }) { released = true }
        } finally {
            System.setErr(original)
        }
        assertEquals(127, rc)
        assertTrue(released, "a start failure must still free the lease")
        val message = err.toString()
        assertTrue(message.contains("corral: found /no/such/corral-program but could not start it"), message)
        assertFalse(message.contains("Cannot run program"), message)
        assertFalse(message.contains("daemon unreachable"), message)
    }

    @Test fun leaseReleasedWhenLaunchRejectsEmbeddedQuote() {
        // allowAmbiguousCommands=false rejects our start-and-end-quoted command in ProcessImpl.start
        // before CreateProcess; that is an IllegalArgumentException, not an IOException. ProcessBuilder
        // is final, so inject the launch-time throw at the build() seam to pin the path without a
        // special JVM flag.
        val err = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(err))
        var released = false
        val cmd = listOf("\"C:\\sdk\\adb.bat\" -s dev1 shell echo hi")
        val rc = try {
            runLeased(cmd, true, {
                throw IllegalArgumentException("Malformed argument has embedded quote: ${cmd.first()}")
            }) { released = true }
        } finally {
            System.setErr(original)
        }
        assertEquals(127, rc)
        assertTrue(released, "a launch rejection must still free the lease")
        val message = err.toString()
        assertTrue(message.contains("corral: found ${cmd.first()} but could not start it"), message)
        assertFalse(message.contains("Cannot run program"), message)
        assertFalse(message.contains("daemon unreachable"), message)
        assertFalse(message.contains("Exception"), "the teaching message, not a stack trace: $message")
    }

    @Test fun leaseReleasedWhenChildExitsNonZero() {
        var released = false
        val rc = runLeased(listOf("sh"), null, { ProcessBuilder("sh", "-c", "exit 7") }) { released = true }
        assertEquals(7, rc)
        assertTrue(released, "a non-zero exit must still free the lease")
    }

    // --- row 42 (review 46 §2): the CLI hands the daemon the pid of the command it started, so a
    // SIGKILLed CLI's lease lives while that command does. ---

    @Test fun runLeasedReportsTheCommandItStarted() {
        var seen: Process? = null
        val rc = runLeased(listOf("sh"), null, { ProcessBuilder("sh", "-c", "exit 3") },
            onStart = { seen = it }) { }
        assertEquals(3, rc)
        assertEquals(3, seen!!.waitFor(), "the reported process is the wrapped command itself")
    }

    @Test fun aFailedPidRegistrationNeverFailsTheCommand() {
        val rc = runLeased(listOf("sh"), null, { ProcessBuilder("sh", "-c", "exit 4") },
            onStart = { error("daemon unreachable") }) { }
        assertEquals(4, rc, "an unreachable daemon must never change the command's own result")
    }

    // --- review 48 §3: the CLI renews while the command runs, so the TTL bounds only a CLI that
    // stopped renewing. The knob and the beat interval are pinned here; the e2e row proves the hold. ---

    @Test fun leaseTtlComesFromTheKnobAndDefaultsTo1800() {
        val silent: (String) -> Unit = {}
        assertEquals(1800, leaseTtlSeconds(null, silent))
        assertEquals(1800, leaseTtlSeconds("", silent))
        assertEquals(1800, leaseTtlSeconds("not-a-number", silent))
        assertEquals(1800, leaseTtlSeconds("0", silent))
        assertEquals(1800, leaseTtlSeconds("-5", silent))
        assertEquals(15, leaseTtlSeconds("15", silent))
        assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("1", silent),
            "a TTL the heartbeat cannot keep up with is raised to the floor, never honoured")
        assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("10", silent),
            "exactly at the floor is honoured")
        assertEquals(MAX_LEASE_TTL_SECONDS, leaseTtlSeconds("86401", silent))
        assertEquals(MAX_LEASE_TTL_SECONDS, leaseTtlSeconds("9223372036854775807", silent),
            "an absurd TTL must be clamped, never overflowed into a negative beat period")
    }

    @Test fun leaseTtlWarnsWhenItReplacesOrClampsTheKnob() {
        val warnings = mutableListOf<String>()
        val collect: (String) -> Unit = { warnings += it }

        assertEquals(1800, leaseTtlSeconds("abc", collect))
        assertEquals(listOf("corral: CORRAL_LEASE_TTL_SECONDS=abc is not a positive integer; using 1800s"),
            warnings)

        warnings.clear()
        assertEquals(1800, leaseTtlSeconds("1.5", collect))
        assertTrue(warnings.single().contains("is not a positive integer"), warnings.toString())

        warnings.clear()
        assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("1", collect))
        assertEquals(listOf("corral: CORRAL_LEASE_TTL_SECONDS=1 is below the 10s floor; using 10s"),
            warnings)

        warnings.clear()
        assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("9", collect))
        assertEquals(listOf("corral: CORRAL_LEASE_TTL_SECONDS=9 is below the 10s floor; using 10s"),
            warnings)

        warnings.clear()
        assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("10", collect))
        assertTrue(warnings.isEmpty(), "exactly at the floor must not warn: $warnings")

        warnings.clear()
        assertEquals(MAX_LEASE_TTL_SECONDS, leaseTtlSeconds("999999", collect))
        assertEquals(listOf("corral: CORRAL_LEASE_TTL_SECONDS=999999 clamped to 86400s (max 86400)"),
            warnings)

        warnings.clear()
        assertEquals(15, leaseTtlSeconds("15", collect))
        assertEquals(1800, leaseTtlSeconds(null, collect))
        assertTrue(warnings.isEmpty(), "a valid knob and an unset knob stay silent: $warnings")
    }

    @Test fun productionWarnSinkPrintsEachDistinctWarningOncePerProcess() {
        val err = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(err))
        try {
            assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("3"))
            assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("3"),
                "the production sink must suppress the same warning in one process")
            assertEquals(MIN_LEASE_TTL_SECONDS, leaseTtlSeconds("4"),
                "a different warning must not be suppressed by the first")
        } finally {
            System.setErr(original)
        }
        val lines = err.toString().lines()
        assertEquals(1, lines.count { it == "corral: CORRAL_LEASE_TTL_SECONDS=3 is below the 10s floor; using 10s" },
            "the same warning must be printed once per process: $lines")
        assertEquals(1, lines.count { it == "corral: CORRAL_LEASE_TTL_SECONDS=4 is below the 10s floor; using 10s" },
            "a different warning must still be printed: $lines")
    }

    @Test fun heartbeatBeatsEveryThirdOfTheTtlAndNeverFasterThanASecond() {
        assertEquals(600_000, heartbeatMillis(1800))
        assertEquals(5_000, heartbeatMillis(15))
        assertEquals(1_000, heartbeatMillis(3))
        assertEquals(1_000, heartbeatMillis(1))
        assertEquals(28_800_000, heartbeatMillis(MAX_LEASE_TTL_SECONDS))
    }

    @Test fun aDeviceHostHoldsAShortRenewableTtl() {
        // A remote CLI cannot free a SIGKILLed lease, so a device host's child hold is shortened to
        // 5 minutes and beaten every minute. A local host install keeps the requested TTL.
        assertEquals(REMOTE_HOLDING_TTL_SECONDS, holdingTtlSeconds(1800, deviceHost = true))
        assertEquals(120, holdingTtlSeconds(120, deviceHost = true))
        assertEquals(1800, holdingTtlSeconds(1800, deviceHost = false))
        assertEquals(REMOTE_HOLDING_HEARTBEAT_MILLIS, holdingHeartbeatMillis(300, deviceHost = true))
        assertEquals(60_000, holdingHeartbeatMillis(180, deviceHost = true))
        assertEquals(600_000, holdingHeartbeatMillis(1800, deviceHost = false))
    }

    @Test fun theDeviceHostHoldClampIsAnnouncedOnceAndOnlyWhenItBites() {
        // A requested 1800 s hold is cut to 300 s on a device host: say so, with the beat, instead
        // of silently shortening what the operator asked for.
        assertEquals(
            "corral: device-host hold clamped to 300s; renewed every 60s while the command runs",
            holdingTtlNotice(1800, holdingTtlSeconds(1800, deviceHost = true),
                holdingHeartbeatMillis(300, deviceHost = true)))
        // Nothing is cut: no line. The host-install path never clamps.
        assertNull(holdingTtlNotice(300, holdingTtlSeconds(300, deviceHost = true),
            holdingHeartbeatMillis(300, deviceHost = true)))
        assertNull(holdingTtlNotice(120, holdingTtlSeconds(120, deviceHost = true),
            holdingHeartbeatMillis(120, deviceHost = true)))
        assertNull(holdingTtlNotice(1800, holdingTtlSeconds(1800, deviceHost = false),
            holdingHeartbeatMillis(1800, deviceHost = false)))
    }

    @Test fun doctorAgreesWithTheGateOnADeviceHost() {
        val record = "/home/agent/.config/corral/url"
        // Loopback record, no socket: the gate refuses (fix A) and doctor must fail too.
        val refused = doctorAdbVerdict(
            decide("http://127.0.0.1:8798", null, clientMode = true, recordPath = record), null, record)
        assertTrue(refused.fail, "loopback record with no socket must fail like the gate")
        assertTrue(refused.line!!.startsWith("adb server: FAIL"), refused.line!!)
        assertNull(refused.probe)

        // Remote record, no socket: the gate DERIVES, so doctor must not fail — it probes the same
        // derived socket (this was the review's "doctor stricter than gate" case).
        val derived = doctorAdbVerdict(
            decide("http://corral-lab:8798", null, clientMode = true), null, record)
        assertFalse(derived.fail, "a remote record with no socket is derived by the gate")
        assertEquals("tcp:corral-lab:5037", derived.probe)

        // Wrong socket against a remote URL: the gate refuses, doctor fails with the same sentence.
        val wrong = doctorAdbVerdict(
            decide("http://corral-lab:8798", "tcp:other:5037", clientMode = true), "tcp:other:5037", record)
        assertTrue(wrong.fail)
        assertTrue("does not point at the daemon host" in wrong.line!!, wrong.line!!)

        // Tunnel record with a non-tcp socket: the gate uses it verbatim, so doctor only warns.
        val used = doctorAdbVerdict(
            decide("http://127.0.0.1:8798", "localabstract:adb", clientMode = true), "localabstract:adb", record)
        assertFalse(used.fail, "the gate passes this socket through, so doctor may not fail it")
        assertNull(used.probe)
        // Both unparseable-socket paths now print the same shared sentence.
        assertEquals(unparseableSocketWarning("localabstract:adb"), used.line)
        assertEquals(
            unparseableSocketWarning("tcp:not-a-port"),
            "adb server: warning - ADB_SERVER_SOCKET (tcp:not-a-port) is not a tcp:host:port socket; adb will try it verbatim")

        // Review 56: an env URL equal to the loopback record carries the record's socket, so doctor
        // probes the tunnel instead of printing nothing.
        val envEqual = doctorAdbVerdict(
            decide("http://127.0.0.1:18798", "tcp:127.0.0.1:15037", clientMode = true),
            "tcp:127.0.0.1:15037", record)
        assertFalse(envEqual.fail, "the equal env URL must use the record's socket like the record alone")
        assertEquals("tcp:127.0.0.1:15037", envEqual.probe)
        // ...while an env loopback URL differing from the record has no socket and FAILs. The gate's
        // refusal names the override (review 57); doctor keeps its compact no-socket verdict.
        val mismatchDecision = decide("http://127.0.0.1:18999", null, clientMode = true,
            recordPath = record, recordUrl = "http://127.0.0.1:18798")
        val mismatch = doctorAdbVerdict(mismatchDecision, null, record)
        assertTrue(mismatch.fail, "a mismatched loopback env URL must fail like the record-only case")
        assertTrue(mismatch.line!!.startsWith("adb server: FAIL"), mismatch.line!!)
        assertEquals(deviceHostSocketMissingLine(record), mismatch.line)
        assertTrue("CORRAL_URL (http://127.0.0.1:18999) differs from the record's " +
            "(http://127.0.0.1:18798)" in (mismatchDecision as AdbServerDecision.Refuse).message)
        assertNull(mismatch.probe)
    }

    @Test fun doctorDeviceHostMessagesDoNotPointAtADaemon() {
        // (i) no local shim: say where adb actually goes, never "fix CORRAL_ADB"
        val shim = deviceHostShimMissingLine("tcp:127.0.0.1:15037")
        assertTrue("no local SDK platform-tools/adb" in shim, shim)
        assertTrue("ADB_SERVER_SOCKET=tcp:127.0.0.1:15037" in shim, shim)
        assertFalse("CORRAL_ADB" in shim, shim)
        // (ii) no socket anywhere is a FAIL: the CLI and wrapper refuse in the same state
        val socket = deviceHostSocketMissingLine("/home/agent/.config/corral/url")
        assertTrue(socket.startsWith("adb server: FAIL"), socket)
        assertTrue("/home/agent/.config/corral/url" in socket, socket)
    }

    @Test fun stopReturnsPromptlyEvenWhenAnInterruptedBeatClearsTheFlag() {
        // Model the real renew: renewLease's own runCatching swallows InterruptedException, so the
        // interrupt flag is cleared and only the stopped state can end the loop. A stop that relies
        // on the flag alone would hang here; the bounded join is asserted from a side thread so a
        // regression fails instead of hanging the test JVM.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val beats = AtomicInteger(0)
        val heartbeat = LeaseHeartbeat(1) {
            beats.incrementAndGet()
            entered.countDown()
            try { release.await() } catch (_: InterruptedException) { /* the CLI's renew does this */ }
        }
        heartbeat.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS), "the first beat must start within 2 s")
        val stopper = Thread({ heartbeat.stop() }, "test-heartbeat-stop").apply {
            isDaemon = true
            start()
        }
        stopper.join(2_500)
        assertFalse(stopper.isAlive, "stop() must return within its bounded join")
        assertFalse(heartbeat.isRunning(), "the beat thread must be gone when stop() returns")
        val beatsAtStop = beats.get()
        release.countDown()
        assertEquals(beatsAtStop, beats.get(), "no beat may start after stop() returned")
    }

    @Test fun aFailedHeartbeatNeverFailsTheCommand() {
        val heartbeat = LeaseHeartbeat(1) { error("daemon unreachable") }
        val rc = runLeased(listOf("sh"), null, { ProcessBuilder("sh", "-c", "sleep 1.2; exit 5") },
            heartbeat = heartbeat) { }
        assertEquals(5, rc, "a failed beat must never change the command's own result")
    }

    // --- review 45 §4: a signal sent to the CLI's pid alone must not leave the command running ---
    // (Ctrl-C and GNU `timeout` already signal the whole group; a supervisor's `kill <pid>` does not.)

    @Test fun stopChildTreeStopsTheCommandAndItsChildren() {
        val proc = ProcessBuilder("sh", "-c", "sleep 300 & wait").start()
        val descendants = waitForDescendants(proc)
        assertTrue(descendants.isNotEmpty(), "the shell must have a running child to stop")
        assertTrue(stopChildTree(proc, graceMillis = 500))
        assertFalse(proc.isAlive, "the wrapped command itself must be stopped")
        assertTrue(descendants.none { it.isAlive }, "every descendant must be stopped too")
    }

    @Test fun stopChildTreeForcesWhatIgnoresTerm() {
        // `trap '' TERM` also leaves every exec'd child ignoring it, so only the forcible step ends this.
        val proc = ProcessBuilder("sh", "-c", "trap '' TERM; sleep 300 & wait").start()
        val descendants = waitForDescendants(proc)
        assertTrue(descendants.isNotEmpty(), "the shell must have a running child to stop")
        assertTrue(stopChildTree(proc, graceMillis = 300))
        assertFalse(proc.isAlive, "the shell ignored TERM and must still be stopped")
        assertTrue(descendants.none { it.isAlive }, "the ignoring child must still be stopped too")
    }

    @Test fun stopChildTreeDoesNothingWhenTheCommandAlreadyFinished() {
        val proc = ProcessBuilder("sh", "-c", "exit 0").start()
        proc.waitFor()
        assertFalse(stopChildTree(proc), "a reaped command is not killed again on the normal path")
    }

    private fun waitForDescendants(proc: Process): List<ProcessHandle> {
        repeat(100) {
            val d = proc.toHandle().descendants().toList()
            if (d.isNotEmpty()) return d
            Thread.sleep(20)
        }
        return emptyList()
    }

    // --- row 38: `lease`'s own flags are checked BEFORE a device is claimed, and its busy answer is
    // --- the friendly line (holders + the queueing form), never the raw server JSON.

    @Test fun leaseArgsSplitTimeoutAndCommand() {
        val a = parseLeaseArgs(listOf("--timeout", "30", "--", "sh", "-c", "echo hi"))!!
        assertEquals(30L, a.timeoutSeconds)
        assertFalse(a.all)
        assertEquals(listOf("sh", "-c", "echo hi"), a.cmd)
    }

    @Test fun leaseArgsAcceptEqualsTimeoutAndLegacyAll() {
        val eq = parseLeaseArgs(listOf("--timeout=45", "--", "true"))!!
        assertEquals(45L, eq.timeoutSeconds)
        val legacy = parseLeaseArgs(listOf("--all", "echo", "hi"))!!
        assertTrue(legacy.all)
        assertEquals(listOf("echo", "hi"), legacy.cmd)
    }

    @Test fun leaseArgsLeaveOptionsAfterTheSeparatorToTheCommand() {
        val a = parseLeaseArgs(listOf("--timeout", "5", "--", "sh", "-c", "--timeout 9"))!!
        assertEquals(listOf("sh", "-c", "--timeout 9"), a.cmd)
    }

    @Test fun leaseArgsRejectUnknownFlagsBeforeTheSeparator() {
        // the review's repro: `--modle` used to be claimed a device and run as the program (rc 127)
        assertNull(parseLeaseArgs(listOf("--modle", "X", "--", "echo", "hi")))
        assertNull(parseLeaseArgs(listOf("-x", "--", "echo", "hi")))
    }

    @Test fun leaseArgsRejectBadTimeoutAndAllPlusQueue() {
        assertNull(parseLeaseArgs(listOf("--timeout", "--", "true")))
        assertNull(parseLeaseArgs(listOf("--timeout", "soon", "--", "true")))
        assertNull(parseLeaseArgs(listOf("--all", "--timeout", "30", "--", "true")))
    }

    @Test fun leaseArgsRejectNegativeTimeouts() {
        // `--timeout -5` used to read as "don't wait" and fail as busy; it is a usage error (rc 2).
        assertNull(parseLeaseArgs(listOf("--timeout", "-5", "--", "true")))
        assertNull(parseLeaseArgs(listOf("--timeout=-5", "--", "true")))
    }

    @Test fun leaseBusyLineNamesHoldersAndTheQueueingForm() {
        val line = busyLine(Selector(serial = "devA"),
            """{"busy":[{"serial":"devA","owner":"alice","ttlLeft":1798}],"matching":2,"timedOut":false}""")
        assertTrue("devA by alice" in line, line)
        assertTrue("corral lease --timeout S -- <cmd>" in line, line)
        assertFalse(line.contains("\"busy\""), "must not reprint the server JSON: $line")
        assertFalse(line.contains("{"), "must not reprint the server JSON: $line")
    }

    @Test fun leaseBusyLineNamesTheBootingQueueFormAndAnEmptyMatch() {
        val booting = busyLine(Selector(transport = "emulator"),
            """{"busy":[],"matching":1,"timedOut":false,"booting":1}""")
        assertTrue("1 emulator(s) booting" in booting, booting)
        assertTrue("corral lease --timeout S --type emulator -- <cmd>" in booting, booting)
        assertEquals("corral: no connected device matches [model=Nope]",
            busyLine(Selector(model = "Nope"), """{"busy":[],"matching":0}"""))
    }

    @Test fun leaseBusyLineToleratesAnUnexpectedBody() {
        val line = busyLine(Selector(), "<html>proxy error</html>")
        assertTrue("no free device matches" in line, line)
    }

    // --- row 33 F7: the doctor's unreachable-daemon hint names the platform's own supervisor ------

    @Test fun daemonDownHintIsPlatformAppropriate() {
        val posix = daemonDownHint(windows = false)
        assertTrue("systemctl --user status corral" in posix, posix)
        assertFalse("schtasks" in posix, "POSIX hint must not name the Windows task: $posix")
        val win = daemonDownHint(windows = true)
        assertTrue("schtasks /query /tn CorralDaemon" in win, win)
        assertTrue("CorralDaemon" in win, win)
        assertTrue("daemon.log" in win, "Windows hint must name the daemon log: $win")
        assertFalse("systemctl" in win, "Windows hint must not name systemd: $win")
    }

    @Test fun daemonDownHintWindowsDerivesTheLogPathFromTheDaemonHome() {
        val home = Path.of(System.getProperty("java.io.tmpdir"), "corral-home-hint-test")
        val hint = daemonDownHint(windows = true, home = home)
        val expected = home.resolve(".corral").resolve("daemon.log").toString()
        assertTrue(expected in hint, "custom --home install must name its own log path: $hint")
        assertFalse("%USERPROFILE%" in hint, "the hint must not hardcode %USERPROFILE%: $hint")
        val defaultHint = daemonDownHint(windows = true)
        val defaultExpected = Path.of(System.getProperty("user.home"), ".corral", "daemon.log").toString()
        assertTrue(defaultExpected in defaultHint, defaultHint)
        assertFalse("%USERPROFILE%" in defaultHint, defaultHint)
    }

    @Test fun daemonDownHintOnADeviceHostPointsAtTheTunnel() {
        // no daemon runs on a device host: naming systemd/schtasks is a dead end there. The daemon
        // lives on the DAEMON host (CUTOVER.md's term), so the hint must not call this machine the
        // daemon's home.
        val hint = daemonDownHint(windows = false, deviceHost = true)
        assertTrue("daemon host" in hint, hint)
        assertTrue("not this device host" in hint, hint)
        assertTrue("tunnel/transport" in hint, hint)
        assertFalse("the daemon runs on the device host" in hint, hint)
        assertFalse("systemctl" in hint, "a device-host hint must not name systemd: $hint")
        assertFalse("schtasks" in hint, "a device-host hint must not name the Windows task: $hint")
        // the device-host hint wins on either platform; host installs keep their platform hint
        assertEquals(hint, daemonDownHint(windows = true, deviceHost = true))
        assertEquals(daemonDownHint(windows = false), daemonDownHint(windows = false, deviceHost = false))
    }

    // --- A8 row 92: a just-restarted daemon refuses connections for ~2 s; the first call waits,
    // --- then a still-absent daemon fails with the real cause instead of the JDK's `(null)`.

    @Test fun startupGraceRetriesOnlyARefusedConnection() {
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val result = retryWhileConnecting(
            delaysMs = listOf(10L, 20L),
            sleep = { sleeps += it },
        ) {
            attempts++
            if (attempts < 3) throw ConnectException() else "ok"
        }

        assertEquals("ok", result)
        assertEquals(3, attempts)
        assertEquals(listOf(10L, 20L), sleeps)
    }

    @Test fun startupGraceGivesUpAfterItsBudgetAndKeepsTheRefusal() {
        val sleeps = mutableListOf<Long>()
        val e = assertFailsWith<ConnectException> {
            retryWhileConnecting(delaysMs = listOf(1L, 2L), sleep = { sleeps += it }) {
                throw ConnectException()
            }
        }
        assertNull(e.message, "the JDK's refusal carries no message; the caller must name it")
        assertEquals(listOf(1L, 2L), sleeps, "three attempts, two backoffs")
    }

    @Test fun startupGraceNeverRetriesATimeoutOrARealFailure() {
        val sleeps = mutableListOf<Long>()
        val e = assertFailsWith<IOException> {
            retryWhileConnecting(delaysMs = listOf(1L), sleep = { sleeps += it }) {
                throw IOException("boom")
            }
        }
        assertEquals("boom", e.message)
        assertTrue(sleeps.isEmpty(), "only a refused connection may spend the startup budget")
        assertFalse(isConnectionRefused(IOException("boom")))
    }

    @Test fun refusedConnectionReadsAsAReasonNotAsNull() {
        assertEquals("connection refused", unreachableDetail(ConnectException()))
        assertEquals("boom", unreachableDetail(IOException("boom")))
        assertTrue(isConnectionRefused(ConnectException()))
        assertTrue(isConnectionRefused(IOException("wrapper", ConnectException())))
    }
}
