package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Test-only fake executables that are native to the running host (row 113).
 *
 * POSIX gets a `#!/usr/bin/env bash` script with the executable bit; Windows gets a CRLF `.bat`
 * written only with cmd built-ins (plus PowerShell where a pid is genuinely needed), so the same
 * test body spawns a real process on both hosts. A `.bat` is never started directly: production
 * argv goes through `commandArgv`, which wraps `.bat`/`.cmd` in `cmd.exe /c`.
 */
internal object TestBinaries {
    enum class AvdBehavior { STAY_ALIVE, EXIT_AFTER_1S, EXIT_AFTER_2S, EXIT_NOW_0, DIE_IMMEDIATELY_1 }

    fun dir(prefix: String = "fake"): Path = createTempDirectory(prefix)

    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun batq(s: String): String = "\"" + s + "\""

    private fun writeFake(dir: Path, base: String, posix: String, batch: String): Path {
        val p = dir.resolve(if (isWindows) "$base.bat" else base)
        if (isWindows) {
            val body = batch.trimIndent().trim().replace("\r\n", "\n").replace("\n", "\r\n")
            Files.writeString(p, "@echo off\r\n$body\r\n")
        } else {
            Files.writeString(p, "#!/usr/bin/env bash\n${posix.trimIndent().trim()}\n")
        }
        p.toFile().setExecutable(true)
        return p
    }

    /** An existing file the production resolver accepts as executable (resolution-order tests only). */
    fun executable(p: Path): Path {
        Files.writeString(p, "#!/usr/bin/env bash\nexit 0\n")
        p.toFile().setExecutable(true)
        return p
    }

    /** No-op fake that exits 0. */
    fun noop(dir: Path = dir(), base: String = "fake-adb"): Path =
        writeFake(dir, base, posix = "exit 0", batch = "exit /b 0")

    /**
     * Fake adb that appends its argv (`$*` / `%*`) to [log]. With [failSerial], an invocation for
     * that serial writes [failStderr] to stderr and exits 3 like the real emu-kill failure.
     */
    fun loggingAdb(
        dir: Path = dir(),
        log: Path,
        base: String = "fake-adb",
        failSerial: String? = null,
        failStderr: String = "no emu",
    ): Path {
        val posix = buildString {
            appendLine("echo \"\$*\" >> ${shq(log.toString())}")
            if (failSerial != null)
                appendLine("if [ \"\$2\" = ${shq(failSerial)} ]; then echo ${shq(failStderr)} >&2; exit 3; fi")
            appendLine("exit 0")
        }
        val batch = buildString {
            appendLine(">>${batq(log.toString())} echo %*")
            if (failSerial != null) {
                appendLine("if \"%~2\"==${batq(failSerial)} goto fail")
                appendLine("exit /b 0")
                appendLine(":fail")
                appendLine("echo $failStderr 1>&2")
                appendLine("exit /b 3")
            } else {
                appendLine("exit /b 0")
            }
        }
        return writeFake(dir, base, posix, batch)
    }

    /** Fake adb for screencap captures: optional argv log, then exact [screen] bytes on stdout. */
    fun screenAdb(
        dir: Path = dir(),
        base: String = "fake-adb",
        log: Path? = null,
        screen: String = "fake-screen",
    ): Path {
        val posix = buildString {
            if (log != null) appendLine("echo \"\$*\" >> ${shq(log.toString())}")
            appendLine("printf '%s' ${shq(screen)}")
        }
        val batch = buildString {
            if (log != null) appendLine(">>${batq(log.toString())} echo %*")
            appendLine("<nul set /p \"=$screen\"")
            appendLine("exit /b 0")
        }
        return writeFake(dir, base, posix, batch)
    }

    /** Fake adb that writes [stderr] to stderr and exits with [exit]. */
    fun failingAdb(
        dir: Path = dir(),
        base: String = "fake-adb",
        stderr: String = "boom",
        exit: Int = 3,
    ): Path = writeFake(dir, base,
        posix = "echo ${shq(stderr)} >&2\nexit $exit",
        batch = "echo $stderr 1>&2\nexit /b $exit")

    /** Fake adb that blocks on its first call after touching [marker]; later calls print fake-screen. */
    fun blockingScreenAdb(dir: Path = dir(), marker: Path, base: String = "fake-adb"): Path {
        val posix = """
            if [ ! -f ${shq(marker.toString())} ]; then
              touch ${shq(marker.toString())}
              exec sleep 30
            fi
            printf 'fake-screen'
        """.trimIndent()
        val batch = """
            if exist ${batq(marker.toString())} goto screen
            echo started>${batq(marker.toString())}
            pause >nul
            :screen
            <nul set /p "=fake-screen"
            exit /b 0
        """.trimIndent()
        return writeFake(dir, base, posix, batch)
    }

    /**
     * Fake emulator: `-list-avds` prints [listAvds] (or blocks on [listPause] until destroyed) and
     * exits [listExit]; `-avd` optionally records [marker]/[argvFile]/[pidFile], then follows [avd].
     * [argvFile] gets the argument lines without the program name ([argvCount] lines).
     */
    fun emulator(
        dir: Path = dir(),
        base: String = "emulator",
        listAvds: String = "Pixel6AVD\nSmallAVD\n",
        listExit: Int = 0,
        listPause: Boolean = false,
        avd: AvdBehavior = AvdBehavior.EXIT_AFTER_2S,
        dieMessage: String = "x86_64 emulation requires hardware acceleration",
        marker: Path? = null,
        argvFile: Path? = null,
        argvCount: Int = 4,
        pidFile: Path? = null,
    ): Path {
        val avdLines = listAvds.split('\n').filter { it.isNotEmpty() }
        val posix = buildString {
            appendLine("case \"\$1\" in")
            appendLine("  -list-avds)")
            if (listPause) {
                appendLine("    exec sleep 30")
            } else {
                if (avdLines.isNotEmpty()) appendLine("    printf '%s\\n' " + avdLines.joinToString(" ") { shq(it) })
                appendLine("    exit $listExit")
            }
            appendLine("    ;;")
            appendLine("  -avd)")
            if (marker != null) appendLine("    echo started > ${shq(marker.toString())}")
            if (argvFile != null) appendLine("    printf '%s\\n' \"\$@\" > ${shq(argvFile.toString())}")
            if (pidFile != null) appendLine("    echo \$\$ > ${shq(pidFile.toString())}")
            when (avd) {
                AvdBehavior.STAY_ALIVE -> appendLine("    exec sleep 300")
                AvdBehavior.EXIT_AFTER_1S -> appendLine("    exec sleep 1")
                AvdBehavior.EXIT_AFTER_2S -> appendLine("    exec sleep 2")
                AvdBehavior.EXIT_NOW_0 -> appendLine("    exit 0")
                AvdBehavior.DIE_IMMEDIATELY_1 -> {
                    appendLine("    echo ${shq(dieMessage)} >&2")
                    appendLine("    exit 1")
                }
            }
            appendLine("    ;;")
            appendLine("  *) exit 0 ;;")
            appendLine("esac")
        }
        val batch = buildString {
            appendLine("if \"%~1\"==\"-list-avds\" goto list")
            appendLine("if \"%~1\"==\"-avd\" goto avd")
            appendLine("exit /b 0")
            appendLine(":list")
            if (listPause) {
                appendLine("pause >nul")
                appendLine("exit /b 0")
            } else {
                avdLines.forEach { appendLine("echo $it") }
                appendLine("exit /b $listExit")
            }
            appendLine(":avd")
            if (marker != null) appendLine("echo started>${batq(marker.toString())}")
            if (argvFile != null) {
                appendLine("(")
                for (i in 1..argvCount) appendLine("  echo %~$i")
                appendLine(") > ${batq(argvFile.toString())}")
            }
            if (pidFile != null)
                appendLine("powershell -NoProfile -Command \"(Get-CimInstance Win32_Process -Filter ('ProcessId=' + \$PID)).ParentProcessId\" > ${batq(pidFile.toString())}")
            when (avd) {
                AvdBehavior.STAY_ALIVE -> appendLine("pause >nul")
                AvdBehavior.EXIT_AFTER_1S -> {
                    appendLine("ping -n 2 127.0.0.1 >nul")
                    appendLine("exit /b 0")
                }
                AvdBehavior.EXIT_AFTER_2S -> {
                    appendLine("ping -n 3 127.0.0.1 >nul")
                    appendLine("exit /b 0")
                }
                AvdBehavior.EXIT_NOW_0 -> appendLine("exit /b 0")
                AvdBehavior.DIE_IMMEDIATELY_1 -> {
                    appendLine("echo $dieMessage 1>&2")
                    appendLine("exit /b 1")
                }
            }
            appendLine("exit /b 0")
        }
        return writeFake(dir, base, posix, batch)
    }

    /**
     * Fake adb with the getprop/`emu avd name`/boot vocabulary `DeviceMonitor` speaks. Values are
     * baked in per file so tests can rewrite the fake to flip a value; [log] appends `$*`/`%*`.
     */
    fun deviceMonitorAdb(
        dir: Path = dir(),
        base: String = "fake-adb",
        model: String = "Pixel_6",
        os: String = "13",
        avd: String = "Pixel6AVD",
        booted: String = "1",
        failSerial: String? = null,
        log: Path? = null,
    ): Path {
        val posix = buildString {
            appendLine("ser=\"\$2\"; sub=\"\$3\"; last=\"\$4\"")
            if (log != null) appendLine("printf '%s\\n' \"\$*\" >> ${shq(log.toString())}")
            if (failSerial != null) appendLine("if [ \"\$ser\" = ${shq(failSerial)} ]; then exit 1; fi")
            appendLine("case \"\$sub\" in")
            appendLine("  shell)")
            appendLine("    case \"\$last\" in")
            appendLine("      *sys.boot_completed*) echo ${shq(booted)} ;;")
            appendLine("      *getprop*) printf '%s\\n%s\\n' ${shq(model)} ${shq(os)} ;;")
            appendLine("      *) echo \"fake-adb \$*\" ;;")
            appendLine("    esac ;;")
            appendLine("  emu) echo ${shq(avd)} ;;")
            appendLine("  *) exit 0 ;;")
            appendLine("esac")
        }
        val batch = buildString {
            appendLine("set \"SER=%~2\"")
            appendLine("set \"SUB=%~3\"")
            appendLine("set \"LAST=%~4\"")
            if (log != null) appendLine(">>${batq(log.toString())} echo %*")
            if (failSerial != null) appendLine("if \"%SER%\"==${batq(failSerial)} exit /b 1")
            appendLine("if /i \"%SUB%\"==\"shell\" goto shell")
            appendLine("if /i \"%SUB%\"==\"emu\" goto emu")
            appendLine("exit /b 0")
            appendLine(":shell")
            appendLine("if /i \"%LAST%\"==\"getprop sys.boot_completed\" goto boot")
            appendLine("if /i \"%LAST%\"==\"getprop ro.product.model; getprop ro.build.version.release\" goto props")
            appendLine("echo fake-adb %*")
            appendLine("exit /b 0")
            appendLine(":boot")
            appendLine("echo $booted")
            appendLine("exit /b 0")
            appendLine(":props")
            appendLine("echo $model")
            appendLine("echo $os")
            appendLine("exit /b 0")
            appendLine(":emu")
            appendLine("echo $avd")
            appendLine("exit /b 0")
        }
        return writeFake(dir, base, posix, batch)
    }
}

/** Self-checks: the generated fake actually launches on the current host through `commandArgv`. */
class TestBinariesTest {
    private fun run(argv: List<String>): Pair<Int, String> {
        val p = ProcessBuilder(commandArgv(argv)).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(15, TimeUnit.SECONDS), "fake process did not exit: $argv")
        return p.exitValue() to out
    }

    @Test fun adbFakeRunsThroughCommandArgvOnThisHost() {
        val dir = createTempDirectory("tb")
        val log = dir.resolve("invocations")
        val adb = TestBinaries.loggingAdb(dir, log, failSerial = "badserial")
        assertEquals(0, run(listOf(adb.toString(), "-s", "dev1", "emu", "kill")).first)
        assertEquals(listOf("-s dev1 emu kill"), Files.readAllLines(log))
        val (exit, out) = run(listOf(adb.toString(), "-s", "badserial", "emu", "kill"))
        assertEquals(3, exit)
        assertTrue("no emu" in out, out)
    }

    @Test fun screenFakeWritesExactBytesWithoutANewline() {
        val dir = createTempDirectory("tb")
        val adb = TestBinaries.screenAdb(dir)
        val p = ProcessBuilder(commandArgv(listOf(adb.toString(), "-s", "dev1", "exec-out", "screencap", "-p"))).start()
        val bytes = p.inputStream.readBytes()
        assertTrue(p.waitFor(15, TimeUnit.SECONDS))
        assertEquals(0, p.exitValue())
        assertEquals("fake-screen", bytes.decodeToString())
    }

    @Test fun emulatorFakeListsRecordsArgvAndExits() {
        val dir = createTempDirectory("tb")
        val argvFile = dir.resolve("argv")
        val emu = TestBinaries.emulator(dir, avd = TestBinaries.AvdBehavior.EXIT_NOW_0, argvFile = argvFile, argvCount = 4)
        val (exit, out) = run(listOf(emu.toString(), "-list-avds"))
        assertEquals(0, exit)
        assertEquals(listOf("Pixel6AVD", "SmallAVD"), out.lines().filter { it.isNotBlank() })
        val (avdExit, _) = run(listOf(emu.toString(), "-avd", "Pixel6AVD", "-adb-path", "/sdk/adb.real"))
        assertEquals(0, avdExit)
        assertEquals(listOf("-avd", "Pixel6AVD", "-adb-path", "/sdk/adb.real"), Files.readAllLines(argvFile))
    }
}
