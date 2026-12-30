package dev.corral

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InstallCommandTest {
    private val tmp: Path = createTempDirectory("corral-install-cmd")
    private val script: Path = tmp.resolve("install.sh").also { Files.writeString(it, "#!/bin/sh\nexit 0\n") }
    private val fakeJava: Path = tmp.resolve("java").also { Files.writeString(it, "#!/bin/sh\nexit 0\n") }
    private val fakeAdb: Path = tmp.resolve("Android/Sdk/platform-tools/adb").also {
        Files.createDirectories(it.parent)
        Files.writeString(it, "#!/bin/sh\nexit 0\n")
    }

    private fun drive(
        answers: List<String>,
        env: Map<String, String> = mapOf("HOME" to tmp.toString(), "PATH" to tmp.toString()),
        args: List<String> = emptyList(),
    ): Triple<Int, String, Call?> {
        val outBuffer = ByteArrayOutputStream()
        val errBuffer = ByteArrayOutputStream()
        var call: Call? = null
        val iterator = answers.iterator()
        val code = runInstall(
            args = args,
            env = env,
            out = PrintStream(outBuffer, true),
            err = PrintStream(errBuffer, true),
            readLine = { if (iterator.hasNext()) iterator.next() else null },
            platform = InstallPromptPlatform(windows = false),
            scriptOverride = script,
            runner = { s, a, e ->
                call = Call(s, a, e)
                0
            },
        )
        return Triple(code, outBuffer.toString() + errBuffer.toString(), call)
    }

    private data class Call(val script: Path, val args: List<String>, val env: Map<String, String>)

    @Test fun urlNormalizationAndLoopbackMatchTheInstaller() {
        assertEquals("http://corral-lab:8798", normalizeInstallUrl("corral-lab:8798"))
        assertEquals("http://[::1]:8798", normalizeInstallUrl("http://[::1]:8798"))
        assertNull(normalizeInstallUrl("fd00::5:8798"))
        assertNull(normalizeInstallUrl(""))
        assertTrue(installUrlIsLoopback("http://127.0.0.1:8798"))
        assertTrue(installUrlIsLoopback("http://localhost.:8798"))
        assertTrue(installUrlIsLoopback("http://[::1]:8798"))
        assertFalse(installUrlIsLoopback("http://corral-lab:8798"))
        assertTrue(validInstallAdbSocket("tcp:127.0.0.1:15037"))
        assertFalse(validInstallAdbSocket("127.0.0.1:15037"))
        assertFalse(validInstallAdbSocket("tcp:host"))
        assertTrue(validInstallRuleToken("A".repeat(43)))
        assertTrue(validInstallRuleToken("aZ09_-".repeat(7) + "x"))
        assertFalse(validInstallRuleToken("short-token"))
        assertFalse(validInstallRuleToken("A".repeat(44)))
        assertFalse(validInstallRuleToken("A".repeat(42) + "="))
        assertFalse(validInstallRuleToken("A".repeat(42) + "+"))
    }

    @Test fun summaryNeverPrintsTheRuleTokenAndNamesTheProfile() {
        val plan = InstallPlan(
            profile = InstallProfile.AGENT,
            root = "/tmp/root",
            java = "/tmp/java",
            adb = "/tmp/adb",
            sdkShim = true,
            sdkShimAsked = true,
            console = false,
            url = "http://corral-lab:8798",
            socket = null,
            ruleToken = "super-secret-token",
            windows = false,
            homeArg = false,
            installScript = script,
        )
        val text = installSummaryLines(plan).joinToString("\n")
        assertTrue(text.contains("profile: agent"))
        assertTrue(text.contains("Will write:"))
        assertFalse(text.contains("super-secret"), "the summary must never print a token: $text")
        assertTrue(text.contains("supplied CORRAL_RULE_TOKEN written"))
        val both = installSummaryLines(plan.copy(profile = InstallProfile.BOTH, console = true)).joinToString("\n")
        assertTrue(both.contains("device host (winbox-style)"))
        val monitor = installSummaryLines(plan.copy(profile = InstallProfile.MONITOR, console = true)).joinToString("\n")
        assertTrue(monitor.contains("console-only monitor box"))
        assertTrue(monitor.contains("session-only"))
    }

    @Test fun windowsSummaryNamesTheConsoleLauncherAndHonoursNoUi() {
        val plan = InstallPlan(
            profile = InstallProfile.BOTH,
            root = "C:/corral",
            java = "C:/jdk/bin/java.exe",
            adb = "C:/sdk/adb.exe",
            sdkShim = false,
            sdkShimAsked = false,
            console = true,
            url = null,
            socket = null,
            ruleToken = null,
            windows = true,
            homeArg = false,
            installScript = script,
        )
        val both = installSummaryLines(plan).joinToString("\n")
        assertTrue(both.contains("C:/corral/.corral/corral-ui-all.jar"), both)
        assertTrue(both.contains("C:/corral/bin/corral-ui.bat"), both)
        assertTrue(both.contains("C:/corral/bin/corral-daemon.bat"), both)
        assertTrue(both.contains("Windows shims + launchers"), both)
        assertFalse(both.contains("console jar only on Windows"), both)

        val bothNoUi = installSummaryLines(plan.copy(console = false)).joinToString("\n")
        assertFalse(bothNoUi.contains("corral-ui-all.jar"), bothNoUi)
        assertFalse(bothNoUi.contains("corral-ui.bat"), bothNoUi)
        assertTrue(bothNoUi.contains("C:/corral/bin/corral-daemon.bat"), bothNoUi)
        assertTrue(bothNoUi.contains("Windows shims + launcher"), bothNoUi)
        assertFalse(bothNoUi.contains("Windows shims + launchers"), bothNoUi)

        val monitor = installSummaryLines(plan.copy(profile = InstallProfile.MONITOR)).joinToString("\n")
        assertTrue(monitor.contains("C:/corral/.corral/corral-ui-all.jar"), monitor)
        assertTrue(monitor.contains("C:/corral/bin/corral-ui.bat"), monitor)
        assertTrue(monitor.contains("Start Menu and desktop shortcuts + Add/Remove Programs entry"), monitor)
        assertFalse(monitor.contains("no app-grid launcher or Start Menu entry"), monitor)
        assertFalse(monitor.contains("console jar only on Windows"), monitor)
        assertFalse(monitor.contains("no corral-ui shim"), monitor)

        val monitorNoUi = installSummaryLines(
            plan.copy(profile = InstallProfile.MONITOR, console = false),
        ).joinToString("\n")
        assertFalse(monitorNoUi.contains("corral-ui-all.jar"), monitorNoUi)
        assertFalse(monitorNoUi.contains("corral-ui.bat"), monitorNoUi)
        assertTrue(monitorNoUi.contains("no console"), monitorNoUi)

        val agent = installSummaryLines(plan.copy(profile = InstallProfile.AGENT, console = false)).joinToString("\n")
        assertFalse(agent.contains("corral-ui.bat"), agent)
        assertTrue(agent.contains("no daemon, console jar/shim/launcher"), agent)
    }

    @Test fun answeringNoAtTheConfirmLeavesEverythingUntouched() {
        val (code, output, call) = drive(listOf("", "", fakeJava.toString(), "", "", "", "n"))
        assertEquals(1, code)
        assertNull(call, "answering n must not invoke install.sh")
        assertTrue(output.contains("Proceed? [y/N]"))
        assertTrue(output.contains("nothing was written"))
        assertTrue(output.contains("device host (winbox-style)"))
    }

    @Test fun eofAtTheConfirmExits130WithoutInvokingInstaller() {
        val (code, output, call) = drive(listOf("", "", fakeJava.toString(), "", "", ""))
        assertEquals(130, code)
        assertNull(call)
        assertTrue(output.contains("input ended"))
        assertTrue(output.contains("nothing was written"))
    }

    @Test fun incompleteAgentInputCancelsAtEof() {
        val (code, _, call) = drive(listOf("agent", "", fakeJava.toString(), ""))
        assertEquals(130, code)
        assertNull(call)
    }

    @Test fun agentPromptCollectsUrlSocketAndTokenForTheInstaller() {
        val pastedToken = "pasted-token-" + "a".repeat(30) // 43-char base64url shape
        val answers = listOf(
            "agent", "", fakeJava.toString(), "", "", // profile, root, java, adb, sdk shim
            "127.0.0.1:8798", "tcp:127.0.0.1:15037", "short-token", pastedToken, "yes",
        )
        val (code, output, call) = drive(answers)
        assertEquals(0, code, output)
        val c = call!!
        assertEquals(script, c.script)
        assertEquals(
            listOf(
                "--profile", "agent",
                "--java", fakeJava.toString(),
                "--adb", tmp.resolve("Android/Sdk/platform-tools/adb").toString(),
                "--url", "http://127.0.0.1:8798",
                "--adb-socket", "tcp:127.0.0.1:15037",
            ),
            c.args,
        )
        assertEquals(pastedToken, c.env["CORRAL_INSTALL_RULE_TOKEN"])
        assertTrue(output.contains("ERROR: the rule token is not a 43-character base64url token."), output)
        assertFalse(output.contains(pastedToken), "the prompt output/summary must not echo the token")
    }

    @Test fun monitorPromptSkipsAdbAndPassesConsole() {
        val uiJar = tmp.resolve("ui.jar").also { Files.writeString(it, "jar") }
        val env = mapOf(
            "HOME" to tmp.toString(),
            "PATH" to tmp.toString(),
            "CORRAL_UI_JAR" to uiJar.toString(),
        )
        val (code, output, call) = drive(listOf("monitor", "", fakeJava.toString(), "", "yes"), env = env)
        assertEquals(0, code, output)
        assertFalse(output.contains("adb ["), "monitor must not prompt for an adb")
        val c = call!!
        assertEquals(listOf("--profile", "monitor", "--java", fakeJava.toString(), "--ui"), c.args)
        assertTrue(output.contains("console-only monitor box"))
    }

    @Test fun bothDefaultsToTheDeviceHostAndPassesEveryPromptedValue() {
        val uiJar = tmp.resolve("ui.jar").also { Files.writeString(it, "jar") }
        val env = mapOf(
            "HOME" to tmp.toString(),
            "PATH" to tmp.toString(),
            "CORRAL_UI_JAR" to uiJar.toString(),
        )
        val (code, output, call) = drive(
            listOf("", "", fakeJava.toString(), "", "", "", "yes"), env = env,
        )
        assertEquals(0, code, output)
        val c = call!!
        assertEquals(
            listOf(
                "--profile", "both",
                "--java", fakeJava.toString(),
                "--adb", tmp.resolve("Android/Sdk/platform-tools/adb").toString(),
                "--ui",
            ),
            c.args,
        )
        assertTrue(output.contains("Profile [both]"))
        assertTrue(output.contains("device host (winbox-style)"))
    }

    @Test fun helpDocumentsProfilesAndExitsZero() {
        val (code, output, call) = drive(emptyList(), args = listOf("--help"))
        assertEquals(0, code)
        assertNull(call)
        assertTrue(output.contains("corral install"))
        assertTrue(output.contains("agent"))
        assertTrue(output.contains("monitor"))
        assertTrue(output.contains("device host (winbox-style; default)"))
        assertTrue(output.contains("Proceed? [y/N]"))
    }

    @Test fun unknownOptionIsUsageError2() {
        val (code, _, call) = drive(emptyList(), args = listOf("--answers", "x"))
        assertEquals(2, code)
        assertNull(call)
    }
}
