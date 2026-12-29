package dev.corral

import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Row 109: the interactive installer front end (`corral install`).
 *
 * The prompts are scripted here in Kotlin so Windows and POSIX share one prompt shape; the writes
 * are delegated to the shipped `scripts/install.sh` (the bundle's install.sh beside the jar, or the
 * source tree's scripts/install.sh). Nothing is written before the `Proceed? [y/N]` gate, and EOF
 * at any prompt exits 130 with the filesystem untouched.
 */
internal enum class InstallProfile(val canonical: String, val role: String, val artifacts: String) {
    AGENT("agent", "client / agent machine", "CLI + adb shims + gradle gate + record + skill; no daemon"),
    MONITOR("monitor", "console-only monitor box", "console only; no daemon, gates, CLI or skill"),
    BOTH("both", "device host (winbox-style)", "daemon + console + gates");

    companion object {
        fun parse(raw: String?): InstallProfile? = when (raw?.trim()?.lowercase()) {
            null, "" -> BOTH
            "agent" -> AGENT
            "monitor" -> MONITOR
            "both" -> BOTH
            else -> null
        }
    }
}

internal data class InstallPromptPlatform(val windows: Boolean)

private class PromptInputEnded : Exception()

/**
 * True on MINGW/MSYS/Cygwin, matching install.sh's `uname -s` probe. Runs the probe through bash
 * (install.sh runs under bash, and on Windows a bare shell-script `uname` on PATH is not a PE image
 * the JVM can start); falls back to `uname` direct, then os.name when no shell is available.
 */
internal fun detectInstallPlatform(env: Map<String, String> = System.getenv()): InstallPromptPlatform {
    fun probe(argv: List<String>): String? = runCatching {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }.trim()
        val rc = process.waitFor()
        text.takeIf { rc == 0 && it.isNotEmpty() }
    }.getOrNull()
    val uname = probe(listOf("bash", "-c", "uname -s"))
        ?: probe(listOf("uname", "-s"))
    val os = System.getProperty("os.name").orEmpty()
    val windows = when {
        uname != null && uname.isNotEmpty() ->
            uname.startsWith("MINGW", true) || uname.startsWith("MSYS", true) || uname.startsWith("CYGWIN", true)
        else -> os.startsWith("Windows", true)
    }
    return InstallPromptPlatform(windows)
}

private fun pathEntries(env: Map<String, String>): List<String> =
    (env["PATH"] ?: "").split(File.pathSeparatorChar).mapNotNull { it.trim().trim('"').takeIf(String::isNotEmpty) }

private fun firstExistingFile(candidates: List<Path>): String? =
    candidates.firstOrNull { Files.isRegularFile(it) }?.toString()

/** Same detection order as install.sh's detect_java: JAVA_HOME, PATH, then $HOME/.sdkman. */
internal fun detectInstallJava(env: Map<String, String>, root: Path, windows: Boolean): String? {
    val names = if (windows) listOf("java.exe", "java") else listOf("java")
    val out = mutableListOf<Path>()
    env["JAVA_HOME"]?.takeIf { it.isNotBlank() }?.let { home ->
        for (name in names) out.add(Path.of(home, "bin", name))
    }
    for (entry in pathEntries(env)) for (name in names) out.add(Path.of(entry, name))
    for (name in names) out.add(root.resolve(".sdkman/candidates/java/current/bin").resolve(name))
    return firstExistingFile(out)
}

/**
 * Same detection order as install.sh's detect_adb. A --home/sandbox root deliberately ignores
 * ANDROID_HOME/ANDROID_SDK_ROOT and PATH (install_sdk_shim rewrites the resolved adb); the default
 * root probes the environment, the root's own SDK and PATH.
 */
internal fun detectInstallAdb(
    env: Map<String, String>,
    root: Path,
    windows: Boolean,
    homeArgActive: Boolean,
): String? {
    val names = if (windows) listOf("adb.exe", "adb") else listOf("adb")
    fun sdkCandidates(sdkRoot: String): List<Path> =
        names.flatMap { listOf(Path.of("$sdkRoot/platform-tools", it)) }
    val out = mutableListOf<Path>()
    if (!homeArgActive) {
        env["ANDROID_HOME"]?.takeIf { it.isNotBlank() }?.let { out.addAll(sdkCandidates(it)) }
        env["ANDROID_SDK_ROOT"]?.takeIf { it.isNotBlank() }?.let { out.addAll(sdkCandidates(it)) }
    }
    out.addAll(sdkCandidates(root.resolve("Android/Sdk").toString()))
    if (windows) out.addAll(sdkCandidates(root.resolve("AppData/Local/Android/Sdk").toString()))
    if (!homeArgActive) {
        for (entry in pathEntries(env)) for (name in names) out.add(Path.of(entry, name))
    }
    return firstExistingFile(out)
}

/** The same UI-jar resolution install.sh uses: CORRAL_UI_JAR, then the bundle, then the build dir. */
internal fun installUiJarPresent(env: Map<String, String>, installScript: Path): Boolean {
    env["CORRAL_UI_JAR"]?.takeIf { it.isNotBlank() }?.let {
        return Files.isRegularFile(Path.of(it))
    }
    val scriptDir = installScript.toAbsolutePath().normalize().parent ?: return false
    if (Files.isRegularFile(scriptDir.resolve("corral-ui-all.jar"))) return true
    val repoRoot = scriptDir.parent ?: return false
    return Files.isRegularFile(repoRoot.resolve("corral-ui/build/libs/corral-ui-all.jar"))
}

/** The adb wrapper's record_usable rule, mirrored from install.sh. Requires a scheme. */
internal fun installRecordUsable(url: String): Boolean {
    if (!url.contains("://")) return false
    var auth = url.substringAfter("://")
    auth = auth.substringBefore('/')
    auth = auth.substringBefore('?')
    auth = auth.substringBefore('#')
    auth = auth.substringAfterLast('@')
    if (auth.isEmpty()) return false
    if (auth.startsWith("[")) {
        val rest = auth.substring(1)
        val close = rest.indexOf(']')
        if (close < 0 || rest.substring(0, close).isEmpty()) return false
        val after = rest.substring(close + 1)
        if (after.isNotEmpty() && !after.startsWith(":")) return false
    } else {
        if (auth.count { it == ':' } > 1) return false
        val host = if (auth.contains(':')) auth.substringBefore(':') else auth
        if (host.isEmpty()) return false
    }
    return true
}

/** Normalize a scheme-less URL with http:// and refuse a value record_usable would still skip. */
internal fun normalizeInstallUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
    return withScheme.takeIf(::installRecordUsable)
}

/** Cut the host exactly as install.sh's client_url_host does (bracketed IPv6 kept bracketed). */
internal fun installUrlHost(url: String): String {
    var rest = url
    when {
        rest.contains("://") -> rest = rest.substringAfter("://")
        rest.startsWith("//") -> rest = rest.substring(2)
    }
    rest = rest.substringBefore('/')
    rest = rest.substringBefore('?')
    rest = rest.substringBefore('#')
    rest = rest.substringAfterLast('@')
    if (rest.startsWith("[")) {
        val close = rest.indexOf(']')
        if (close >= 0) return rest.substring(0, close + 1)
        return rest
    }
    return rest.substringBefore(':')
}

/** install.sh's client_host_loopback set, applied to installUrlHost's host. */
internal fun installUrlHostIsLoopback(host: String): Boolean {
    val h = host.removePrefix("[").removeSuffix("]").lowercase().removeSuffix(".")
    return h.isEmpty() || h == "localhost" || h == "::1" || h == "0.0.0.0" ||
        h == "::ffff:0.0.0.0" || h == "::ffff:0:0" || h.startsWith("127.") ||
        h.startsWith("::ffff:127.") || h.startsWith("::ffff:7f")
}

internal fun installUrlIsLoopback(url: String): Boolean = installUrlHostIsLoopback(installUrlHost(url))

/** Same shape check as install.sh's `--adb-socket` case: tcp:<host>:<port>. */
internal fun validInstallAdbSocket(socket: String): Boolean =
    socket.startsWith("tcp:") && socket.indexOf(':', 4) >= 4

/** Same strict 43-char base64url rule token shape check as install.sh's valid_token_shape. */
internal fun validInstallRuleToken(token: String): Boolean =
    token.length == 43 && token.all {
        it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-'
    }

internal data class InstallPlan(
    val profile: InstallProfile,
    val root: String,
    val java: String,
    val adb: String?,
    val sdkShim: Boolean,
    val sdkShimAsked: Boolean,
    val console: Boolean,
    val url: String?,
    val socket: String?,
    val ruleToken: String?,
    val windows: Boolean,
    val homeArg: Boolean,
    val installScript: Path,
)

/** Human-readable summary of exactly what the delegated installer will write. Never prints a token. */
internal fun installSummaryLines(plan: InstallPlan): List<String> {
    val root = plan.root
    val bin = "$root/bin"
    val cfg = "$root/.config/corral"
    val lines = mutableListOf<String>()
    lines += "  profile: ${plan.profile.canonical} (${plan.profile.role}) - ${plan.profile.artifacts}"
    lines += "  install root: $root"
    lines += "  java: ${plan.java}"
    if (plan.profile != InstallProfile.MONITOR) {
        lines += "  adb: ${plan.adb ?: "none (installer warns; no devices until one is installed)"}"
        if (plan.sdkShimAsked) lines += "  sdk adb shim: ${if (plan.sdkShim) "yes" else "no (--no-sdk-shim)"}"
    }
    if (plan.profile != InstallProfile.AGENT) lines += "  console: ${if (plan.console) "yes" else "no (--no-ui)"}"
    if (plan.profile == InstallProfile.AGENT) {
        lines += "  daemon URL: ${plan.url}"
        lines += "  adb socket: ${plan.socket ?: "derived tcp:<host>:5037"}"
    }
    lines += "Will write:"
    when (plan.profile) {
        InstallProfile.AGENT -> {
            lines += "  $root/.corral/corral-daemon-all.jar (CLI jar)"
            if (plan.windows) {
                lines += "  $bin/corral.bat + $bin/adb-wrapper.bat (Windows shims)"
            } else {
                lines += "  $bin/corral + $bin/adb (CLI + adb wrapper shims)"
            }
            if (plan.sdkShimAsked && plan.sdkShim && plan.adb != null)
                lines += "  SDK adb shim at ${File(plan.adb).parent}/adb (real kept as adb.real)"
            lines += "  $root/.gradle/init.d/corral-gate.gradle.kts + $cfg/gradle-tasks (absent-only)"
            lines += "  $cfg/rules (absent-only)"
            lines += "  $cfg/url (CORRAL_URL=${plan.url}, ADB_SERVER_SOCKET=${plan.socket ?: "tcp:<host>:5037"})"
            if (!plan.windows) lines += "  ~/.bashrc/~/.zshrc exports: PATH, CORRAL_REAL_ADB, CORRAL_URL, ADB_SERVER_SOCKET"
            if (plan.ruleToken != null) {
                lines += "  $cfg/access (0600; supplied CORRAL_RULE_TOKEN written; a differing stored line is replaced)"
            } else {
                lines += "  no access file now - copy the daemon host's CORRAL_RULE_TOKEN into $cfg/access later"
            }
            lines += "  $root/.agents/skills/corral/SKILL.md + hash sidecar; ~/.claude/skills/corral link"
            lines += "  no daemon, console jar/shim/launcher, daemon.env, systemd unit or Scheduled Task"
        }
        InstallProfile.MONITOR -> {
            if (plan.console) {
                lines += "  $root/.corral/corral-ui-all.jar (console jar)"
                if (plan.windows) {
                    lines += "  $bin/corral-ui.bat (Windows console launcher; Start Menu and desktop shortcuts + Add/Remove Programs entry)"
                } else {
                    lines += "  $bin/corral-ui (console shim) + ~/.local/share/applications/corral-ui.desktop launcher"
                    lines += "  ~/.local/share/icons/corral.png + .sha"
                }
            } else {
                lines += "  no console: --no-ui leaves the monitor profile with nothing to install (install.sh exits non-zero)"
            }
            lines += "  no daemon jar, CLI/adb shims, gradle gate/rules, record, access file, daemon.env, unit/task or skill"
            lines += "  monitor token: session-only - paste it into the console connection dialog (never written)"
        }
        InstallProfile.BOTH -> {
            lines += "  $root/.corral/corral-daemon-all.jar"
            if (plan.console) lines += "  $root/.corral/corral-ui-all.jar"
            if (plan.windows) {
                lines += "  $bin/corral.bat + $bin/adb-wrapper.bat + $bin/corral-daemon.bat" +
                    if (plan.console) " + $bin/corral-ui.bat (Windows shims + launchers)"
                    else " (Windows shims + launcher)"
            } else {
                lines += "  $bin/corral + $bin/adb" + if (plan.console) " + $bin/corral-ui + ~/.local/share/applications/corral-ui.desktop" else ""
            }
            if (plan.sdkShimAsked && plan.sdkShim && plan.adb != null)
                lines += "  SDK adb shim at ${File(plan.adb).parent}/adb (real kept as adb.real)"
            lines += "  $root/.agents/skills/corral/SKILL.md + hash sidecar; ~/.claude/skills/corral link"
            lines += "  $root/.gradle/init.d/corral-gate.gradle.kts + $cfg/gradle-tasks (absent-only)"
            lines += "  $cfg/rules (absent-only)"
            lines += "  $cfg/access (0600; both tokens minted fill-missing-only; existing lines never clobbered)"
            lines += "  $cfg/daemon.env (absent-only)"
            if (plan.windows) {
                lines += "  Scheduled Task CorralDaemon (no systemd unit on Windows)"
            } else {
                lines += "  ~/.config/systemd/user/corral.service (enabled/restarted; skipped in a sandbox/no user session)"
            }
            if (!plan.windows) lines += "  ~/.bashrc/~/.zshrc exports: PATH, CORRAL_REAL_ADB"
        }
    }
    return lines
}

private fun printInstallHelp(out: PrintStream) {
    out.println("usage: corral install [--home DIR]")
    out.println()
    out.println("Interactive installer for Corral. Plain line prompts (one question per line, defaults")
    out.println("shown in [brackets]) ask what to install and which values to use, print a summary of")
    out.println("exactly what will be written, and require confirmation at Proceed? [y/N] before any write.")
    out.println("Answering anything but yes, or EOF/Ctrl-C, leaves the filesystem untouched.")
    out.println()
    out.println("Profiles:")
    out.println("  agent    client/agent machine: CLI + adb shims + gradle gate + record + skill; no daemon")
    out.println("  monitor  console-only monitor box: console only; no daemon, gates, CLI or skill")
    out.println("  both     device host (winbox-style; default): daemon + console + gates")
    out.println()
    out.println("Values collected: install root ([\$HOME] or --home), java, adb, SDK shim (POSIX),")
    out.println("console (when the UI jar is present), and for agent: daemon URL, loopback adb socket")
    out.println("and an optional rule token written only to ~/.config/corral/access (0600).")
    out.println()
    out.println("The writes are delegated to scripts/install.sh (bundle or source tree; override with")
    out.println("CORRAL_INSTALL_SH). Ctrl-C or EOF at any prompt exits 130.")
}

internal fun findInstallScript(
    env: Map<String, String>,
    userDir: Path = Path.of("").toAbsolutePath(),
    codeSource: Path? = codeSourceLocation(),
): Path? {
    env["CORRAL_INSTALL_SH"]?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
        val p = Path.of(value)
        return p.takeIf { Files.isRegularFile(it) }
    }
    val starts = listOf(userDir, codeSource).filterNotNull()
    for (start in starts) {
        var dir: Path? = (if (Files.isRegularFile(start)) start.parent else start)?.toAbsolutePath()?.normalize()
        while (dir != null) {
            val candidates = listOf(dir.resolve("scripts/install.sh"), dir.resolve("install.sh"))
            candidates.firstOrNull { Files.isRegularFile(it) }?.let { return it }
            dir = dir.parent
        }
    }
    return null
}

private fun codeSourceLocation(): Path? = runCatching {
    val location = CorralCli::class.java.protectionDomain?.codeSource?.location ?: return null
    Path.of(location.toURI())
}.getOrNull()

internal fun runInstallCommand(args: List<String>): Int {
    val reader = System.`in`.bufferedReader(StandardCharsets.UTF_8)
    return runInstall(args, System.getenv(), System.out, System.err, { reader.readLine() })
}

/**
 * The scripted prompt flow. Kept injectable so the prompt shape, validation and cancel paths are
 * unit-testable without a child process; the CLI entry point calls it with stdin/stdout and the
 * real install.sh runner.
 */
internal fun runInstall(
    args: List<String>,
    env: Map<String, String>,
    out: PrintStream,
    err: PrintStream,
    readLine: () -> String?,
    platform: InstallPromptPlatform = detectInstallPlatform(env),
    scriptOverride: Path? = null,
    runner: (Path, List<String>, Map<String, String>) -> Int = ::runInstallScript,
): Int {
    if (args.any { it == "--help" || it == "-h" }) {
        printInstallHelp(out)
        return 0
    }
    var homeArg: String? = null
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "--home" -> {
                val value = args.getOrNull(i + 1)?.trim()
                if (value.isNullOrEmpty()) {
                    err.println("corral: install: --home needs a directory")
                    return 2
                }
                homeArg = value
                i += 2
            }
            a.startsWith("--home=") -> {
                val value = a.substringAfter("=").trim()
                if (value.isEmpty()) {
                    err.println("corral: install: --home needs a directory")
                    return 2
                }
                homeArg = value
                i++
            }
            else -> {
                err.println("corral: install: unknown option: $a")
                err.println("usage: corral install [--home DIR]")
                return 2
            }
        }
    }
    val script = scriptOverride ?: findInstallScript(env)
    if (script == null || !Files.isRegularFile(script)) {
        err.println("corral: install: cannot find install.sh - run from the corral bundle/source tree, or set CORRAL_INSTALL_SH")
        return 1
    }
    val homeDefault = env["HOME"]?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home").orEmpty()
    val rootDefault = homeArg ?: homeDefault

    fun ask(prompt: String): String {
        out.print(prompt)
        out.flush()
        return readLine() ?: throw PromptInputEnded()
    }

    fun askYesNo(label: String, default: Boolean): Boolean {
        val shown = if (default) "yes" else "no"
        while (true) {
            when (val answer = ask("$label [$shown]: ").trim().lowercase()) {
                "" -> return default
                "y", "yes" -> return true
                "n", "no" -> return false
                else -> out.println("Please answer yes or no (got '$answer').")
            }
        }
    }

    try {
        out.println("What do you want to install?")
        out.println("  agent   - client/agent machine: CLI + adb shims + gradle gate + skill (no daemon)")
        out.println("  monitor - console-only monitor box: console only (no daemon, gates, CLI or skill)")
        out.println("  both    - device host (winbox-style): daemon + console + gates")
        var profile = InstallProfile.BOTH
        var profileChosen = false
        while (!profileChosen) {
            val raw = ask("Profile [both]: ").trim()
            val parsed = InstallProfile.parse(raw)
            if (parsed != null) {
                profile = parsed
                profileChosen = true
            } else {
                out.println("Please answer agent, monitor or both (got '$raw').")
            }
        }

        val rootRaw = ask("Install root [${rootDefault.ifEmpty { "(unset HOME)" }}]: ").trim()
        val root = rootRaw.ifEmpty { rootDefault }
        if (root.isEmpty()) {
            err.println("corral: install: no install root (HOME is unset and no --home was given)")
            return 1
        }
        val homeArgActive = homeArg != null || root != homeDefault

        val rootPath = Path.of(root)
        val javaDefault = detectInstallJava(env, rootPath, platform.windows)
        var java = ""
        var javaChosen = false
        while (!javaChosen) {
            val raw = ask("Java [${javaDefault ?: "not found"}]: ").trim()
            val chosen = raw.ifEmpty { javaDefault }
            if (!chosen.isNullOrBlank()) {
                java = chosen
                javaChosen = true
            } else {
                out.println("No Java 17+ detected; enter the Java executable path.")
            }
        }

        var adb: String? = null
        var sdkShimAsked = false
        var sdkShim = false
        if (profile != InstallProfile.MONITOR) {
            val adbDefault = detectInstallAdb(env, rootPath, platform.windows, homeArgActive)
            val adbRaw = ask("adb [${adbDefault ?: "none found"}]: ").trim()
            adb = adbRaw.ifEmpty { adbDefault }
            if (!platform.windows && !adb.isNullOrBlank()) {
                sdkShimAsked = true
                sdkShim = askYesNo("SDK adb shim", true)
            }
        }

        val uiPresent = installUiJarPresent(env, script)
        val console = if (profile == InstallProfile.AGENT) false else askYesNo("Console", uiPresent)

        var url: String? = null
        var socket: String? = null
        var ruleToken: String? = null
        if (profile == InstallProfile.AGENT) {
            while (true) {
                val raw = ask("Daemon URL (e.g. http://corral-lab:8798): ").trim()
                if (raw.isEmpty()) {
                    out.println("A daemon URL is required for the agent profile.")
                    continue
                }
                val normalized = normalizeInstallUrl(raw)
                if (normalized == null) {
                    out.println("ERROR: $raw is not a usable URL - pass http://<host>:<port> (a bare IPv6 literal needs brackets: http://[fd00::5]:8798).")
                    continue
                }
                url = normalized
                break
            }
            if (installUrlIsLoopback(url!!)) {
                while (true) {
                    val raw = ask("adb socket (loopback URL; e.g. tcp:127.0.0.1:15037): ").trim()
                    if (raw.isEmpty()) {
                        out.println("A loopback URL needs an adb socket (e.g. tcp:127.0.0.1:15037).")
                        continue
                    }
                    if (!validInstallAdbSocket(raw)) {
                        out.println("ERROR: --adb-socket must look like tcp:host:port (e.g. tcp:127.0.0.1:15037).")
                        continue
                    }
                    socket = raw
                    break
                }
            }
            while (true) {
                val rawToken = ask("Rule token [leave empty - copy the daemon host's CORRAL_RULE_TOKEN into ~/.config/corral/access later]: ").trim()
                if (rawToken.isEmpty()) {
                    ruleToken = null
                    break
                }
                if (!validInstallRuleToken(rawToken)) {
                    out.println("ERROR: the rule token is not a 43-character base64url token.")
                    continue
                }
                ruleToken = rawToken
                break
            }
        }

        val plan = InstallPlan(
            profile = profile,
            root = root,
            java = java,
            adb = adb,
            sdkShim = sdkShim,
            sdkShimAsked = sdkShimAsked,
            console = console,
            url = url,
            socket = socket,
            ruleToken = ruleToken,
            windows = platform.windows,
            homeArg = homeArgActive,
            installScript = script,
        )
        out.println()
        out.println("==> Install summary")
        installSummaryLines(plan).forEach(out::println)
        out.println()
        val confirm = ask("Proceed? [y/N]: ").trim().lowercase()
        out.println()
        if (confirm != "y" && confirm != "yes") {
            err.println("corral: install cancelled; nothing was written.")
            return 1
        }

        val installArgs = mutableListOf<String>()
        installArgs.addAll(listOf("--profile", profile.canonical))
        if (homeArgActive) installArgs.addAll(listOf("--home", root))
        installArgs.addAll(listOf("--java", java))
        if (profile != InstallProfile.MONITOR) {
            adb?.takeIf { it.isNotBlank() }?.let { installArgs.addAll(listOf("--adb", it)) }
            if (sdkShimAsked && !sdkShim) installArgs.add("--no-sdk-shim")
        }
        if (profile != InstallProfile.AGENT) {
            installArgs.add(if (console) "--ui" else "--no-ui")
        }
        if (profile == InstallProfile.AGENT) {
            installArgs.addAll(listOf("--url", url!!))
            socket?.let { installArgs.addAll(listOf("--adb-socket", it)) }
        }
        val childEnv = env.toMutableMap()
        if (ruleToken != null) childEnv["CORRAL_INSTALL_RULE_TOKEN"] = ruleToken
        else childEnv.remove("CORRAL_INSTALL_RULE_TOKEN")
        return runner(script, installArgs, childEnv)
    } catch (_: PromptInputEnded) {
        out.println()
        err.println("corral: install cancelled (input ended); nothing was written")
        return 130
    }
}

private fun runInstallScript(script: Path, args: List<String>, env: Map<String, String>): Int {
    val process = ProcessBuilder(listOf("bash", script.toString()) + args)
    val childEnv = process.environment()
    val token = env["CORRAL_INSTALL_RULE_TOKEN"]
    if (token != null) childEnv["CORRAL_INSTALL_RULE_TOKEN"] = token
    else childEnv.remove("CORRAL_INSTALL_RULE_TOKEN")
    process.inheritIO()
    return try {
        process.start().waitFor()
    } catch (e: IOException) {
        System.err.println("corral: install: could not run install.sh (${e.message ?: e.javaClass.simpleName})")
        127
    }
}
