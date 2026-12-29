package dev.corral

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirewallCheckTest {
    private fun fakeFind(tools: Map<String, String>): (String) -> String? = { tools[it] }

    private fun firewalldStub(
        calls: MutableList<List<String>> = mutableListOf(),
        state: String = "running",
        zoneOfInterface: String? = null,
        defaultZone: String? = null,
        listPorts: String = "",
        listPortsExit: Int = 0,
        queryPort: String? = null,
        listAll: String = "target: default",
        listAllExit: Int = 0,
    ): FirewallExec = FirewallExec { argv ->
        calls += argv
        when {
            argv.contains("--state") -> FirewallExecResult(0, "$state\n")
            argv.any { it.startsWith("--get-zone-of-interface=") } ->
                FirewallExecResult(0, zoneOfInterface?.let { "$it\n" } ?: "\n")
            argv.contains("--get-default-zone") ->
                if (defaultZone != null) FirewallExecResult(0, "$defaultZone\n") else FirewallExecResult(1, "")
            argv.contains("--list-ports") ->
                FirewallExecResult(listPortsExit, if (listPorts.isEmpty()) "" else "$listPorts\n")
            argv.any { it.startsWith("--query-port=") } -> when (queryPort) {
                "yes" -> FirewallExecResult(0, "yes\n")
                "no" -> FirewallExecResult(1, "no\n")
                null -> FirewallExecResult(1, "")
                else -> FirewallExecResult(0, "$queryPort\n")
            }
            argv.contains("--list-all") ->
                FirewallExecResult(listAllExit, if (listAll.isEmpty()) "" else "$listAll\n")
            else -> FirewallExecResult(1, "unexpected command $argv\n")
        }
    }

    @Test fun loopbackBindPrintsOneShortSkipLineAndRunsNothing() {
        for (bind in listOf("127.0.0.1", "localhost", "::1", "127.0.0.2")) {
            val lines = firewallPostureLines(
                bindHost = bind,
                port = 8798,
                windows = true,
                find = { error("loopback must not discover firewall tools") },
                run = FirewallExec { error("loopback must not run a firewall command") },
            )
            assertEquals(listOf("firewall: loopback bind: firewall check not applicable"), lines, bind)
        }
    }

    @Test fun windowsNoRuleWarnsWithTheExactCutoverFixCommand() {
        val calls = mutableListOf<List<String>>()
        val ps = "C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to ps)),
            run = FirewallExec { argv ->
                calls += argv
                FirewallExecResult(0, "")
            },
        )
        assertEquals(2, lines.size, lines.toString())
        assertTrue(lines[0].contains("firewall: warning - no matching allow rule for inbound TCP 8798"), lines[0])
        assertTrue(lines[0].contains("Windows default-deny: remote clients time out"), lines[0])
        assertTrue(lines[0].contains("cannot verify remote client paths"), lines[0])
        assertEquals(
            "firewall fix: New-NetFirewallRule -DisplayName 'Corral from my laptop' -Direction Inbound " +
                "-Protocol TCP -LocalPort 8798 -RemoteAddress <client-ip> -Action Allow",
            lines[1],
        )
        assertEquals(1, calls.size)
        val argv = calls[0]
        assertEquals(listOf(windowsCmdExe(), "/c", ps), argv.take(3), argv.toString())
        assertTrue(argv.containsAll(listOf("-NoProfile", "-NonInteractive", "-Command")), argv.toString())
        val script = argv.last()
        assertTrue(script.contains("New-Object -ComObject HNetCfg.FwPolicy2"), script)
        assertTrue(script.contains("LocalPorts"), script)
        assertTrue(script.contains("RemoteAddresses"), script)
        assertTrue(script.contains("ApplicationName"), script)
        assertTrue(script.contains("CurrentProfileTypes"), script)
        assertTrue(script.contains("FirewallEnabled"), script)
        assertTrue(script.contains("BlockAllInboundTraffic"), script)
        assertTrue(script.contains("DefaultInboundAction"), script)
        assertTrue(script.contains("'PROFILE{0}{1}{0}{2}{0}{3}{0}{4}'"), script)
        assertTrue(script.contains("Profiles -band"), script)
        assertTrue(script.contains("Action -ne 1"), script)
        assertTrue(script.contains("Protocol -ne 6"), script)
        assertTrue(script.contains("Protocol -ne 256"), script)
        assertFalse(script.contains("Get-NetFirewallRule"), script)
        assertFalse(script.contains("Get-NetFirewallPortFilter"), script)
        assertFalse(script.contains("Get-NetFirewallAddressFilter"), script)
    }

    @Test fun windowsPowershellCommandPayloadHasNoEmbeddedDoubleQuotes() {
        val calls = mutableListOf<List<String>>()
        firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { argv ->
                calls += argv
                FirewallExecResult(0, "Corral 8798 from ai-workstation\t100.84.67.72\n")
            },
        )
        val argv = calls.single()
        assertEquals(listOf(windowsCmdExe(), "/c"), argv.take(2), argv.toString())
        val payload = argv.last()
        assertFalse(payload.contains('"'),
            "the PowerShell -Command payload must have no embedded double quotes: $payload")
        assertTrue(payload.contains("'{0}{1}{2}{1}{3}{1}{4}{1}{5}{1}{6}{1}{7}'"),
            "the output format must stay a PowerShell single-quoted literal with the profiles column: $payload")
        assertTrue(payload.contains("\$r.Profiles"), "rules must carry their Profiles bitmask: $payload")
        assertTrue(payload.contains("[char]9"),
            "the tab separator must be built without double quotes or backtick escapes: $payload")
    }

    @Test fun windowsNonDefaultPortRewritesTheQueryAndFixHint() {
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 9000,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, "") },
        )
        assertTrue(lines[0].contains("inbound TCP 9000"), lines[0])
        assertTrue(lines[1].contains("-LocalPort 9000"), lines[1])
        assertTrue(lines[1].contains("-RemoteAddress <client-ip>"), lines[1])
    }

    @Test fun windowsScopedRuleListsCountAndRemoteAddressScopeAsOk() {
        val ps = "C:/ps/powershell.exe"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to ps)),
            run = FirewallExec {
                FirewallExecResult(
                    0,
                    "Corral from my laptop\t100.64.0.5\n" +
                        "Corral LAN\t192.168.1.0/24\n",
                )
            },
        )
        assertEquals(1, lines.size, lines.toString())
        val line = lines.single()
        assertTrue(line.startsWith("firewall: ok - 2 inbound allow rule(s) for TCP 8798;"), line)
        assertTrue(line.contains("remote-address scope: 100.64.0.5, 192.168.1.0/24"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
        assertFalse(line.contains("warning"), line)
        assertFalse(line.contains("allow-any"), line)
    }

    @Test fun windowsAllowAnyRuleWarnsAboutExposureOnANonLoopbackBind() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, "Corral from anywhere\tAny\n") },
        )
        assertEquals(1, lines.size, lines.toString())
        val line = lines.single()
        assertTrue(line.startsWith("firewall: warning - 1 inbound allow rule(s) for TCP 8798;"), line)
        assertTrue(line.contains("remote-address scope: Any"), line)
        assertTrue(line.contains("allow-any scope on a non-loopback bind exposes the daemon"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
        assertFalse(line.contains("firewall fix:"), line)
    }

    @Test fun windowsComSingleAddressRangesNormalizeToPlainAddresses() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec {
                FirewallExecResult(
                    0,
                    "Corral 8798 from ai-workstation\t100.84.67.72-100.84.67.72,192.168.100.12-192.168.100.12\n",
                )
            },
        )
        val line = lines.single()
        assertTrue(line.startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), line)
        assertTrue(line.contains("remote-address scope: 100.84.67.72, 192.168.100.12"), line)
        assertEquals("100.84.67.72", normalizeWindowsFirewallScope("100.84.67.72-100.84.67.72"))
        assertEquals("192.168.1.1-192.168.1.20", normalizeWindowsFirewallScope("192.168.1.1-192.168.1.20"))
    }

    @Test fun allowAnyScopeRecognisesWindowsWildcardSpellings() {
        listOf("Any", "any", "*", "0.0.0.0/0", "::/0", "", "Internet", "internet").forEach {
            assertTrue(isAllowAnyScope(it), "expected allow-any for '$it'")
        }
        assertFalse(isAllowAnyScope("100.64.0.5"))
        assertFalse(isAllowAnyScope("192.168.1.0/24"))
        assertFalse(isAllowAnyScope("LocalSubnet"))
        assertFalse(isAllowAnyScope("Intranet"))
        assertEquals(listOf("Any"), parseWindowsFirewallRules("rule with blank scope\t").single().remoteScopes)
        assertEquals(listOf("Any"), parseWindowsFirewallRules("rule with COM wildcard\t*").single().remoteScopes)
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec {
                FirewallExecResult(0, "Corral internet\tallow\t\t8798\tInternet\t6\n")
            },
        )
        val line = lines.single()
        assertTrue(line.startsWith("firewall: warning - 1 inbound allow rule(s) for TCP 8798;"), line)
        assertTrue(line.contains("remote-address scope: Internet"), line)
        assertTrue(line.contains("allow-any scope on a non-loopback bind exposes the daemon"), line)
        val localSubnet = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec {
                FirewallExecResult(0, "Corral subnet\tallow\t\t8798\tLocalSubnet\t6\n")
            },
        ).single()
        assertTrue(localSubnet.startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), localSubnet)
        assertTrue(localSubnet.contains("remote-address scope: LocalSubnet"), localSubnet)
    }

    @Test fun windowsDiscoveryFollowsTheInstallerPowershellOrder() {
        val asked = mutableListOf<String>()
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = { name ->
                asked += name
                if (name == "pwsh") "C:/Program Files/PowerShell/7/pwsh.exe" else null
            },
            run = FirewallExec { FirewallExecResult(0, "Rule\t100.64.0.5\n") },
        )
        assertEquals(POWERSHELL_CANDIDATES, asked)
        assertTrue(lines.single().startsWith("firewall: ok - 1 inbound allow rule(s)"), lines.single())
    }

    @Test fun windowsMissingPowershellIsOneCouldNotInspectLineAndNeverFails() {
        var ran = false
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = { null },
            run = FirewallExec { ran = true; FirewallExecResult(0, "") },
        )
        assertEquals(1, lines.size, lines.toString())
        assertTrue(lines.single().startsWith("firewall: could not inspect - PowerShell was not found"), lines.single())
        assertTrue(lines.single().contains("cannot verify remote client paths"), lines.single())
        assertFalse(lines.single().contains("FAIL"), lines.single())
        assertFalse(ran)
    }

    @Test fun windowsQueryFailureIsOneCouldNotInspectLineWithSanitisedReason() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "powershell.exe")),
            run = FirewallExec { FirewallExecResult(1, "Access is denied.\nsecond line\r\n") },
        )
        assertEquals(1, lines.size, lines.toString())
        val line = lines.single()
        assertTrue(line.startsWith("firewall: could not inspect - PowerShell firewall query failed"), line)
        assertTrue(line.contains("Access is denied. second line"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
        assertFalse(line.contains("FAIL"), line)
    }

    @Test fun windowsProfileStateNormalPrintsValuesBeforeRules() {
        val output = "PROFILE\t2\tTrue\tFalse\t0\nScoped\tallow\t\t8798\t100.64.0.5\t6\n"
        val state = parseWindowsFirewallProfileStates(output).single()
        assertEquals(WindowsFirewallProfileState(2, true, false, 0), state)
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(2, lines.size, lines.toString())
        assertTrue(
            lines[0].startsWith(
                "firewall: profile Private (2): FirewallEnabled=true BlockAllInboundTraffic=false " +
                    "DefaultInboundAction=0;",
            ),
            lines[0],
        )
        assertTrue(lines[0].contains("cannot verify remote client paths"), lines[0])
        assertTrue(lines[1].startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), lines[1])
        assertFalse(lines.any { it.contains("firewall off") || it.contains("block all inbound") }, lines.toString())
    }

    @Test fun windowsProfileStateOffWarnsReachableInsteadOfNoMatchingAllow() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, "PROFILE\t2\tFalse\tFalse\t0\n") },
        )
        assertEquals(2, lines.size, lines.toString())
        assertTrue(
            lines[0].startsWith(
                "firewall: profile Private (2): FirewallEnabled=false BlockAllInboundTraffic=false " +
                    "DefaultInboundAction=0;",
            ),
            lines[0],
        )
        assertTrue(
            lines[1].startsWith(
                "firewall: warning - firewall off: the daemon is reachable from any source " +
                    "(profile Private);",
            ),
            lines[1],
        )
        assertTrue(lines[1].contains("cannot verify remote client paths"), lines[1])
        assertFalse(lines.any { it.contains("no matching allow rule") }, lines.toString())
        assertFalse(lines.any { it.contains("clients time out") }, lines.toString())
        assertFalse(lines.any { it.contains("firewall fix") }, lines.toString())
    }

    @Test fun windowsProfileStateBlockAllWarnsAheadOfRuleLines() {
        val output = "PROFILE\t2\tTrue\tTrue\t0\n" +
            "Corral 8798 from ai-workstation\tallow\t\t8798\t100.84.67.72\t6\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("firewall: profile Private (2):"), lines[0])
        assertTrue(
            lines[1].startsWith(
                "firewall: warning - block all inbound: remote clients time out (profile Private);",
            ),
            lines[1],
        )
        assertTrue(lines[1].contains("cannot verify remote client paths"), lines[1])
        assertTrue(lines[2].startsWith("firewall: info - 1 inbound allow rule(s) for TCP 8798;"), lines[2])
        assertTrue(lines[2].contains("(not in effect while block all inbound)"), lines[2])
        assertFalse(lines[2].startsWith("firewall: ok"), lines[2])
        assertTrue(lines.indexOfFirst { it.contains("block all inbound") } < lines.indexOfFirst { it.contains("allow rule(s)") })
        assertFalse(lines.any { it.contains("no matching allow rule") }, lines.toString())
    }

    @Test fun windowsProfileStateDefaultAllowWarnsReachableInsteadOfDefaultDeny() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, "PROFILE\t2\tTrue\tFalse\t1\n") },
        )
        assertEquals(2, lines.size, lines.toString())
        assertTrue(
            lines[0].startsWith(
                "firewall: profile Private (2): FirewallEnabled=true BlockAllInboundTraffic=false " +
                    "DefaultInboundAction=1;",
            ),
            lines[0],
        )
        assertTrue(
            lines[1].startsWith(
                "firewall: warning - default inbound allow: the daemon is reachable from any source " +
                    "(profile Private);",
            ),
            lines[1],
        )
        assertTrue(lines[1].contains("cannot verify remote client paths"), lines[1])
        assertFalse(lines.any { it.contains("no matching allow rule") }, lines.toString())
        assertFalse(lines.any { it.contains("default-deny") }, lines.toString())
        assertFalse(lines.any { it.contains("clients time out") }, lines.toString())
        assertFalse(lines.any { it.contains("firewall fix") }, lines.toString())
    }

    @Test fun windowsProfileStateOverridesRuleLineToInfoNotOk() {
        val cases = listOf(
            Triple("PROFILE\t2\tFalse\tFalse\t0\n", "firewall: warning - firewall off:", "(not in effect while firewall off)"),
            Triple("PROFILE\t2\tTrue\tTrue\t0\n", "firewall: warning - block all inbound:", "(not in effect while block all inbound)"),
            Triple("PROFILE\t2\tTrue\tFalse\t1\n", "firewall: warning - default inbound allow:", "(not in effect while default inbound allow)"),
        )
        for ((profile, warningPrefix, stateClause) in cases) {
            val output = profile + "Corral\tallow\t\t8798\t100.64.0.5\t6\n"
            val lines = firewallPostureLines(
                bindHost = "100.64.24.55",
                port = 8798,
                windows = true,
                env = mapOf("SystemRoot" to "C:\\Windows"),
                find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
                run = FirewallExec { FirewallExecResult(0, output) },
            )
            assertEquals(3, lines.size, "case $warningPrefix -> $lines")
            assertTrue(lines[0].startsWith("firewall: profile Private (2):"), lines[0])
            assertTrue(lines[1].startsWith(warningPrefix), lines[1])
            assertTrue(lines[2].startsWith("firewall: info - 1 inbound allow rule(s) for TCP 8798;"), lines[2])
            assertTrue(lines[2].contains("remote-address scope: 100.64.0.5"), lines[2])
            assertTrue(lines[2].contains(stateClause), lines[2])
            assertTrue(lines[2].contains("cannot verify remote client paths"), lines[2])
            assertFalse(lines.any { it.startsWith("firewall: ok") }, lines.toString())
        }
    }

    @Test fun windowsProfileStateMixedEmitsEachActiveProfileAndWarnings() {
        val output = "PROFILE\t1\tTrue\tFalse\t0\n" +
            "PROFILE\t2\tFalse\tFalse\t0\n" +
            "PROFILE\t4\tTrue\tTrue\t0\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(5, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("firewall: profile Domain (1):"), lines[0])
        assertTrue(lines[1].startsWith("firewall: profile Private (2):"), lines[1])
        assertTrue(lines[2].startsWith("firewall: profile Public (4):"), lines[2])
        assertTrue(lines[3].startsWith("firewall: warning - firewall off: the daemon is reachable from any source (profile Private);"), lines[3])
        assertTrue(lines[4].startsWith("firewall: warning - block all inbound: remote clients time out (profile Public);"), lines[4])
        assertFalse(lines.any { it.contains("no matching allow rule") }, lines.toString())
    }

    @Test fun windowsDefaultAllowBlockRuleDecidesWithoutExposureWarningOrUnsafeFix() {
        val output = "PROFILE\t2\tTrue\tFalse\t1\n" +
            "Corral port block\tblock\t\t8798\tAny\t6\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(6, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("firewall: profile Private (2):"), lines[0])
        assertTrue(lines[1].startsWith("firewall: warning - blocked: 1 inbound block rule(s) for TCP 8798;"), lines[1])
        assertTrue(lines[1].contains("remote-address scope: Any"), lines[1])
        assertTrue(lines[2].startsWith("firewall fix: 1) set the profile's default inbound action to Block (needs elevation):"), lines[2])
        assertTrue(lines[2].contains("Set-NetFirewallProfile -Profile <profile> -DefaultInboundAction Block"), lines[2])
        assertTrue(lines[3].startsWith("firewall fix: 2) then remove or disable the block rule"), lines[3])
        assertTrue(lines[4].startsWith("firewall fix: 3) then add the scoped allow rule:"), lines[4])
        assertTrue(lines[4].contains("New-NetFirewallRule"), lines[4])
        assertTrue(lines[5].contains("alternatively, narrow the block rule's RemoteAddress so it excludes the client"), lines[5])
        val defaultIdx = lines.indexOfFirst { it.contains("Set-NetFirewallProfile -Profile <profile> -DefaultInboundAction Block") }
        val removeIdx = lines.indexOfFirst { it.contains("remove or disable the block rule") }
        val allowIdx = lines.indexOfFirst { it.contains("New-NetFirewallRule") }
        assertTrue(defaultIdx in 0 until removeIdx && removeIdx < allowIdx, lines.toString())
        assertFalse(lines.any { it.contains("keep a block") || it.contains("keeping a block") }, lines.toString())
        assertFalse(lines.any { it.contains("default inbound allow: the daemon is reachable") }, lines.toString())
        assertFalse(lines.any { it.contains("reachable from any source") }, lines.toString())
    }

    @Test fun windowsDefaultAllowBlockProgramRuleAlsoDecides() {
        val output = "PROFILE\t2\tTrue\tFalse\t1\n" +
            "Corral javaw block\tblock\tC:\\Users\\me\\.jdks\\corretto-17\\bin\\javaw.exe\t*\t*\t6\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(6, lines.size, lines.toString())
        assertTrue(lines[1].startsWith("firewall: warning - blocked: 1 inbound block rule(s)"), lines[1])
        assertTrue(lines[1].contains("program rule(s): C:\\Users\\me\\.jdks\\corretto-17\\bin\\javaw.exe"), lines[1])
        assertTrue(lines[2].contains("Set-NetFirewallProfile -Profile <profile> -DefaultInboundAction Block"), lines[2])
        assertTrue(lines[3].contains("remove or disable the block rule"), lines[3])
        assertTrue(lines[4].contains("New-NetFirewallRule"), lines[4])
        assertFalse(lines.any { it.contains("keep a block") || it.contains("keeping a block") }, lines.toString())
        assertFalse(lines.any { it.contains("default inbound allow: the daemon is reachable") }, lines.toString())
    }

    @Test fun windowsFirewallOffBlockRuleIsInfoNotInEffectAndHasNoFix() {
        val output = "PROFILE\t2\tFalse\tFalse\t0\n" +
            "Corral port block\tblock\t\t8798\tAny\t6\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("firewall: profile Private (2): FirewallEnabled=false"), lines[0])
        assertTrue(lines[1].startsWith("firewall: warning - firewall off: the daemon is reachable from any source (profile Private);"), lines[1])
        assertTrue(lines[2].startsWith("firewall: info - 1 inbound block rule(s) for TCP 8798;"), lines[2])
        assertTrue(lines[2].contains("remote-address scope: Any"), lines[2])
        assertTrue(lines[2].contains("(not in effect while firewall off)"), lines[2])
        assertFalse(lines.any { it.contains("warning - blocked") }, lines.toString())
        assertFalse(lines.any { it.contains("firewall fix") }, lines.toString())
        assertFalse(lines.any { it.contains("remove or disable the block rule") }, lines.toString())
    }

    @Test fun windowsDefaultAllowBlockAndAllowKeepsSupersededAllowLine() {
        val output = "PROFILE\t2\tTrue\tFalse\t1\n" +
            "Corral port block\tblock\t\t8798\tAny\t6\n" +
            "Corral scoped allow\tallow\t\t8798\t100.64.0.5\t6\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[1].startsWith("firewall: warning - blocked: 1 inbound block rule(s)"), lines[1])
        assertTrue(lines[2].startsWith("firewall: info - 1 inbound allow rule(s) for TCP 8798;"), lines[2])
        assertTrue(lines[2].contains("remote-address scope: 100.64.0.5"), lines[2])
        assertTrue(lines[2].contains("superseded by the block rule(s) above"), lines[2])
        assertFalse(lines.any { it.startsWith("firewall: ok") }, lines.toString())
        assertFalse(lines.any { it.contains("default inbound allow: the daemon is reachable") }, lines.toString())
    }

    @Test fun windowsNormalStateBlockRuleKeepsBlockedWarningAndExistingFix() {
        val output = "PROFILE\t2\tTrue\tFalse\t0\n" +
            "Corral port block\tblock\t\t8798\tAny\t6\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[1].startsWith("firewall: warning - blocked: 1 inbound block rule(s)"), lines[1])
        assertTrue(lines[2].startsWith("firewall fix: remove or disable the block rule in Windows Defender Firewall,"), lines[2])
        assertTrue(lines[2].contains("New-NetFirewallRule"), lines[2])
    }

    @Test fun windowsBlockAllWithBlockRuleKeepsSupersededClause() {
        val output = "PROFILE\t2\tTrue\tTrue\t0\n" +
            "Corral port block\tblock\t\t8798\tAny\t6\n" +
            "Corral scoped allow\tallow\t\t8798\t100.64.0.5\t6\n"
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(4, lines.size, lines.toString())
        assertTrue(lines[1].startsWith("firewall: warning - block all inbound: remote clients time out (profile Private);"), lines[1])
        assertTrue(lines[2].startsWith("firewall: warning - blocked: 1 inbound block rule(s)"), lines[2])
        assertTrue(lines[3].startsWith("firewall: info - 1 inbound allow rule(s) for TCP 8798;"), lines[3])
        assertTrue(lines[3].contains("(not in effect while block all inbound)"), lines[3])
        assertTrue(lines[3].contains("superseded by the block rule(s) above"), lines[3])
    }

    @Test fun windowsBindProfileMappingUsesBindInterfaceProfileNotAllActive() {
        val output = "BINDPROFILE\t2\tTrue\tFalse\t0\n" +
            "PROFILE\t2\tTrue\tFalse\t0\n" +
            "PROFILE\t4\tFalse\tFalse\t0\n" +
            "Corral scoped\tallow\t\t8798\t100.64.0.5\t6\n"
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(2, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("firewall: profile Private (2): FirewallEnabled=true"), lines[0])
        assertTrue(lines[1].startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), lines[1])
        assertFalse(lines.any { it.contains("firewall off") }, lines.toString())
        assertFalse(lines.any { it.contains("profile Public") }, lines.toString())
        assertFalse(lines.any { it.contains("not in effect") }, lines.toString())
    }

    @Test fun windowsBindProfileMapsToPublicOffWarnsAndAttributesLines() {
        val output = "BINDPROFILE\t4\tFalse\tFalse\t0\n" +
            "PROFILE\t2\tTrue\tFalse\t0\n" +
            "PROFILE\t4\tFalse\tFalse\t0\n" +
            "Corral scoped\tallow\t\t8798\t100.64.0.5\t6\n"
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("firewall: profile Public (4): FirewallEnabled=false"), lines[0])
        assertTrue(
            lines[1].startsWith("firewall: warning - firewall off: the daemon is reachable from any source (profile Public);"),
            lines[1],
        )
        assertTrue(lines[2].startsWith("firewall: info - 1 inbound allow rule(s) for TCP 8798;"), lines[2])
        assertTrue(lines[2].contains("(not in effect while firewall off)"), lines[2])
        assertFalse(lines.any { it.contains("profile Private") }, lines.toString())
    }

    @Test fun windowsBindProfileMappingFailureFallsBackToAllActiveProfiles() {
        val output = "PROFILE\t2\tTrue\tFalse\t0\n" +
            "PROFILE\t4\tFalse\tFalse\t0\n" +
            "Corral scoped\tallow\t\t8798\t100.64.0.5\t6\n"
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
        )
        assertEquals(4, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("firewall: profile Private (2):"), lines[0])
        assertTrue(lines[1].startsWith("firewall: profile Public (4): FirewallEnabled=false"), lines[1])
        assertTrue(lines[2].contains("firewall off: the daemon is reachable from any source (profile Public)"), lines[2])
        assertTrue(lines[3].startsWith("firewall: info - 1 inbound allow rule(s) for TCP 8798;"), lines[3])
        assertTrue(lines[3].contains("(not in effect while firewall off)"), lines[3])
    }

    @Test fun windowsBindProfileMappingOnlyQueriesForSpecificBindLiterals() {
        fun scriptFor(bind: String): String {
            val calls = mutableListOf<List<String>>()
            firewallPostureLines(
                bindHost = bind,
                port = 8798,
                windows = true,
                env = mapOf("SystemRoot" to "C:\\Windows"),
                find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
                run = FirewallExec { argv -> calls += argv; FirewallExecResult(0, "PROFILE\t2\tTrue\tFalse\t0\n") },
            )
            return calls.single().last()
        }
        val specific = scriptFor("192.168.1.20")
        assertTrue(specific.contains("Get-NetIPAddress -IPAddress \$bind"), specific)
        assertTrue(specific.contains("Get-NetConnectionProfile -InterfaceAlias \$alias"), specific)
        assertTrue(specific.contains("NetworkCategory"), specific)
        assertTrue(specific.contains("\$bind = '192.168.1.20'"), specific)
        val anyBind = scriptFor("0.0.0.0")
        assertTrue(anyBind.contains("\$bind = ''"), anyBind)
        assertFalse(anyBind.contains("\$bind = '0.0.0.0'"), anyBind)
        val host = scriptFor("example.com")
        assertTrue(host.contains("\$bind = ''"), host)
        assertEquals("192.168.1.20", firewallProfileBindAddress("192.168.1.20"))
        assertNull(firewallProfileBindAddress("0.0.0.0"))
        assertNull(firewallProfileBindAddress("::"))
        assertNull(firewallProfileBindAddress("example.com"))
        assertEquals(
            WindowsFirewallProfileState(2, true, false, 0),
            parseWindowsFirewallBindProfile("BINDPROFILE\t2\tTrue\tFalse\t0\n"),
        )
        assertNull(parseWindowsFirewallBindProfile("PROFILE\t2\tTrue\tFalse\t0\n"))
    }

    @Test fun windowsBindPrivateFiltersRulesByProfileMask() {
        val bindPrivateRows = "BINDPROFILE\t2\tTrue\tFalse\t0\n" +
            "PROFILE\t2\tTrue\tFalse\t0\n" +
            "PROFILE\t4\tTrue\tFalse\t0\n"
        fun lines(rules: String) = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = true,
            env = mapOf("SystemRoot" to "C:\\Windows"),
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, bindPrivateRows + rules) },
        )
        val publicOnlyAllow = lines("Public-only allow\tallow\t\t8798\t10.0.0.1\t6\t4\n")
        assertEquals(3, publicOnlyAllow.size, publicOnlyAllow.toString())
        assertTrue(publicOnlyAllow[0].startsWith("firewall: profile Private (2):"), publicOnlyAllow[0])
        assertTrue(publicOnlyAllow[1].startsWith("firewall: warning - no matching allow rule for inbound TCP 8798"), publicOnlyAllow[1])
        assertFalse(publicOnlyAllow.any { it.startsWith("firewall: ok") }, publicOnlyAllow.toString())
        assertFalse(publicOnlyAllow.any { it.contains("10.0.0.1") }, publicOnlyAllow.toString())

        val publicOnlyBlock = lines("Public-only block\tblock\t\t8798\t10.0.0.1\t6\t4\n")
        assertTrue(publicOnlyBlock.any { it.contains("no matching allow rule") }, publicOnlyBlock.toString())
        assertFalse(publicOnlyBlock.any { it.contains("warning - blocked") }, publicOnlyBlock.toString())

        val filteredAllow = lines(
            "Public-only allow\tallow\t\t8798\t10.0.0.1\t6\t4\n" +
                "Private allow\tallow\t\t8798\t100.64.0.5\t6\t2\n",
        )
        assertEquals(2, filteredAllow.size, filteredAllow.toString())
        val okLine = filteredAllow[1]
        assertTrue(okLine.startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), okLine)
        assertTrue(okLine.contains("remote-address scope: 100.64.0.5"), okLine)
        assertFalse(okLine.contains("10.0.0.1"), okLine)

        val privateBlock = lines("Private block\tblock\t\t8798\t100.64.0.5\t6\t2\n")
        assertEquals(3, privateBlock.size, privateBlock.toString())
        assertTrue(privateBlock[1].startsWith("firewall: warning - blocked: 1 inbound block rule(s) for TCP 8798;"), privateBlock[1])
        assertFalse(privateBlock.any { it.contains("no matching allow rule") }, privateBlock.toString())

        val anyProfile = lines("Any-profile allow\tallow\t\t8798\t100.64.0.5\t6\t7\n")
        assertTrue(anyProfile[1].startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), anyProfile[1])

        val publicBlockWithPrivateAllow = lines(
            "Public-only block\tblock\t\t8798\t10.0.0.1\t6\t4\n" +
                "Private allow\tallow\t\t8798\t100.64.0.5\t6\t2\n",
        )
        assertTrue(publicBlockWithPrivateAllow[1].startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), publicBlockWithPrivateAllow[1])
        assertFalse(publicBlockWithPrivateAllow.any { it.contains("warning - blocked") }, publicBlockWithPrivateAllow.toString())
    }

    @Test fun windowsFallbackAllProfilesStillCountsPublicOnlyRules() {
        val output = "PROFILE\t2\tTrue\tFalse\t0\n" +
            "PROFILE\t4\tTrue\tFalse\t0\n" +
            "Public-only allow\tallow\t\t8798\t10.0.0.1\t6\t4\n"
        for (bind in listOf("0.0.0.0", "192.168.1.20")) {
            val lines = firewallPostureLines(
                bindHost = bind,
                port = 8798,
                windows = true,
                env = mapOf("SystemRoot" to "C:\\Windows"),
                find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
                run = FirewallExec { FirewallExecResult(0, output) },
            )
            assertEquals(3, lines.size, "$bind -> $lines")
            assertTrue(lines[0].startsWith("firewall: profile Private (2):"), lines[0])
            assertTrue(lines[1].startsWith("firewall: profile Public (4):"), lines[1])
            assertTrue(lines[2].startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), lines[2])
            assertTrue(lines[2].contains("remote-address scope: 10.0.0.1"), lines[2])
        }
        val sevenColumn = parseWindowsFirewallRules("Profiled\tallow\t\t8798\t*\t6\t2\n").single()
        assertEquals(2, sevenColumn.profileMask)
        assertNull(parseWindowsFirewallRules("No profiles\tallow\t\t8798\t*\t6\n").single().profileMask)
    }

    @Test fun windowsCmdExeIsAbsoluteSystem32AndIgnoresPlantedWorkingDirectoryCopy() {
        val env = mapOf("SystemRoot" to "D:\\WinRoot")
        val expected = "D:\\WinRoot\\System32\\cmd.exe"
        assertEquals(expected, windowsCmdExe(env))
        assertEquals("C:\\Windows\\System32\\cmd.exe", windowsCmdExe(emptyMap()))
        assertEquals("C:\\WinNT\\System32\\cmd.exe", windowsCmdExe(mapOf("SYSTEMROOT" to "C:\\WinNT\\")))
        val plantedDir = createTempDirectory("cmd-planted")
        val planted = plantedDir.resolve("cmd.exe")
        Files.writeString(planted, "planted")
        val calls = mutableListOf<List<String>>()
        firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = env,
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { argv -> calls += argv; FirewallExecResult(0, "") },
        )
        val argv = calls.single()
        assertEquals(expected, argv[0], argv.toString())
        assertTrue(Regex("^[A-Za-z]:\\\\.*\\\\System32\\\\cmd\\.exe$").matches(argv[0]), argv[0])
        assertFalse(argv[0] == "cmd.exe", argv[0])
        assertFalse(argv[0] == planted.toString(), argv[0])
        assertFalse(argv[0].contains(Path.of("").toAbsolutePath().toString()), argv[0])
    }

    @Test fun windowsPortMatchingCoversAnyBlankRangesAndLists() {
        assertTrue(windowsFirewallPortMatches("*", 8798))
        assertTrue(windowsFirewallPortMatches("", 8798))
        assertTrue(windowsFirewallPortMatches("8798", 8798))
        assertTrue(windowsFirewallPortMatches("8800, 8798", 8798))
        assertTrue(windowsFirewallPortMatches("8000-9000", 8798))
        assertTrue(windowsFirewallPortMatches("8798-8798", 8798))
        assertFalse(windowsFirewallPortMatches("8000-8797", 8798))
        assertFalse(windowsFirewallPortMatches("9000-8000", 8798))
        assertFalse(windowsFirewallPortMatches("garbage", 8798))
    }

    @Test fun windowsComOutputParsesAllSixColumnsAndLegacyTwoColumns() {
        val rule = parseWindowsFirewallRules(
            "Block javaw\tblock\tC:\\JDK\\bin\\javaw.exe\t8000-9000\t*\t256\n",
        ).single()
        assertEquals("Block javaw", rule.displayName)
        assertEquals("block", rule.action)
        assertTrue(rule.isBlock)
        assertEquals("C:\\JDK\\bin\\javaw.exe", rule.application)
        assertEquals("8000-9000", rule.localPorts)
        assertEquals(256, rule.protocol)
        assertEquals(listOf("Any"), rule.remoteScopes)
        val legacy = parseWindowsFirewallRules("Legacy rule\t100.64.0.5\n").single()
        assertEquals("Legacy rule", legacy.displayName)
        assertEquals("allow", legacy.action)
        assertEquals("*", legacy.application)
        assertEquals("*", legacy.localPorts)
        assertEquals(6, legacy.protocol)
        assertEquals(listOf("100.64.0.5"), legacy.remoteScopes)
        val numeric = parseWindowsFirewallRules("Numeric block\t0\t\t\t10.0.0.1\t6\n").single()
        assertTrue(numeric.isBlock)
    }

    @Test fun windowsGenericRulesCoverPortRangesAnyPortAndBlankPorts() {
        val ps = "C:/ps/powershell.exe"
        fun lines(output: String, candidates: Set<String> = emptySet()) = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to ps)),
            run = FirewallExec { FirewallExecResult(0, output) },
            windowsJavaCandidates = candidates,
        )
        val range = lines("Range rule\tallow\t*\t8000-9000\t100.64.0.5\t6\n").single()
        assertTrue(range.startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), range)
        assertTrue(range.contains("remote-address scope: 100.64.0.5"), range)
        val anyPort = lines("Any TCP port\tallow\t*\t*\t100.64.0.5\t6\n").single()
        assertTrue(anyPort.startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), anyPort)
        val blankPort = lines("Blank port\tallow\t*\t\t100.64.0.5\t6\n").single()
        assertTrue(blankPort.startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), blankPort)
        val allowAny = lines("All TCP everywhere\tallow\t*\t*\t*\t6\n").single()
        assertTrue(allowAny.startsWith("firewall: warning - 1 inbound allow rule(s) for TCP 8798;"), allowAny)
        assertTrue(allowAny.contains("remote-address scope: Any"), allowAny)
        assertTrue(allowAny.contains("allow-any scope on a non-loopback bind exposes the daemon"), allowAny)
    }

    @Test fun windowsProgramRulesSurfaceEveryJavaExecutableAndIgnoreOtherPrograms() {
        val candidates = javaExecutableAliases("C:\\Program Files\\Java\\jdk-17\\bin\\java.exe")
        assertTrue("c:\\program files\\java\\jdk-17\\bin\\javaw.exe" in candidates)
        val ps = "C:/ps/powershell.exe"
        fun lines(output: String, env: Map<String, String> = emptyMap()) = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            env = env,
            find = fakeFind(mapOf("powershell.exe" to ps)),
            run = FirewallExec { FirewallExecResult(0, output) },
            windowsJavaCandidates = candidates,
        )
        val javaRule = lines(
            "Corral javaw prompt\tallow\tC:\\Program Files\\Java\\jdk-17\\bin\\javaw.exe\t*\t*\t256\n",
        ).single()
        assertTrue(javaRule.startsWith("firewall: warning - 1 inbound allow rule(s) for TCP 8798;"), javaRule)
        assertTrue(javaRule.contains("remote-address scope: Any"), javaRule)
        assertTrue(javaRule.contains("allow-any scope on a non-loopback bind exposes the daemon"), javaRule)
        assertTrue(javaRule.contains("program rule(s): C:\\Program Files\\Java\\jdk-17\\bin\\javaw.exe"), javaRule)
        val foreignJava = lines(
            "Foreign corretto\tallow\tC:\\Users\\me\\.jdks\\corretto-17\\bin\\javaw.exe\t*\t*\t6\n",
        ).single()
        assertTrue(foreignJava.startsWith("firewall: warning - 1 inbound allow rule(s) for TCP 8798;"), foreignJava)
        assertTrue(
            foreignJava.contains("program rule(s): C:\\Users\\me\\.jdks\\corretto-17\\bin\\javaw.exe"),
            foreignJava,
        )
        val envJava = lines(
            "Env javaw\tallow\t%ProgramFiles%\\Java\\jdk\\bin\\javaw.exe\t*\t*\t256\n",
            mapOf("ProgramFiles" to "C:\\Program Files"),
        ).single()
        assertTrue(envJava.startsWith("firewall: warning - 1 inbound allow rule(s) for TCP 8798;"), envJava)
        assertTrue(envJava.contains("program rule(s): C:\\Program Files\\Java\\jdk\\bin\\javaw.exe"), envJava)
        val lowercaseJava = lines(
            "Lowercase javaw\tallow\tc:\\jdk\\bin\\JAVAW.EXE\t*\t*\t6\n",
        ).single()
        assertTrue(lowercaseJava.startsWith("firewall: warning - 1 inbound allow rule(s) for TCP 8798;"), lowercaseJava)
        assertTrue(lowercaseJava.contains("program rule(s): c:\\jdk\\bin\\JAVAW.EXE"), lowercaseJava)
        val foreignBlock = lines("Foreign java block\tblock\tC:\\OtherJdk\\bin\\java.exe\t*\t*\t6\n")
        assertEquals(2, foreignBlock.size, foreignBlock.toString())
        assertTrue(foreignBlock[0].startsWith("firewall: warning - blocked: 1 inbound block rule(s)"), foreignBlock[0])
        assertTrue(foreignBlock[0].contains("program rule(s): C:\\OtherJdk\\bin\\java.exe"), foreignBlock[0])
        assertTrue(foreignBlock[1].contains("remove or disable the block rule"), foreignBlock[1])
        val otherProgram = lines("Teams\tallow\tC:\\Program Files\\Teams\\ms-teams.exe\t*\t*\t6\n")
        assertEquals(2, otherProgram.size, otherProgram.toString())
        assertTrue(otherProgram[0].startsWith("firewall: warning - no matching allow rule for inbound TCP 8798"), otherProgram[0])
        val windowsBuiltin = lines("Store package\tallow\t\t\t*\t256\n")
        assertTrue(windowsBuiltin.first().startsWith("firewall: warning - no matching allow rule for inbound TCP 8798"), windowsBuiltin.first())
        val udpOnly = lines("UDP\tallow\t*\t*\t*\t17\n")
        assertTrue(udpOnly.first().startsWith("firewall: warning - no matching allow rule for inbound TCP 8798"), udpOnly.first())
    }

    @Test fun windowsBlockRulesAreReportedAheadOfAllowAndWin() {
        val candidates = javaExecutableAliases("C:\\JDK\\bin\\java.exe")
        val allowScoped = "Corral 8798 from ai-workstation\tallow\t\t8798\t" +
            "100.84.67.72-100.84.67.72,192.168.100.12-192.168.100.12\t6\n"
        val blockJava = "Corral javaw block\tblock\tC:\\JDK\\bin\\javaw.exe\t*\t*\t6\n"
        fun lines(output: String) = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = true,
            find = fakeFind(mapOf("powershell.exe" to "C:/ps/powershell.exe")),
            run = FirewallExec { FirewallExecResult(0, output) },
            windowsJavaCandidates = candidates,
        )
        val both = lines(allowScoped + blockJava)
        assertEquals(2, both.size, both.toString())
        assertTrue(both[0].startsWith("firewall: warning - blocked: 1 inbound block rule(s) for TCP 8798;"), both[0])
        assertTrue(both[0].contains("remote-address scope: Any"), both[0])
        assertTrue(both[0].contains("Windows block rules win over allow rules"), both[0])
        assertTrue(both[0].contains("cannot verify remote client paths"), both[0])
        assertTrue(both[1].startsWith("firewall: info - 1 inbound allow rule(s) for TCP 8798;"), both[1])
        assertTrue(both[1].contains("remote-address scope: 100.84.67.72, 192.168.100.12"), both[1])
        assertTrue(both[1].contains("superseded by the block rule(s) above"), both[1])
        assertFalse(both.any { it.contains("firewall: ok") }, both.toString())
        val blockOnly = lines(blockJava)
        assertEquals(2, blockOnly.size, blockOnly.toString())
        assertTrue(blockOnly[0].startsWith("firewall: warning - blocked: 1 inbound block rule(s)"), blockOnly[0])
        assertTrue(blockOnly[1].contains("remove or disable the block rule"), blockOnly[1])
        assertTrue(blockOnly[1].contains("New-NetFirewallRule"), blockOnly[1])
        val otherBlock = lines(allowScoped + "Other app block\tblock\tC:\\Other\\app.exe\t*\t*\t6\n")
        val single = otherBlock.single()
        assertTrue(single.startsWith("firewall: ok - 1 inbound allow rule(s) for TCP 8798;"), single)
        val genericAnyBlock = lines(allowScoped + "Block all protocols\tblock\t\t\t*\t256\n")
        assertEquals(2, genericAnyBlock.size, genericAnyBlock.toString())
        assertTrue(genericAnyBlock[0].startsWith("firewall: warning - blocked: 1 inbound block rule(s)"), genericAnyBlock[0])
        assertTrue(genericAnyBlock[1].startsWith("firewall: info - 1 inbound allow rule(s)"), genericAnyBlock[1])
    }

    @Test fun windowsJavaCandidatesComeFromJavaHomeAndCorralJava() {
        val jdk = defaultWindowsJavaCandidates(
            mapOf("JAVA_HOME" to "C:\\Program Files\\Java\\jdk-17"),
            currentCommand = null,
        )
        assertTrue("c:\\program files\\java\\jdk-17\\bin\\java.exe" in jdk)
        assertTrue("c:\\program files\\java\\jdk-17\\bin\\javaw.exe" in jdk)
        val custom = defaultWindowsJavaCandidates(
            mapOf("CORRAL_JAVA" to "D:/Tools/jdk/bin/javaw.exe"),
            currentCommand = null,
        )
        assertTrue("d:\\tools\\jdk\\bin\\java.exe" in custom)
        assertTrue("d:\\tools\\jdk\\bin\\javaw.exe" in custom)
        val pathDir = createTempDirectory("firewall-java-path")
        Files.writeString(pathDir.resolve("java.exe"), "stub")
        val fromPath = defaultWindowsJavaCandidates(
            mapOf("PATH" to pathDir.toString(), "PATHEXT" to ".EXE"),
            currentCommand = null,
        )
        assertTrue(fromPath.any { it.endsWith("\\bin\\java.exe") || it.endsWith("\\java.exe") }, fromPath.toString())
        assertTrue(fromPath.any { it.endsWith("\\javaw.exe") }, fromPath.toString())
    }

    @Test fun firewalldPortListAndQueryPortParsingCoversRangesAndYesNo() {
        assertTrue(firewalldPortsAllow("8798/tcp", 8798))
        assertTrue(firewalldPortsAllow("1025-65535/tcp 1025-65535/udp", 8798))
        assertTrue(firewalldPortsAllow("yes", 8798))
        assertFalse(firewalldPortsAllow("no", 8798))
        assertFalse(firewalldPortsAllow("", 8798))
        assertFalse(firewalldPortsAllow("8798/udp", 8798))
        assertFalse(firewalldPortsAllow("8000-8797/tcp", 8798))
    }

    @Test fun linuxFirewalldEmptyInterfaceZoneFallsBackToDefaultAndWarnsOnOpenFedoraZone() {
        val calls = mutableListOf<List<String>>()
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(
                calls = calls,
                zoneOfInterface = "",
                defaultZone = "FedoraWorkstation",
                listPorts = "1025-65535/tcp 1025-65535/udp",
            ),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(
            listOf(
                listOf("/usr/bin/firewall-cmd", "--state"),
                listOf("/usr/bin/firewall-cmd", "--get-zone-of-interface=enp12s0u4"),
                listOf("/usr/bin/firewall-cmd", "--get-default-zone"),
                listOf("/usr/bin/firewall-cmd", "--zone=FedoraWorkstation", "--list-ports"),
                listOf("/usr/bin/firewall-cmd", "--zone=FedoraWorkstation", "--list-all"),
            ),
            calls,
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(
            lines[0].startsWith("firewall: warning - zone FedoraWorkstation already allows TCP 8798 from any source"),
            lines[0],
        )
        assertTrue(lines[0].contains("remove the broad port/range"), lines[0])
        assertTrue(lines[0].contains("move the interface to a stricter zone"), lines[0])
        assertTrue(lines[0].contains("cannot verify remote client paths"), lines[0])
        assertTrue(lines[1].contains("firewall-cmd --zone=FedoraWorkstation --permanent --add-rich-rule="), lines[1])
        assertEquals("firewall fix: firewall-cmd --reload", lines[2])
    }

    @Test fun linuxFirewalldWithoutInterfaceUsesDefaultZoneAndQueryPortFallback() {
        val calls = mutableListOf<List<String>>()
        val warning = firewallPostureLines(
            bindHost = "0.0.0.0",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(
                calls = calls,
                defaultZone = "public",
                listPortsExit = 1,
                queryPort = "yes",
            ),
            interfaceFor = { null },
        )
        assertEquals(
            listOf(
                listOf("/usr/bin/firewall-cmd", "--state"),
                listOf("/usr/bin/firewall-cmd", "--get-default-zone"),
                listOf("/usr/bin/firewall-cmd", "--zone=public", "--list-ports"),
                listOf("/usr/bin/firewall-cmd", "--zone=public", "--query-port=8798/tcp"),
                listOf("/usr/bin/firewall-cmd", "--zone=public", "--list-all"),
            ),
            calls,
        )
        assertTrue(warning[0].contains("zone public already allows TCP 8798 from any source"), warning[0])
        assertTrue(warning[1].contains("firewall-cmd --zone=public --permanent --add-rich-rule="), warning[1])
        val info = firewallPostureLines(
            bindHost = "0.0.0.0",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(defaultZone = "public", listPortsExit = 1, queryPort = "no"),
            interfaceFor = { null },
        )
        assertEquals(3, info.size, info.toString())
        assertTrue(
            info[0].startsWith(
                "firewall: info - firewalld active (state: running); default zone public; " +
                    "it does not allow TCP 8798 from any source;",
            ),
            info[0],
        )
        assertTrue(info[1].contains("firewall-cmd --zone=public --permanent --add-rich-rule="), info[1])
    }

    @Test fun linuxFirewalldUnknownZoneFallsBackToZoneLessFix() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(zoneOfInterface = "", defaultZone = null),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].contains("firewalld active (state: running)"), lines[0])
        assertEquals(
            "firewall fix: firewall-cmd --permanent --add-rich-rule='rule family=ipv4 " +
                "source address=<client-ip> port port=8798 protocol=tcp accept'",
            lines[1],
        )
        assertEquals("firewall fix: firewall-cmd --reload", lines[2])
    }

    @Test fun linuxUfwActiveReportsActiveAndTheExactCutoverAllowCommand() {
        val calls = mutableListOf<List<String>>()
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("ufw" to "/usr/sbin/ufw")),
            run = FirewallExec { argv ->
                calls += argv
                FirewallExecResult(0, "Status: active\nTo Action From\n8798/tcp ALLOW 100.64.0.5\n")
            },
        )
        assertEquals(listOf(listOf("/usr/sbin/ufw", "status")), calls)
        val line = lines.single()
        assertTrue(line.contains("ufw active"), line)
        assertTrue(line.contains("ufw allow proto tcp from <client-ip> to any port 8798"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
    }

    @Test fun linuxUfwInactiveReportsInformationalNoActiveFirewall() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("ufw" to "/usr/sbin/ufw")),
            run = FirewallExec { FirewallExecResult(0, "Status: inactive\n") },
        )
        val line = lines.single()
        assertTrue(line.contains("ufw inactive"), line)
        assertTrue(line.contains("reachable per binding, no host firewall active"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
    }

    @Test fun linuxFirewalldRunningReportsActiveAndTheExactCutoverCommands() {
        val calls = mutableListOf<List<String>>()
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(calls = calls, zoneOfInterface = "nm-shared", listPorts = ""),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(
            listOf(
                listOf("/usr/bin/firewall-cmd", "--state"),
                listOf("/usr/bin/firewall-cmd", "--get-zone-of-interface=enp12s0u4"),
                listOf("/usr/bin/firewall-cmd", "--zone=nm-shared", "--list-ports"),
                listOf("/usr/bin/firewall-cmd", "--zone=nm-shared", "--list-all"),
            ),
            calls,
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].contains("firewalld active (state: running)"), lines[0])
        assertTrue(lines[0].contains("zone nm-shared (interface enp12s0u4)"), lines[0])
        assertTrue(lines[0].contains("does not allow TCP 8798 from any source"), lines[0])
        assertTrue(lines[0].contains("cannot verify remote client paths"), lines[0])
        assertFalse(lines[0].contains("warning"), lines[0])
        assertEquals(
            "firewall fix: firewall-cmd --zone=nm-shared --permanent --add-rich-rule='rule family=ipv4 " +
                "source address=<client-ip> port port=8798 protocol=tcp accept'",
            lines[1],
        )
        assertEquals("firewall fix: firewall-cmd --reload", lines[2])
    }

    @Test fun linuxFirewalldZoneTargetAcceptWithCatchAllRejectIsClosed() {
        assertEquals("ACCEPT", firewalldZoneTarget("nm-shared (active)\n  target: ACCEPT\n  rich rules:\n"))
        assertEquals("default", firewalldZoneTarget("public (active)\n  target: default\n"))
        assertNull(firewalldZoneTarget("public (active)\n  ports: 8798/tcp\n"))
        val nmShared = "nm-shared (active)\n  target: ACCEPT\n  rich rules:\n    rule priority=\"32767\" reject"
        val calls = mutableListOf<List<String>>()
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(
                calls = calls,
                zoneOfInterface = "nm-shared",
                listPorts = "",
                listAll = nmShared,
            ),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(
            listOf(
                listOf("/usr/bin/firewall-cmd", "--state"),
                listOf("/usr/bin/firewall-cmd", "--get-zone-of-interface=enp12s0u4"),
                listOf("/usr/bin/firewall-cmd", "--zone=nm-shared", "--list-ports"),
                listOf("/usr/bin/firewall-cmd", "--zone=nm-shared", "--list-all"),
            ),
            calls,
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].contains("zone nm-shared (interface enp12s0u4)"), lines[0])
        assertTrue(lines[0].contains("does not allow TCP 8798 from any source"), lines[0])
        assertTrue(lines[1].contains("firewall-cmd --zone=nm-shared --permanent --add-rich-rule="), lines[1])
        assertEquals("firewall fix: firewall-cmd --reload", lines[2])
        assertFalse(lines.any { it.contains("accepts all traffic") || it.contains("target is ACCEPT") }, lines.toString())
        assertTrue(isFirewalldCatchAllReject("rule priority=\"32767\" reject"))
        assertTrue(isFirewalldCatchAllReject("rule priority=\"32767\" drop"))
        assertTrue(isFirewalldCatchAllReject("rule priority=\"32767\" reject type=\"icmp-host-prohibited\""))
        assertTrue(isFirewalldCatchAllReject("rule priority=\"32767\" reject limit value=\"5/m\""))
        assertTrue(isFirewalldCatchAllReject("rule priority=\"32767\" drop limit value=\"5/m\""))
        assertTrue(isFirewalldCatchAllReject("rule priority=\"32767\" log prefix=\"deny\" level=\"info\" reject"))
        assertTrue(isFirewalldCatchAllReject("Rule priority=\"32767\" audit DROP"))
        assertTrue(isFirewalldCatchAllReject("rule family=\"ipv4\" reject", "ipv4"))
        assertTrue(isFirewalldCatchAllReject("rule family=\"ipv6\" reject", "ipv6"))
        assertFalse(isFirewalldCatchAllReject("rule family=\"ipv6\" reject", "ipv4"))
        assertFalse(isFirewalldCatchAllReject("rule family=\"ipv4\" reject", "ipv6"))
        assertFalse(isFirewalldCatchAllReject("rule protocol value=\"udp\" reject"))
        assertFalse(isFirewalldCatchAllReject("rule icmp-type name=\"echo-request\" reject"))
        assertFalse(isFirewalldCatchAllReject("rule priority=\"32767\" icmp-block name=\"echo-request\" reject"))
        assertFalse(isFirewalldCatchAllReject("rule family=\"ipv4\" source address=\"10.0.0.5\" reject"))
        assertFalse(isFirewalldCatchAllReject("rule family=\"ipv4\" port port=\"22\" protocol=\"tcp\" drop"))
        assertFalse(isFirewalldCatchAllReject("rule family=\"ipv4\" service name=\"ssh\" reject"))
        assertFalse(isFirewalldCatchAllReject("rule priority=\"32767\" accept"))
    }

    @Test fun linuxFirewalldCatchAllRespectsBindAddressFamily() {
        val familyMatch = "trusted (active)\n  target: ACCEPT\n  rich rules:\n    rule family=\"ipv4\" reject"
        val v4Closed = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(zoneOfInterface = "trusted", listPorts = "", listAll = familyMatch),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(3, v4Closed.size, v4Closed.toString())
        assertFalse(v4Closed.any { it.contains("accepts all traffic") }, v4Closed.toString())

        val familyMismatch = "trusted (active)\n  target: ACCEPT\n  rich rules:\n    rule family=\"ipv6\" reject"
        val v4Open = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(zoneOfInterface = "trusted", listPorts = "", listAll = familyMismatch),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(3, v4Open.size, v4Open.toString())
        assertTrue(v4Open[0].startsWith("firewall: warning - zone trusted accepts all traffic from any source"), v4Open[0])

        val v6Closed = firewallPostureLines(
            bindHost = "2001:db8::10",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(zoneOfInterface = "trusted", listPorts = "", listAll = familyMismatch),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(3, v6Closed.size, v6Closed.toString())
        assertFalse(v6Closed.any { it.contains("accepts all traffic") }, v6Closed.toString())
        val v6Open = firewallPostureLines(
            bindHost = "2001:db8::10",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(zoneOfInterface = "trusted", listPorts = "", listAll = familyMatch),
            interfaceFor = { "enp12s0u4" },
        )
        assertTrue(v6Open[0].startsWith("firewall: warning - zone trusted accepts all traffic from any source"), v6Open[0])
        assertEquals("ipv4", firewalldBindFamily("192.168.1.20"))
        assertEquals("ipv6", firewalldBindFamily("2001:db8::10"))
        assertNull(firewalldBindFamily("example.com"))
    }

    @Test fun linuxFirewalldZoneTargetAcceptWithoutCatchAllIsOpen() {
        val trusted = "trusted (active)\n  target: ACCEPT\n  rich rules:\n"
        val calls = mutableListOf<List<String>>()
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(
                calls = calls,
                zoneOfInterface = "trusted",
                listPorts = "",
                listAll = trusted,
            ),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(
            listOf(
                listOf("/usr/bin/firewall-cmd", "--state"),
                listOf("/usr/bin/firewall-cmd", "--get-zone-of-interface=enp12s0u4"),
                listOf("/usr/bin/firewall-cmd", "--zone=trusted", "--list-ports"),
                listOf("/usr/bin/firewall-cmd", "--zone=trusted", "--list-all"),
            ),
            calls,
        )
        assertEquals(3, lines.size, lines.toString())
        assertTrue(
            lines[0].startsWith(
                "firewall: warning - zone trusted accepts all traffic from any source on interface enp12s0u4;",
            ),
            lines[0],
        )
        assertTrue(lines[0].contains("move the interface to a stricter zone"), lines[0])
        assertTrue(lines[0].contains("cannot verify remote client paths"), lines[0])
        assertTrue(lines[1].contains("move the interface to a stricter zone"), lines[1])
        assertTrue(lines[1].contains("--change-interface=enp12s0u4"), lines[1])
        assertFalse(lines[1].contains("--add-rich-rule"), lines[1])
        assertEquals("firewall fix: firewall-cmd --reload", lines[2])
        assertFalse(lines.any { it.contains("does not allow TCP 8798 from any source") }, lines.toString())
    }

    @Test fun linuxFirewalldTargetAcceptWithConstrainedRejectStillWarnsOpen() {
        val cases = listOf(
            "trusted (active)\n  target: ACCEPT\n  rich rules:\n    rule family=\"ipv4\" source address=\"10.0.0.5\" reject",
            "trusted (active)\n  target: ACCEPT\n  rich rules:\n    rule family=\"ipv4\" port port=\"22\" protocol=\"tcp\" drop",
            "trusted (active)\n  target: ACCEPT\n  rich rules:\n    rule family=\"ipv4\" service name=\"ssh\" reject",
        )
        for (body in cases) {
            val lines = firewallPostureLines(
                bindHost = "192.168.1.20",
                port = 8798,
                windows = false,
                find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
                run = firewalldStub(zoneOfInterface = "trusted", listPorts = "", listAll = body),
                interfaceFor = { "enp12s0u4" },
            )
            assertEquals(3, lines.size, lines.toString())
            assertTrue(
                lines[0].startsWith("firewall: warning - zone trusted accepts all traffic from any source"),
                lines[0],
            )
            assertTrue(lines[1].contains("--change-interface=enp12s0u4"), lines[1])
            assertFalse(lines.any { it.contains("--add-rich-rule") }, lines.toString())
        }
        val dropCatchAll = "trusted (active)\n  target: ACCEPT\n  rich rules:\n    rule priority=\"32767\" drop"
        val closed = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = firewalldStub(zoneOfInterface = "trusted", listPorts = "", listAll = dropCatchAll),
            interfaceFor = { "enp12s0u4" },
        )
        assertEquals(3, closed.size, closed.toString())
        assertFalse(closed.any { it.contains("accepts all traffic") }, closed.toString())
        assertTrue(closed[1].contains("--zone=trusted --permanent --add-rich-rule="), closed[1])
    }

    @Test fun linuxFirewalldNotRunningReportsInactiveAndNoActiveFirewall() {
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("firewall-cmd" to "/usr/bin/firewall-cmd")),
            run = FirewallExec { FirewallExecResult(252, "FirewallD is not running\n") },
        )
        val line = lines.single()
        assertTrue(line.contains("firewalld not running (inactive)"), line)
        assertTrue(line.contains("reachable per binding, no host firewall active"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
    }

    @Test fun linuxNftablesOnlyDegradesToRootNeededWithManualCommand() {
        var ran = false
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("nft" to "/usr/sbin/nft")),
            run = FirewallExec { ran = true; FirewallExecResult(0, "") },
        )
        assertFalse(ran, "nftables inspection must not be attempted unprivileged here")
        val line = lines.single()
        assertTrue(line.contains("nftables inspection needs root"), line)
        assertTrue(line.contains("sudo nft list ruleset"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
    }

    @Test fun linuxIptablesOnlyDegradesToRootNeededWithManualCommand() {
        val lines = firewallPostureLines(
            bindHost = "192.168.1.20",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("iptables" to "/usr/sbin/iptables")),
            run = FirewallExec { FirewallExecResult(0, "") },
        )
        val line = lines.single()
        assertTrue(line.contains("iptables inspection needs root"), line)
        assertTrue(line.contains("sudo iptables -S"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
    }

    @Test fun linuxUfwNeedingRootDegradesWithItsManualCommand() {
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = false,
            find = fakeFind(mapOf("ufw" to "/usr/sbin/ufw")),
            run = FirewallExec {
                FirewallExecResult(1, "ERROR: You need to be root to run this script\n")
            },
        )
        val line = lines.single()
        assertTrue(line.contains("ufw inspection needs root"), line)
        assertTrue(line.contains("sudo ufw status"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
        assertFalse(line.contains("FAIL"), line)
    }

    @Test fun linuxMissingToolsIsOneCouldNotInspectLine() {
        var ran = false
        val lines = firewallPostureLines(
            bindHost = "100.64.24.55",
            port = 8798,
            windows = false,
            find = { null },
            run = FirewallExec { ran = true; FirewallExecResult(0, "") },
        )
        assertFalse(ran)
        assertEquals(1, lines.size, lines.toString())
        val line = lines.single()
        assertTrue(line.startsWith("firewall: could not inspect -"), line)
        assertTrue(line.contains("ufw, firewall-cmd, nft, iptables absent"), line)
        assertTrue(line.contains("cannot verify remote client paths"), line)
        assertFalse(line.contains("FAIL"), line)
    }

    @Test fun localFirewallConfigUsesDaemonConfigAndItsDefaults() {
        val custom = DaemonConfig(
            fileValues = mapOf("CORRAL_BIND" to "0.0.0.0", "CORRAL_PORT" to "9000"),
            inherited = emptyMap(),
        )
        assertEquals(FirewallLocalConfig("0.0.0.0", 9000), localFirewallConfig(custom))
        val defaults = DaemonConfig(fileValues = emptyMap(), inherited = emptyMap())
        assertEquals(FirewallLocalConfig("127.0.0.1", 8798), localFirewallConfig(defaults))
        val env = DaemonConfig(
            fileValues = emptyMap(),
            inherited = mapOf("CORRAL_BIND" to "100.64.24.55", "CORRAL_PORT" to "9001"),
        )
        assertEquals(FirewallLocalConfig("100.64.24.55", 9001), localFirewallConfig(env))
    }

    @Test fun resolveFirewallProgramFindsAPathextExeInPath() {
        val dir = createTempDirectory("firewall-path")
        val exe = dir.resolve("powershell.exe")
        Files.writeString(exe, "stub")
        exe.toFile().setExecutable(true)
        val found = resolveFirewallProgram(
            "powershell",
            mapOf("PATH" to dir.toString(), "PATHEXT" to ".CMD;.EXE"),
            windows = true,
        )
        assertEquals(exe.toString(), found)
    }

    @Test fun resolveFirewallProgramSkipsEmptyDotAndRelativePathEntriesOnPosix() {
        val dir = createTempDirectory("firewall-path-posix")
        val exe = dir.resolve("ufw")
        Files.writeString(exe, "stub")
        exe.toFile().setExecutable(true)
        val workflowCwd = Path.of("").toAbsolutePath()
        val rel = runCatching { workflowCwd.relativize(dir.toAbsolutePath()).toString() }.getOrNull()
        assertTrue(!rel.isNullOrEmpty(), "expected a relative path from $workflowCwd to $dir")
        val path = listOf("", ".", rel, dir.toString()).joinToString(File.pathSeparator)
        val found = resolveFirewallProgram("ufw", mapOf("PATH" to path), windows = false)
        assertEquals(exe.toString(), found, "relative entries must be skipped; the absolute entry wins")
        assertNull(resolveFirewallProgram("ufw", mapOf("PATH" to "$rel"), windows = false))
        assertNull(resolveFirewallProgram("ufw", mapOf("PATH" to ".${File.pathSeparator}$rel"), windows = false))
        assertNull(resolveFirewallProgram("ufw", mapOf("PATH" to "${File.pathSeparator}$rel"), windows = false))
    }

    @Test fun windowsPowershellDiscoverySkipsEmptyDotAndRelativePathEntries() {
        val absDir = createTempDirectory("firewall-ps-abs")
        val absExe = absDir.resolve("powershell.exe")
        Files.writeString(absExe, "stub")
        absExe.toFile().setExecutable(true)
        val relDir = createTempDirectory("firewall-ps-rel")
        val relExe = relDir.resolve("powershell.exe")
        Files.writeString(relExe, "stub")
        relExe.toFile().setExecutable(true)
        val cwd = Path.of("").toAbsolutePath()
        val rel = runCatching { cwd.relativize(relDir.toAbsolutePath()).toString() }.getOrNull()
        assertTrue(!rel.isNullOrEmpty(), "expected a relative path from $cwd to $relDir")
        val path = listOf("", ".", rel, absDir.toString()).joinToString(File.pathSeparator)
        val found = resolveFirewallProgram(
            "powershell.exe",
            mapOf("PATH" to path, "PATHEXT" to ".EXE"),
            windows = true,
        )
        assertEquals(absExe.toString(), found, "relative entries must be skipped; the absolute entry wins")
        assertNull(
            resolveFirewallProgram(
                "powershell.exe",
                mapOf("PATH" to "$rel${File.pathSeparator}.", "PATHEXT" to ".EXE"),
                windows = true,
            ),
        )
    }

    @Test fun cliDoctorPrintsTheLocalFirewallPostureWithoutChangingItsExitCode() {
        val home = createTempDirectory("firewall-cli")
        val rulesPath = home.resolve(".config/corral/rules")
        RulesFile.write(GateRules(setOf("devices"), setOf("-P")), rulesPath)
        val envPath = home.resolve(".config/corral/daemon.env")
        Files.writeString(envPath, "CORRAL_BIND=100.64.24.55\nCORRAL_PORT=8798\n")
        val fakeAdb = home.resolve("Android/Sdk/platform-tools/adb")
        Files.createDirectories(fakeAdb.parent)
        Files.writeString(fakeAdb, "fake adb\n")
        fakeAdb.toFile().setExecutable(true)

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        fun respond(exchange: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/devices") { respond(it, 200, "[]") }
        server.createContext("/api/status") {
            respond(it, 200, """{"devices":[],"adb":"adb","version":"test","demo":false,"pid":1}""")
        }
        server.createContext("/api/doctor") { respond(it, 200, """{"adb":"adb","layers":[]}""") }
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
        try {
            val java = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val emptyPath = createTempDirectory("firewall-cli-path")
            val pb = ProcessBuilder(
                java, "-Duser.home=$home", "-cp", System.getProperty("java.class.path"),
                "dev.corral.CorralCli", "doctor",
            )
            val childEnv = pb.environment()
            listOf(
                "CORRAL_URL", "CORRAL_ENV_FILE", "CORRAL_BIND", "CORRAL_PORT", "CORRAL_RULES",
                "CORRAL_ADB", "ANDROID_HOME", "ANDROID_SDK_ROOT", "LOCALAPPDATA",
            ).forEach { childEnv.remove(it) }
            childEnv["CORRAL_URL"] = "http://127.0.0.1:${server.address.port}"
            childEnv["PATH"] = emptyPath.toString()
            val p = pb.start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val err = p.errorStream.bufferedReader().use { it.readText() }
            assertTrue(p.waitFor(20, TimeUnit.SECONDS), "doctor hung")
            assertEquals(0, p.exitValue(), "firewall posture must never change the doctor exit code; out=$out err=$err")
            assertTrue(out.contains("firewall: could not inspect -"), out)
            assertTrue(out.contains("cannot verify remote client paths"), out)
            assertTrue(out.contains("daemon: ok"), out)
            assertTrue(out.contains("rules: ok"), out)
        } finally {
            server.stop(0)
        }
    }
}
