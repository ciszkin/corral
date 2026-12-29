package dev.corral

import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * Doctor's inbound-firewall posture check, local daemon host only. It is read-only and advisory:
 * no line here is ever a doctor failure, so the existing checks and exit code semantics stand.
 * The fix hints below are the exact commands taught by CUTOVER.md, "Reaching the daemon from
 * other machines"; `port` is substituted so a non-default CORRAL_PORT still gets a usable hint.
 */
internal const val FIREWALL_LOCAL_ONLY =
    "local host inspection only - cannot verify remote client paths"

internal const val FIREWALL_COMMAND_TIMEOUT_SECONDS = 8L

internal const val WINDOWS_FIREWALL_QUERY_MISSING =
    "PowerShell was not found; install PowerShell or run the firewall check manually"

internal val POWERSHELL_CANDIDATES = listOf("powershell.exe", "powershell", "pwsh.exe", "pwsh")

internal data class FirewallExecResult(
    val exitCode: Int?,
    val output: String = "",
    val launchError: String? = null,
)

internal fun interface FirewallExec {
    fun run(argv: List<String>): FirewallExecResult
}

internal fun newNetFirewallRuleCommand(port: Int): String =
    "New-NetFirewallRule -DisplayName 'Corral from my laptop' -Direction Inbound -Protocol TCP " +
        "-LocalPort $port -RemoteAddress <client-ip> -Action Allow"

internal fun ufwAllowCommand(port: Int): String =
    "ufw allow proto tcp from <client-ip> to any port $port"

internal fun firewalldRichRuleCommand(port: Int, zone: String? = null): String {
    val zoneArg = zone?.takeIf { it.isNotBlank() }?.let { " --zone=${firewallAscii(it)}" }.orEmpty()
    return "firewall-cmd$zoneArg --permanent --add-rich-rule='rule family=ipv4 source address=<client-ip> " +
        "port port=$port protocol=tcp accept'"
}

/** The effective bind/port the local daemon record (daemon.env > environment > default) names. */
internal data class FirewallLocalConfig(val bindHost: String, val port: Int)

internal fun localFirewallConfig(config: DaemonConfig = DaemonConfig()): FirewallLocalConfig =
    FirewallLocalConfig(
        bindHost = config.get("CORRAL_BIND").trim().ifEmpty { DAEMON_HOST },
        port = parsePort(config.get("CORRAL_PORT")) ?: 8798,
    )

/** The local interface that owns [bindHost], for firewalld's per-interface zone lookup. */
internal fun interfaceNameForBindHost(bindHost: String): String? {
    val addr = parseIpLiteral(bindHost.trim()) ?: return null
    if (addr.isAnyLocalAddress) return null
    return runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        while (interfaces.hasMoreElements()) {
            val nif = interfaces.nextElement()
            val addrs = nif.inetAddresses
            while (addrs.hasMoreElements()) {
                if (addrs.nextElement().address.contentEquals(addr.address)) return@runCatching nif.name
            }
        }
        null
    }.getOrNull()
}

/** Whether a firewalld `--list-ports` value (or a `--query-port` yes/no) allows TCP [port]. */
internal fun firewalldPortsAllow(output: String, port: Int): Boolean {
    val text = output.trim().lowercase()
    if (text == "yes") return true
    if (text.isEmpty() || text == "no") return false
    for (token in text.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }) {
        val parts = token.split('/')
        if (parts.size != 2 || parts[1] != "tcp") continue
        val span = parts[0]
        val dash = span.indexOf('-')
        if (dash < 0) {
            if (span.toIntOrNull() == port) return true
        } else {
            val start = span.substring(0, dash).toIntOrNull() ?: continue
            val end = span.substring(dash + 1).toIntOrNull() ?: continue
            if (port in start..end) return true
        }
    }
    return false
}

/** Normalizes a Windows executable/application path for case- and slash-insensitive comparison. */
internal fun normalizeWindowsApplicationPath(raw: String): String =
    raw.trim().trim('"').replace('/', '\\').lowercase()

/** Expands `%NAME%` environment-variable spellings in a Windows program path when known. */
internal fun expandWindowsEnvironmentVariables(
    raw: String,
    env: Map<String, String> = System.getenv(),
): String {
    val trimmed = raw.trim()
    if ('%' !in trimmed) return trimmed
    val values = env.entries.associate { it.key.lowercase() to it.value }
    return Regex("%([^%]+)%").replace(trimmed) { match ->
        values[match.groupValues[1].lowercase()] ?: match.value
    }
}

/** File name portion of a Windows program path, lowercased; used to spot java.exe/javaw.exe. */
internal fun windowsApplicationFileName(raw: String): String =
    normalizeWindowsApplicationPath(raw).substringAfterLast('\\')

/** Option (a) of review 68 finding 3: every java.exe/javaw.exe program rule is relevant. */
internal fun isJavaNamedWindowsApplication(
    raw: String,
    env: Map<String, String> = System.getenv(),
): Boolean = windowsApplicationFileName(expandWindowsEnvironmentVariables(raw, env)) in
    setOf("java.exe", "javaw.exe")

/** Absolute Windows command interpreter: %SystemRoot%\System32\cmd.exe (never a bare/PATH name). */
internal fun windowsCmdExe(env: Map<String, String> = System.getenv()): String {
    val root = env.entries.firstOrNull { it.key.equals("SystemRoot", ignoreCase = true) }?.value
        ?.trim()
        ?.replace('/', '\\')
        ?.trimEnd('\\')
    val absolute = root != null && (
        (root.length > 2 && root[0].isLetter() && root[1] == ':' && root[2] == '\\') ||
            root.startsWith("\\\\")
        )
    val base = if (absolute) root!! else "C:\\Windows"
    return "$base\\System32\\cmd.exe"
}

/**
 * The bind literal to map to its network profile, or null when the all-profiles fallback is
 * right: `0.0.0.0` / `::` (all interfaces), a host name, or anything not an IP literal.
 */
internal fun firewallProfileBindAddress(bindHost: String): String? {
    val trimmed = bindHost.trim()
    val addr = runCatching { parseIpLiteral(trimmed) }.getOrNull() ?: return null
    if (addr.isAnyLocalAddress) return null
    return trimmed
}

/** The java.exe / javaw.exe pair in [path]'s directory, or empty when [path] is not a Java launcher. */
internal fun javaExecutableAliases(path: String): Set<String> {
    val cleaned = path.trim().trim('"')
    if (cleaned.isEmpty()) return emptySet()
    val normalized = cleaned.replace('/', '\\')
    val split = normalized.lastIndexOf('\\')
    if (split <= 0) return emptySet()
    val name = normalized.substring(split + 1).lowercase()
    if (name !in setOf("java", "java.exe", "javaw", "javaw.exe")) return emptySet()
    val dir = normalized.substring(0, split)
    return setOf(
        normalizeWindowsApplicationPath("$dir\\java.exe"),
        normalizeWindowsApplicationPath("$dir\\javaw.exe"),
    )
}

/**
 * Java/javaw paths a Windows firewall program rule may name for this daemon: the current CLI Java
 * (corral.bat and corral-daemon.bat resolve the same JDK in the normal install), CORRAL_JAVA, and
 * JAVA_HOME, always as both java.exe and javaw.exe siblings.
 */
internal fun defaultWindowsJavaCandidates(
    env: Map<String, String> = System.getenv(),
    currentCommand: String? = ProcessHandle.current().info().command().orElse(null),
): Set<String> = buildSet {
    fun addPath(path: String?) {
        path?.takeIf { it.isNotBlank() }?.let { addAll(javaExecutableAliases(it)) }
    }
    addPath(currentCommand)
    env.entries.firstOrNull { it.key.equals("CORRAL_JAVA", ignoreCase = true) }?.value?.let(::addPath)
    env.entries.firstOrNull { it.key.equals("JAVA_HOME", ignoreCase = true) }?.value?.let { home ->
        addPath("$home\\bin\\java.exe")
        addPath("$home/bin/java.exe")
    }
    addPath(resolveFirewallProgram("java", env, windows = true))
}

internal fun windowsFirewallApplicationMatches(applicationName: String, javaCandidates: Set<String>): Boolean {
    val app = normalizeWindowsApplicationPath(applicationName)
    if (app.isEmpty() || app == "*") return true
    return javaCandidates.any { normalizeWindowsApplicationPath(it) == app }
}

/**
 * Doctor lines for the inbound-firewall posture, in output order. A loopback bind gets the one
 * short skip line; every non-loopback line carries [FIREWALL_LOCAL_ONLY].
 */
internal fun firewallPostureLines(
    bindHost: String,
    port: Int = 8798,
    windows: Boolean = isWindows,
    env: Map<String, String> = System.getenv(),
    find: ((String) -> String?)? = null,
    run: FirewallExec? = null,
    interfaceFor: (String) -> String? = ::interfaceNameForBindHost,
    windowsJavaCandidates: Set<String> = defaultWindowsJavaCandidates(env),
): List<String> {
    if (bindHostIsLoopback(bindHost)) {
        return listOf("firewall: loopback bind: firewall check not applicable")
    }
    val lookup = find ?: { name -> resolveFirewallProgram(name, env, windows) }
    val exec = run ?: FirewallExec { argv -> runFirewallCommand(argv, env) }
    return if (windows) windowsFirewallLines(port, bindHost, lookup, exec, env, windowsJavaCandidates)
    else linuxFirewallLines(bindHost, port, lookup, exec, interfaceFor)
}

private fun windowsFirewallLines(
    port: Int,
    bindHost: String,
    find: (String) -> String?,
    run: FirewallExec,
    env: Map<String, String>,
    windowsJavaCandidates: Set<String>,
): List<String> {
    val powershell = POWERSHELL_CANDIDATES.firstNotNullOfOrNull(find)
        ?: return listOf(couldNotInspect(WINDOWS_FIREWALL_QUERY_MISSING))
    // Spawn through the absolute %SystemRoot%\System32\cmd.exe: a bare "cmd.exe" is searched in
    // the Java folder and the CURRENT DIRECTORY first (review 68 finding 2: a planted cmd.exe ran).
    // cmd.exe /c stays because directly starting powershell.exe from Java intermittently made the
    // CLI JVM disappear while the child kept running; the script is one -Command argv element and
    // has no embedded double quotes.
    val script = windowsFirewallQuery(firewallProfileBindAddress(bindHost))
    val argv = listOf(windowsCmdExe(env), "/c", powershell, "-NoProfile", "-NonInteractive", "-Command", script)
    val result = run.run(argv)
    if (result.exitCode == null) {
        return listOf(couldNotInspect("PowerShell firewall query could not run (${result.launchError ?: "launch failed"})"))
    }
    if (result.exitCode != 0) {
        val detail = firewallAscii(result.output).ifEmpty { "exit ${result.exitCode}" }
        return listOf(couldNotInspect("PowerShell firewall query failed ($detail)"))
    }
    // A specific bind is governed by its interface's profile; 0.0.0.0/::, host-name binds and a
    // failed mapping fall back to the all-active-profiles behavior (never guess).
    val bindProfile = parseWindowsFirewallBindProfile(result.output)
    val profiles = bindProfile?.let { listOf(it) }
        ?: parseWindowsFirewallProfileStates(result.output)
    val profileLines = profiles.map(::windowsFirewallProfileLine)
    val rules = parseWindowsFirewallRules(result.output)
        .filter { rule ->
            bindProfile == null || rule.profileMask == null ||
                (rule.profileMask and bindProfile.profileType) != 0
        }
        .filter { it.appliesToWindowsJava(port, windowsJavaCandidates, env) }
    val blocks = rules.filter { it.isBlock }
    val allows = rules.filterNot { it.isBlock }
    val offProfiles = profiles.filter { it.firewallEnabled == false }.map { windowsFirewallProfileName(it.profileType) }
    val defaultAllowProfiles = profiles.filter { it.defaultInboundAction == 1 }.map { windowsFirewallProfileName(it.profileType) }
    val blockAllProfiles = profiles.filter { it.blockAllInbound == true }.map { windowsFirewallProfileName(it.profileType) }
    val stateWarnings = buildList {
        if (offProfiles.isNotEmpty()) add(
            "firewall: warning - firewall off: the daemon is reachable from any source " +
                "(profile ${offProfiles.joinToString(", ")}); $FIREWALL_LOCAL_ONLY",
        )
        // With a matching block rule the block rule decides under default-inbound-allow, so the
        // port is not exposed by the default action; do not warn that it is reachable.
        if (defaultAllowProfiles.isNotEmpty() && blocks.isEmpty()) add(
            "firewall: warning - default inbound allow: the daemon is reachable from any source " +
                "(profile ${defaultAllowProfiles.joinToString(", ")}); $FIREWALL_LOCAL_ONLY",
        )
        if (blockAllProfiles.isNotEmpty()) add(
            "firewall: warning - block all inbound: remote clients time out " +
                "(profile ${blockAllProfiles.joinToString(", ")}); $FIREWALL_LOCAL_ONLY",
        )
    }
    val stateLabels = buildList {
        if (offProfiles.isNotEmpty()) add("firewall off")
        if (defaultAllowProfiles.isNotEmpty()) add("default inbound allow")
        if (blockAllProfiles.isNotEmpty()) add("block all inbound")
    }
    val stateOverridesRules = stateLabels.isNotEmpty()
    if (rules.isEmpty()) {
        val missing = if (stateOverridesRules) emptyList() else listOf(
            "firewall: warning - no matching allow rule for inbound TCP $port " +
                "(Windows default-deny: remote clients time out); $FIREWALL_LOCAL_ONLY",
            "firewall fix: ${newNetFirewallRuleCommand(port)}",
        )
        return profileLines + stateWarnings + missing
    }
    val blockLines = if (blocks.isEmpty()) emptyList() else {
        val scope = blocks.flatMap { it.remoteScopes }.distinct().joinToString(", ").ifEmpty { "Any" }
        val programs = programRulePaths(blocks, env)
        if (offProfiles.isNotEmpty()) {
            // Firewall off: no rule applies, including block rules.
            listOf(
                "firewall: info - ${blocks.size} inbound block rule(s) for TCP $port; " +
                    "remote-address scope: $scope$programs; (not in effect while firewall off); " +
                    FIREWALL_LOCAL_ONLY,
            )
        } else {
            listOf(
                "firewall: warning - blocked: ${blocks.size} inbound block rule(s) for TCP $port; " +
                    "remote-address scope: $scope$programs; Windows block rules win over allow rules, " +
                    "so remote clients time out; $FIREWALL_LOCAL_ONLY",
            )
        }
    }
    if (allows.isEmpty()) {
        return when {
            blocks.isNotEmpty() && offProfiles.isNotEmpty() ->
                profileLines + stateWarnings + blockLines
            blocks.isNotEmpty() && defaultAllowProfiles.isNotEmpty() ->
                profileLines + stateWarnings + blockLines + listOf(
                    "firewall fix: 1) set the profile's default inbound action to Block (needs elevation): " +
                        "Set-NetFirewallProfile -Profile <profile> -DefaultInboundAction Block",
                    "firewall fix: 2) then remove or disable the block rule in Windows Defender Firewall",
                    "firewall fix: 3) then add the scoped allow rule: ${newNetFirewallRuleCommand(port)}",
                    "firewall fix: alternatively, narrow the block rule's RemoteAddress so it excludes the client",
                )
            blocks.isNotEmpty() -> profileLines + stateWarnings + blockLines + listOf(
                "firewall fix: remove or disable the block rule in Windows Defender Firewall, " +
                    "then add a scoped allow rule: ${newNetFirewallRuleCommand(port)}",
            )
            stateOverridesRules -> profileLines + stateWarnings
            else -> profileLines + stateWarnings + listOf(
                "firewall: warning - no matching allow rule for inbound TCP $port " +
                    "(Windows default-deny: remote clients time out); $FIREWALL_LOCAL_ONLY",
                "firewall fix: ${newNetFirewallRuleCommand(port)}",
            )
        }
    }
    val scope = allows.flatMap { it.remoteScopes }.distinct().joinToString(", ").ifEmpty { "Any" }
    val programs = programRulePaths(allows, env)
    val count = allows.size
    val allowAny = allows.any { rule -> rule.remoteScopes.any(::isAllowAnyScope) }
    val stateClause = if (stateOverridesRules)
        "; (not in effect while ${stateLabels.joinToString(", ")})" else ""
    val allowLine = when {
        blocks.isNotEmpty() ->
            "firewall: info - $count inbound allow rule(s) for TCP $port; " +
                "remote-address scope: $scope$programs$stateClause; superseded by the block rule(s) above; " +
                FIREWALL_LOCAL_ONLY
        stateOverridesRules ->
            "firewall: info - $count inbound allow rule(s) for TCP $port; " +
                "remote-address scope: $scope$programs$stateClause; $FIREWALL_LOCAL_ONLY"
        allowAny ->
            "firewall: warning - $count inbound allow rule(s) for TCP $port; " +
                "remote-address scope: $scope$programs; allow-any scope on a non-loopback bind exposes the daemon; " +
                FIREWALL_LOCAL_ONLY
        else ->
            "firewall: ok - $count inbound allow rule(s) for TCP $port; " +
                "remote-address scope: $scope$programs; $FIREWALL_LOCAL_ONLY"
    }
    return profileLines + stateWarnings + blockLines + allowLine
}

private fun programRulePaths(rules: List<WindowsFirewallRule>, env: Map<String, String>): String {
    val paths = rules.mapNotNull { rule ->
        val raw = rule.application.trim().trim('"')
        if (raw.isEmpty() || raw == "*") null
        else firewallAscii(expandWindowsEnvironmentVariables(raw, env), max = 240)
    }.distinct()
    return if (paths.isEmpty()) "" else "; program rule(s): ${paths.joinToString(", ")}"
}

internal data class WindowsFirewallProfileState(
    val profileType: Int,
    val firewallEnabled: Boolean?,
    val blockAllInbound: Boolean?,
    val defaultInboundAction: Int?,
)

internal fun windowsFirewallProfileName(type: Int): String = when (type) {
    1 -> "Domain"
    2 -> "Private"
    4 -> "Public"
    else -> "profile $type"
}

internal fun windowsFirewallProfileLine(state: WindowsFirewallProfileState): String {
    val enabled = state.firewallEnabled?.toString() ?: "unknown"
    val blockAll = state.blockAllInbound?.toString() ?: "unknown"
    val action = state.defaultInboundAction?.toString() ?: "unknown"
    return "firewall: profile ${windowsFirewallProfileName(state.profileType)} (${state.profileType}): " +
        "FirewallEnabled=$enabled BlockAllInboundTraffic=$blockAll DefaultInboundAction=$action; " +
        FIREWALL_LOCAL_ONLY
}

private fun parseWindowsFirewallProfileRow(line: String): WindowsFirewallProfileState? {
    val parts = line.split('\t')
    val type = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return null
    fun boolAt(index: Int): Boolean? = when (parts.getOrNull(index)?.trim()?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> null
    }
    return WindowsFirewallProfileState(
        profileType = type,
        firewallEnabled = boolAt(2),
        blockAllInbound = boolAt(3),
        defaultInboundAction = parts.getOrNull(4)?.trim()?.toIntOrNull(),
    )
}

internal fun parseWindowsFirewallProfileStates(output: String): List<WindowsFirewallProfileState> =
    output.lineSequence()
        .map { it.trimEnd('\r', '\n') }
        .filter { it.startsWith("PROFILE\t") }
        .mapNotNull(::parseWindowsFirewallProfileRow)
        .toList()

/** The bind interface's mapped profile row, or null when mapping failed/was skipped. */
internal fun parseWindowsFirewallBindProfile(output: String): WindowsFirewallProfileState? =
    output.lineSequence()
        .map { it.trimEnd('\r', '\n') }
        .firstOrNull { it.startsWith("BINDPROFILE\t") }
        ?.let(::parseWindowsFirewallProfileRow)
        ?.takeIf { it.profileType in setOf(1, 2, 4) }

internal data class WindowsFirewallRule(
    val displayName: String,
    val remoteScopes: List<String>,
    val action: String = "allow",
    /** Raw COM ApplicationName: blank or `*` means any program, otherwise an executable path. */
    val application: String = "*",
    /** Raw COM LocalPorts: blank or `*` means any port, otherwise comma-separated ports/ranges. */
    val localPorts: String = "*",
    /** COM Protocol: 6 = TCP, 256 = Any. */
    val protocol: Int = 6,
    /** COM Profiles bitmask (1 Domain, 2 Private, 4 Public); null when an older row omits it. */
    val profileMask: Int? = null,
) {
    val isBlock: Boolean get() = action == "block"

    /**
     * Whether this rule governs the daemon port and program. Generic (all-program) rules count
     * when they are TCP or name the port explicitly: Windows ships many protocol-Any, all-port
     * inbound rules for Store/package apps (ApplicationName visible as blank) that are scoped
     * inside Windows itself, and treating those as daemon exposure would make every Windows host
     * warn forever. Program rules count when the file name is java.exe/javaw.exe regardless of
     * path (option (a), review 68 finding 3: the daemon's task-environment Java can differ from
     * the CLI's candidates, and %VAR%-spelled paths must still surface); other programs' rules
     * are ignored. Candidate matches are kept as a fallback.
     */
    fun appliesToWindowsJava(
        port: Int,
        javaCandidates: Set<String>,
        env: Map<String, String> = System.getenv(),
    ): Boolean {
        if (protocol != 6 && protocol != 256) return false
        if (!windowsFirewallPortMatches(localPorts, port)) return false
        val expanded = expandWindowsEnvironmentVariables(application, env)
        val app = normalizeWindowsApplicationPath(expanded)
        if (app.isEmpty() || app == "*") {
            val explicitPort = localPorts.trim().let { it.isNotEmpty() && it != "*" }
            return protocol == 6 || explicitPort || isBlock
        }
        if (isJavaNamedWindowsApplication(application, env)) return true
        return windowsFirewallApplicationMatches(application, javaCandidates)
    }
}

/** Whether a COM LocalPorts value (blank/`*` any, list, or `a-b` ranges) covers TCP [port]. */
internal fun windowsFirewallPortMatches(localPorts: String, port: Int): Boolean {
    val text = localPorts.trim()
    if (text.isEmpty() || text == "*") return true
    for (token in text.split(',')) {
        val entry = token.trim()
        if (entry.isEmpty()) continue
        val dash = entry.indexOf('-')
        if (dash < 0) {
            if (entry.toIntOrNull() == port) return true
        } else if (dash == entry.lastIndexOf('-')) {
            val start = entry.substring(0, dash).trim().toIntOrNull() ?: continue
            val end = entry.substring(dash + 1).trim().toIntOrNull() ?: continue
            if (port in start..end) return true
        }
    }
    return false
}

/**
 * Parses the tab-separated rows emitted by [windowsFirewallQuery]:
 * `displayName<TAB>action<TAB>application<TAB>localPorts<TAB>remote1,remote2<TAB>protocol<TAB>profiles`.
 * A missing trailing profiles column is kept as null (matches any bind profile), so an older row
 * still works. The legacy two-column `displayName<TAB>remote` shape is still accepted as an
 * allow/TCP rule with any program and port. A blank remote column is Windows' default scope
 * (Any), never treated as safe scope. The COM policy reports a one-address scope as `A-B`;
 * normalize identical endpoints back to `A`.
 */
internal fun parseWindowsFirewallRules(output: String): List<WindowsFirewallRule> =
    output.lineSequence()
        .map { it.trimEnd('\r', '\n') }
        .filter {
            it.isNotBlank() && !it.startsWith("PROFILE\t") && !it.startsWith("BINDPROFILE\t")
        }
        .map { line ->
            val parts = line.split('\t')
            val name = firewallAscii(parts[0]).ifEmpty { "(unnamed rule)" }
            if (parts.size >= 6) {
                WindowsFirewallRule(
                    displayName = name,
                    remoteScopes = parseWindowsFirewallScopes(parts[4]),
                    action = normalizeWindowsFirewallAction(parts[1]),
                    application = parts[2].trim().ifEmpty { "*" },
                    localPorts = parts[3].trim(),
                    protocol = parts[5].trim().toIntOrNull() ?: 6,
                    profileMask = if (parts.size >= 7) parts[6].trim().toIntOrNull() else null,
                )
            } else {
                val rawScope = if (parts.size >= 2) parts.last() else ""
                WindowsFirewallRule(name, parseWindowsFirewallScopes(rawScope))
            }
        }
        .toList()

private fun parseWindowsFirewallScopes(raw: String): List<String> =
    raw.split(',')
        .map(::normalizeWindowsFirewallScope)
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf("Any") }

private fun normalizeWindowsFirewallAction(raw: String): String =
    when (raw.trim().lowercase()) {
        "0", "block" -> "block"
        else -> "allow"
    }

internal fun normalizeWindowsFirewallScope(raw: String): String {
    val scope = firewallAscii(raw).ifEmpty { return "Any" }
    if (scope == "*") return "Any"
    val dash = scope.indexOf('-')
    if (dash <= 0 || dash != scope.lastIndexOf('-')) return scope
    val start = scope.substring(0, dash).trim()
    val end = scope.substring(dash + 1).trim()
    return if (start.isNotEmpty() && start == end && (start.contains('.') || start.contains(':'))) start else scope
}

internal fun isAllowAnyScope(scope: String): Boolean = when (scope.trim().lowercase()) {
    "", "any", "*", "0.0.0.0/0", "::/0", "internet" -> true
    else -> false
}

// HNetCfg.FwPolicy2 COM is used instead of Get-NetFirewallRule/Get-NetFirewallPortFilter:
// the NetSecurity cmdlets took 22-38s on a normal Windows box (each rule is a CIM call) and
// exceeded the runner's 8s budget; the in-process COM rule collection answers in under a second.
// The query returns every enabled inbound rule for TCP or Any protocol on the active profile,
// with action (allow/block), program, port filter and remote scope; Kotlin applies the port,
// program and block/allow classification so the rules are unit-testable without PowerShell.
// No double quotes: ProcessBuilder's -Command argument would strip them on Windows.
private fun windowsFirewallQuery(bindAddress: String?): String {
    val bind = (bindAddress ?: "").replace("'", "''")
    val bindMapping =
        "\$bind = '$bind'; " +
            "if (\$bind -ne '') { try { " +
            "\$ip = Get-NetIPAddress -IPAddress \$bind -ErrorAction Stop | Select-Object -First 1; " +
            "if (\$ip) { \$alias = [string]\$ip.InterfaceAlias; " +
            "\$cp = Get-NetConnectionProfile -InterfaceAlias \$alias -ErrorAction Stop | Select-Object -First 1; " +
            "if (\$cp) { \$cat = [string]\$cp.NetworkCategory; \$bt = 0; " +
            "if (\$cat -eq 'DomainAuthenticated') { \$bt = 1 } elseif (\$cat -eq 'Private') { \$bt = 2 } " +
            "elseif (\$cat -eq 'Public') { \$bt = 4 }; " +
            "if (\$bt -ne 0) { \$ben = 'unknown'; \$bba = 'unknown'; \$bda = 'unknown'; " +
            "try { \$ben = [string]([bool]\$fw.FirewallEnabled(\$bt)); " +
            "\$bba = [string]([bool]\$fw.BlockAllInboundTraffic(\$bt)); " +
            "\$bda = [string]([int]\$fw.DefaultInboundAction(\$bt)) } catch { }; " +
            "Write-Output ('BINDPROFILE{0}{1}{0}{2}{0}{3}{0}{4}' -f [char]9, [string]\$bt, \$ben, \$bba, \$bda) } } } } catch { } }; "
    return "\$ErrorActionPreference = 'Stop'; try { " +
        "\$fw = New-Object -ComObject HNetCfg.FwPolicy2; " +
        "\$act = [int]\$fw.CurrentProfileTypes; " +
        bindMapping +
        "foreach (\$t in 1,2,4) { if ((\$act -band \$t) -ne 0) { " +
        "\$en = 'unknown'; \$ba = 'unknown'; \$da = 'unknown'; " +
        "try { \$en = [string]([bool]\$fw.FirewallEnabled(\$t)); " +
        "\$ba = [string]([bool]\$fw.BlockAllInboundTraffic(\$t)); " +
        "\$da = [string]([int]\$fw.DefaultInboundAction(\$t)) } catch { }; " +
        "Write-Output ('PROFILE{0}{1}{0}{2}{0}{3}{0}{4}' -f [char]9, [string]\$t, \$en, \$ba, \$da) } }; " +
        "foreach (\$r in \$fw.Rules) { " +
        "if (-not \$r.Enabled -or \$r.Direction -ne 1) { continue }; " +
        "if (\$r.Action -ne 1 -and \$r.Action -ne 0) { continue }; " +
        "if (\$r.Protocol -ne 6 -and \$r.Protocol -ne 256) { continue }; " +
        "if ((\$r.Profiles -band \$act) -eq 0) { continue }; " +
        "\$kind = 'block'; if (\$r.Action -eq 1) { \$kind = 'allow' }; " +
        "Write-Output ('{0}{1}{2}{1}{3}{1}{4}{1}{5}{1}{6}{1}{7}' -f \$r.Name, [char]9, \$kind, " +
        "[string]\$r.ApplicationName, [string]\$r.LocalPorts, \$r.RemoteAddresses, \$r.Protocol, \$r.Profiles) " +
        "} } catch { [Console]::Error.WriteLine(\$_.Exception.Message); exit 1 }"
}

/**
 * Linux probes are deliberately unprivileged: `ufw status` and `firewall-cmd --state` answer
 * without root on a normal desktop. Raw nftables/iptables inspection needs root, so when those
 * are the only tools the caller gets a manual command instead of a failed invocation.
 */
private fun linuxFirewallLines(
    bindHost: String,
    port: Int,
    find: (String) -> String?,
    run: FirewallExec,
    interfaceFor: (String) -> String?,
): List<String> {
    val ufw = find("ufw")
    val firewalld = find("firewall-cmd")
    var ufwActive: Boolean? = null
    var firewalldActive: Boolean? = null
    var rootNeeded: String? = null
    val failures = mutableListOf<String>()

    if (ufw != null) {
        val r = run.run(listOf(ufw, "status"))
        val out = r.output
        val lower = out.lowercase()
        when {
            r.exitCode == null ->
                failures += "ufw could not run (${r.launchError ?: "launch failed"})"
            looksLikeRootRequired(lower) ->
                rootNeeded = "ufw inspection needs root; check manually: sudo ufw status"
            r.exitCode != 0 ->
                failures += "ufw status failed (exit ${r.exitCode}: ${firewallAscii(out).ifEmpty { "no output" }})"
            lower.contains("status: active") -> ufwActive = true
            lower.contains("status: inactive") -> ufwActive = false
            else -> failures += "ufw status output unreadable"
        }
    }
    if (firewalld != null) {
        val r = run.run(listOf(firewalld, "--state"))
        val out = r.output.trim()
        val lower = out.lowercase()
        when {
            r.exitCode == null ->
                failures += "firewall-cmd could not run (${r.launchError ?: "launch failed"})"
            looksLikeRootRequired(lower) ->
                rootNeeded = "firewalld inspection needs root; check manually: sudo firewall-cmd --state"
            lower.contains("not running") -> firewalldActive = false
            r.exitCode == 0 && lower == "running" -> firewalldActive = true
            r.exitCode != 0 ->
                failures += "firewall-cmd --state failed (exit ${r.exitCode}: ${firewallAscii(out).ifEmpty { "no output" }})"
            else -> failures += "firewall-cmd --state output unreadable"
        }
    }

    if (ufwActive == true) {
        return listOf(
            "firewall: info - ufw active; verify it allows inbound TCP $port from your client; " +
                "if missing: ${ufwAllowCommand(port)}; $FIREWALL_LOCAL_ONLY",
        )
    }
    if (firewalldActive == true && firewalld != null) {
        return firewalldPostureLines(firewalld, bindHost, port, run, interfaceFor)
    }
    if (rootNeeded != null) return listOf("firewall: info - $rootNeeded; $FIREWALL_LOCAL_ONLY")
    if (ufw != null || firewalld != null) {
        if (failures.isNotEmpty()) return listOf(couldNotInspect(failures.joinToString("; ")))
        val states = buildList {
            if (ufwActive == false) add("ufw inactive")
            if (firewalldActive == false) add("firewalld not running (inactive)")
        }
        return if (states.isEmpty()) {
            listOf(couldNotInspect("firewall status unavailable"))
        } else {
            listOf(
                "firewall: info - ${states.joinToString("; ")}; " +
                    "reachable per binding, no host firewall active; $FIREWALL_LOCAL_ONLY",
            )
        }
    }

    val nft = find("nft")
    val iptables = find("iptables")
    return when {
        nft != null && iptables != null -> listOf(
            "firewall: info - nftables/iptables inspection needs root; check manually: " +
                "sudo nft list ruleset or sudo iptables -S; $FIREWALL_LOCAL_ONLY",
        )
        nft != null -> listOf(
            "firewall: info - nftables inspection needs root; check manually: sudo nft list ruleset; " +
                FIREWALL_LOCAL_ONLY,
        )
        iptables != null -> listOf(
            "firewall: info - iptables inspection needs root; check manually: sudo iptables -S; " +
                FIREWALL_LOCAL_ONLY,
        )
        else -> listOf(couldNotInspect("no firewall inspection tool found (ufw, firewall-cmd, nft, iptables absent)"))
    }
}

/**
 * firewalld's default zone (FedoraWorkstation on Fedora, public on servers) may already allow the
 * daemon port to everyone, in which case a scoped rich rule changes nothing. Resolve the zone
 * actually bound to the daemon's interface first (`--get-zone-of-interface`; empty means the
 * default zone), then read its port list unprivileged. Every fix line pins `--zone=<zone>`.
 */
private fun firewalldPostureLines(
    firewalld: String,
    bindHost: String,
    port: Int,
    run: FirewallExec,
    interfaceFor: (String) -> String?,
): List<String> {
    val iface = runCatching { interfaceFor(bindHost) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    var zone: String? = null
    if (iface != null) {
        zone = firewallZoneToken(run.run(listOf(firewalld, "--get-zone-of-interface=$iface")))
    }
    if (zone == null) {
        zone = firewallZoneToken(run.run(listOf(firewalld, "--get-default-zone")))
    }
    if (zone == null) {
        return listOf(
            "firewall: info - firewalld active (state: running); verify it allows inbound TCP $port " +
                "from your client; $FIREWALL_LOCAL_ONLY",
            "firewall fix: ${firewalldRichRuleCommand(port)}",
            "firewall fix: firewall-cmd --reload",
        )
    }
    val fixLines = listOf(
        "firewall fix: ${firewalldRichRuleCommand(port, zone)}",
        "firewall fix: firewall-cmd --reload",
    )
    val broadlyAllows = firewalldBroadlyAllows(firewalld, zone, port, run)
    val listAll = run.run(listOf(firewalld, "--zone=$zone", "--list-all"))
    val listAllText = if (listAll.exitCode == 0) listAll.output else null
    val target = listAllText?.let(::firewalldZoneTarget)
    val bindFamily = firewalldBindFamily(bindHost)
    val catchAllReject = listAllText != null && firewalldHasCatchAllReject(listAllText, bindFamily)
    val zoneOpen = target.equals("ACCEPT", ignoreCase = true) && !catchAllReject
    if (zoneOpen) {
        val where = if (iface != null) " on interface $iface" else ""
        val ifaceArg = iface ?: "<iface>"
        return listOf(
            "firewall: warning - zone $zone accepts all traffic from any source$where; a scoped rich rule " +
                "cannot restrict a zone whose target is ACCEPT - move the interface to a stricter zone; " +
                FIREWALL_LOCAL_ONLY,
            "firewall fix: move the interface to a stricter zone: firewall-cmd --permanent " +
                "--zone=<stricter-zone> --change-interface=$ifaceArg",
            "firewall fix: firewall-cmd --reload",
        )
    }
    if (broadlyAllows == true) {
        val where = if (iface != null) " on interface $iface" else ""
        return listOf(
            "firewall: warning - zone $zone already allows TCP $port from any source$where; " +
                "remove the broad port/range from zone $zone or move the interface to a stricter " +
                "zone before a scoped rich rule can restrict it; $FIREWALL_LOCAL_ONLY",
        ) + fixLines
    }
    val label = if (iface != null) "zone $zone (interface $iface)" else "default zone $zone"
    val state = if (broadlyAllows == false) "; it does not allow TCP $port from any source" else ""
    return listOf(
        "firewall: info - firewalld active (state: running); $label$state; " +
            "verify it allows inbound TCP $port from your client; $FIREWALL_LOCAL_ONLY",
    ) + fixLines
}

/** Reads `target:` from a firewalld `--list-all` body (e.g. `default`, `ACCEPT`, `DROP`). */
internal fun firewalldZoneTarget(output: String): String? =
    output.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("target:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/** Rich-rule lines listed under `rich rules:` in a `--list-all` body. */
internal fun firewalldRichRules(output: String): List<String> {
    val lines = output.lines()
    val header = lines.indexOfFirst { it.trim().startsWith("rich rules:", ignoreCase = true) }
    if (header < 0) return emptyList()
    return lines.drop(header + 1)
        .map { it.trim() }
        .filter { it.startsWith("rule ", ignoreCase = true) }
}

/** The address family of the daemon bind literal: `ipv4`, `ipv6`, or null when not a literal. */
internal fun firewalldBindFamily(bindHost: String): String? {
    val addr = runCatching { parseIpLiteral(bindHost.trim()) }.getOrNull() ?: return null
    return when (addr.address.size) {
        4 -> "ipv4"
        16 -> "ipv6"
        else -> null
    }
}

/**
 * A catch-all reject/drop rich rule contains only `rule`, optional `priority=...`, optional
 * `log ...` / `audit`, and the action `reject`/`drop` with optional `type=...` / `limit value=...`.
 * It closes the zone despite `target: ACCEPT` (Fedora's stock nm-shared uses
 * `rule priority="32767" reject`). Any other element (family not matching the bind, source,
 * destination, port, service, protocol, icmp-type, icmp-block, forward-port, masquerade, ...)
 * makes it scoped and it does not count.
 */
internal fun isFirewalldCatchAllReject(rule: String, bindFamily: String? = "ipv4"): Boolean {
    val tokens = rule.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.firstOrNull() != "rule") return false
    var action: String? = null
    var seenLog = false
    var expectLimitValue = false
    var i = 1
    while (i < tokens.size) {
        val token = tokens[i]
        if (expectLimitValue) {
            if (!token.startsWith("value=")) return false
            expectLimitValue = false
            i++
            continue
        }
        when {
            token.startsWith("priority=") -> { /* allowed priority element */ }
            token.startsWith("family=") -> {
                val family = token.substringAfter('=').trim('"')
                if (bindFamily == null || family != bindFamily) return false
            }
            token == "log" -> seenLog = true
            token == "audit" -> { /* optional audit element */ }
            token.startsWith("prefix=") || token.startsWith("level=") -> {
                if (!seenLog) return false
            }
            token.startsWith("type=") -> {
                if (action == null) return false
            }
            token == "limit" -> expectLimitValue = true
            token == "reject" || token == "drop" -> {
                if (action != null) return false
                action = token
            }
            else -> return false
        }
        i++
    }
    if (expectLimitValue) return false
    return action == "reject" || action == "drop"
}

internal fun firewalldHasCatchAllReject(output: String, bindFamily: String? = "ipv4"): Boolean =
    firewalldRichRules(output).any { isFirewalldCatchAllReject(it, bindFamily) }

private fun firewallZoneToken(result: FirewallExecResult): String? {
    if (result.exitCode != 0) return null
    val first = result.output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
    val token = firewallAscii(first)
    return token.takeIf { it.isNotEmpty() && ' ' !in it && '\t' !in it }
}

/** True/False when the zone's ports could be read; null when firewalld could not answer. */
private fun firewalldBroadlyAllows(
    firewalld: String,
    zone: String,
    port: Int,
    run: FirewallExec,
): Boolean? {
    val listed = run.run(listOf(firewalld, "--zone=$zone", "--list-ports"))
    if (listed.exitCode == 0) return firewalldPortsAllow(listed.output, port)
    val queried = run.run(listOf(firewalld, "--zone=$zone", "--query-port=$port/tcp"))
    return when {
        queried.exitCode == null -> null
        firewalldPortsAllow(queried.output, port) -> true
        queried.exitCode == 1 || queried.output.trim().lowercase() == "no" -> false
        queried.exitCode == 0 -> false
        else -> null
    }
}

private fun looksLikeRootRequired(lowerOutput: String): Boolean = listOf(
    "need to be root", "must be root", "requires root", "needs root",
    "permission denied", "operation not permitted", "authorization failed", "not authorized",
).any { it in lowerOutput }

private fun couldNotInspect(reason: String): String =
    "firewall: could not inspect - ${firewallAscii(reason).ifEmpty { "inspection tooling unavailable" }}; " +
        FIREWALL_LOCAL_ONLY

/** One ASCII line for any tool text, so doctor output stays ASCII and cannot inject a new line. */
internal fun firewallAscii(text: String, max: Int = 160): String {
    val oneLine = text.replace(Regex("\\s+"), " ").trim()
    val clean = buildString {
        oneLine.forEach { c -> append(if (c.code in 0x20..0x7E) c else '?') }
    }
    return if (clean.length <= max) clean else clean.take(max - 3) + "..."
}

/**
 * PATH lookup for firewall tooling. Windows checks PATHEXT and uses the same PowerShell order as
 * the installer (`powershell.exe`, `powershell`, `pwsh.exe`, `pwsh`); POSIX scans PATH for an
 * executable file. No directory is guessed and no shell is invoked.
 */
internal fun resolveFirewallProgram(
    name: String,
    env: Map<String, String> = System.getenv(),
    windows: Boolean = isWindows,
): String? {
    val path = env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value ?: return null
    val extensions = if (windows) {
        (env.entries.firstOrNull { it.key.equals("PATHEXT", ignoreCase = true) }?.value
            ?: ".COM;.EXE;.BAT;.CMD")
            .split(';')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
    } else emptyList()
    val names = if (windows && !name.contains('.')) listOf(name) + extensions.map { name + it } else listOf(name)
    for (dir in path.split(File.pathSeparator)) {
        val base = dir.trim().trim('"')
        // Mirror corral-daemon.bat's find_java: skip empty, ".", and non-absolute PATH entries.
        // A relative entry resolves against doctor's working directory, where a planted tool
        // could run as root-owned tooling (review 67 finding 3).
        if (base.isEmpty() || base == "." || !File(base).isAbsolute) continue
        for (candidate in names) {
            val file = File(base, candidate)
            if (file.isFile && (windows || file.canExecute())) return file.path
        }
    }
    return null
}

/** Bounded, read-only command execution for the posture probes. Never throws out of doctor. */
internal fun runFirewallCommand(
    argv: List<String>,
    env: Map<String, String> = System.getenv(),
    timeoutSeconds: Long = FIREWALL_COMMAND_TIMEOUT_SECONDS,
): FirewallExecResult {
    var process: Process? = null
    var outFile: java.nio.file.Path? = null
    return try {
        outFile = java.nio.file.Files.createTempFile("corral-firewall-", ".out")
        val pb = ProcessBuilder(argv).redirectErrorStream(true).redirectOutput(outFile.toFile())
        pb.environment().clear()
        pb.environment().putAll(env)
        val p = pb.start()
        process = p
        // Do not close p.outputStream here: closing the child's stdin immediately after start can
        // make Windows terminate this JVM while the PowerShell child is still running (seen on the
        // real box). PowerShell -Command never waits for stdin, so leaving the pipe open is safe.
        val finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            p.destroyForcibly()
            runCatching { p.waitFor(1, TimeUnit.SECONDS) }
            val out = runCatching { java.nio.file.Files.readString(outFile) }.getOrDefault("")
            FirewallExecResult(null, out, "timed out after ${timeoutSeconds}s")
        } else {
            val out = runCatching { java.nio.file.Files.readString(outFile) }.getOrDefault("")
            FirewallExecResult(p.exitValue(), out)
        }
    } catch (e: Exception) {
        runCatching { process?.destroyForcibly() }
        FirewallExecResult(null, "", e.message ?: e.javaClass.simpleName)
    } finally {
        runCatching { outFile?.let(java.nio.file.Files::deleteIfExists) }
    }
}
