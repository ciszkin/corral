package dev.corral

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.lang.ProcessHandle
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarFile
import kotlin.system.exitProcess

/**
 * The bounds on the CLI's own HTTP calls to the daemon. Every call carries one: a daemon that
 * accepts the connection and never answers must never park the CLI — neither the normal exit
 * path nor the shutdown hook (row 52).
 *
 * - [EXIT_PATH_TIMEOUT_SECONDS] for the calls that run while the CLI is leaving: the release, the
 *   heartbeat's renew, the ticket cancel, and the `free`/`renew` verbs (the same endpoints the
 *   release and the renew use). They must never hold the exit, so they get the short bound the
 *   renew has always had.
 * - [DAEMON_CALL_TIMEOUT_SECONDS] for the calls that answer at once (a claim, a ticket poll, a
 *   read): the bound `get` has always used.
 * - [EMULATOR_CALL_TIMEOUT_SECONDS] for the emulator start/stop: an AVD takes minutes to boot, so
 *   a seconds-long bound would cut a legitimate boot short.
 * - [UPDATE_CHECK_TIMEOUT_SECONDS] for the daemon's cached update check, [SCREENSHOT_TIMEOUT_SECONDS]
 *   for a device screenshot, and [EVENTS_CONNECT_TIMEOUT_SECONDS] for the events socket handshake.
 * - [BUILD_PROVENANCE_TIMEOUT_SECONDS] for the provenance sidecar: the daemon runs one 3 s-bounded
 *   `dumpsys` per tracked package (max 4 packages per serial), plus margin.
 */
internal const val EXIT_PATH_TIMEOUT_SECONDS = 2L
internal const val DAEMON_CALL_TIMEOUT_SECONDS = 5L
internal const val EMULATOR_CALL_TIMEOUT_SECONDS = 600L
internal const val UPDATE_CHECK_TIMEOUT_SECONDS = 15L
internal const val SCREENSHOT_TIMEOUT_SECONDS = 30L
internal const val EVENTS_CONNECT_TIMEOUT_SECONDS = 10L
internal const val BUILD_PROVENANCE_TIMEOUT_SECONDS = 17L

/**
 * Bounded grace for a daemon that has just been started: the JVM needs ~1.7 s to bind its port and
 * serve the first pool, while `systemctl --user restart` returns before readiness. Only a refused
 * connection is retried — a timeout or a real failure is reported at once — so a daemon that is
 * genuinely down still fails, after this budget, with the underlying cause. [sleep] is injectable
 * so the bounds are testable without waiting.
 */
internal val STARTUP_CONNECT_DELAYS_MS = listOf(100L, 200L, 400L, 800L, 1600L)

internal fun isConnectionRefused(e: Throwable): Boolean =
    e is ConnectException || e.cause is ConnectException

internal fun <T> retryWhileConnecting(
    delaysMs: List<Long> = STARTUP_CONNECT_DELAYS_MS,
    sleep: (Long) -> Unit = { Thread.sleep(it) },
    send: () -> T,
): T {
    var attempt = 0
    while (true) {
        try {
            return send()
        } catch (e: IOException) {
            if (!isConnectionRefused(e) || attempt >= delaysMs.size) throw e
            sleep(delaysMs[attempt++])
        }
    }
}

/**
 * The JDK's HttpClient raises a [ConnectException] with a null message when the port is closed,
 * which reached users as the literal `(null)`. Name the refusal; another bare IO failure names its
 * class rather than printing nothing.
 */
internal fun unreachableDetail(e: IOException): String =
    e.message ?: if (isConnectionRefused(e)) "connection refused" else e.javaClass.simpleName

/** A host/port pair parsed from `ADB_SERVER_SOCKET`. */
internal data class AdbServerTarget(val host: String, val port: Int)

/**
 * Parse the socket a device host's adb talks to: `tcp:host:port`, with a bracketed IPv6 host kept
 * intact (`tcp:[::1]:15037`), or a bare `host:port`. Null for anything that cannot name a server,
 * so doctor can report the value rather than guess.
 */
internal fun parseAdbServerSocket(socket: String?): AdbServerTarget? {
    val raw = socket?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val rest = raw.removePrefix("tcp:")
    val rawHost = rest.substringBeforeLast(':', missingDelimiterValue = "")
    val portText = rest.substringAfterLast(':', missingDelimiterValue = "")
    val host = rawHost.removeSurrounding("[", "]").takeIf { it.isNotEmpty() } ?: return null
    val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    return AdbServerTarget(host, port)
}

/**
 * Ask an adb server for its version over the raw `host:version` request: the ADB wire protocol is a
 * 4-hex-digit length, the request, then a status and a length-prefixed hex reply. This is a read-only
 * request; unlike `adb kill-server` it never disturbs the tunnel or another client's connection.
 */
internal fun adbServerVersion(target: AdbServerTarget, timeoutMs: Int = 2_000): Int {
    Socket().use { socket ->
        socket.connect(InetSocketAddress(target.host, target.port), timeoutMs)
        socket.soTimeout = timeoutMs
        val request = "host:version"
        val out = socket.getOutputStream()
        out.write("%04x".format(request.length).toByteArray(StandardCharsets.US_ASCII))
        out.write(request.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
        val input = socket.getInputStream()
        val status = input.readNBytes(4).decodeToString()
        if (status != "OKAY") throw IOException("adb server answered '$status'")
        val lengthText = input.readNBytes(4).decodeToString()
        val length = lengthText.toIntOrNull(16) ?: throw IOException("unreadable length '$lengthText'")
        val payload = input.readNBytes(length).decodeToString()
        return payload.toIntOrNull(16) ?: throw IOException("unreadable version '$payload'")
    }
}

/** The client version from `adb version` ("Android Debug Bridge version 1.0.41" -> 41), or null. */
internal fun localAdbClientVersion(adbPath: String?): Int? {
    if (adbPath == null) return null
    return runCatching {
        val p = ProcessBuilder(adbPath, "version").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        Regex("""\b1\.0\.(\d+)""").find(out)?.groupValues?.get(1)?.toIntOrNull()
    }.getOrNull()
}

/** `--repo` is an `owner/name` pair: exactly one slash, no whitespace. */
internal fun validRepo(repo: String): Boolean {
    val parts = repo.split('/')
    return parts.size == 2 && parts.all { it.isNotBlank() && it.none(Char::isWhitespace) }
}

/** `--repo owner/name` or `--repo=owner/name`; a repeat takes the last, as every other flag does. */
internal data class RepoFlag(val present: Boolean, val value: String?)

internal fun parseRepoFlag(args: List<String>): RepoFlag {
    var present = false
    var value: String? = null
    var i = 0
    while (i < args.size) {
        when {
            args[i] == "--repo" -> { present = true; value = args.getOrNull(i + 1); i += 2 }
            args[i].startsWith("--repo=") -> { present = true; value = args[i].substringAfter("="); i++ }
            else -> i++
        }
    }
    return RepoFlag(present, value)
}

/** Percent-encodes a path segment; spaces must be `%20`, not the form-encoding `+`. */
internal fun pathSegment(s: String): String =
    URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")

/** Decodes a `/api/devices` body leniently, so an older CLI tolerates fields a newer daemon adds. */
internal fun decodeDeviceList(body: String): List<Device> = corralJson.decodeFromString(body)

/** Decodes a `/api/doctor` body leniently, so an older CLI tolerates fields a newer daemon adds. */
internal fun decodeDoctorResponse(body: String): DoctorResponse = corralJson.decodeFromString(body)

/**
 * The CLI's emulators problems, taken from the daemon's own doctor layer — never re-derived from the
 * pool. A wedge before adb ever lists the AVD has no pool serial to flag, so the pool-only reading
 * printed nothing while /api/doctor failed; one source of truth keeps the two surfaces agreeing.
 */
internal fun emulatorProblems(doctor: DoctorResponse?): List<String> =
    doctor?.layers.orEmpty()
        .filter { it.layer == "emulators" && it.status == "fail" }
        .map { it.detail }

/** The empty-pool hint, only for a reachable daemon that lists no device — never for an unreachable one. */
internal fun emptyPoolHint(devices: List<Device>?): String? =
    EMPTY_POOL_HINT.takeIf { devices != null && devices.isEmpty() }

/**
 * The doctor's unreachable-daemon hint. A device host (a record file) has no daemon of its own to
 * start: its daemon runs on the device host behind the tunnel. POSIX hosts run the user unit;
 * Windows has no systemd and runs the per-user `CorralDaemon` Scheduled Task — a `systemctl`
 * suggestion there is a dead end. [windows] and [deviceHost] are injectable so every branch is
 * testable on any host.
 */
internal fun daemonDownHint(
    windows: Boolean = isWindows,
    deviceHost: Boolean = false,
    home: Path = Path.of(System.getProperty("user.home")),
): String =
    when {
        deviceHost -> "the daemon runs on the daemon host, not this device host - check the tunnel/transport to it"
        windows -> "is the CorralDaemon Scheduled Task running? schtasks /query /tn CorralDaemon; " +
            "startup errors are in ${home.resolve(".corral").resolve("daemon.log")}"
        else -> "is it running? systemctl --user status corral"
    }

/**
 * The one CLI line that says the pool is a simulation (I7). Printed on stderr for an inspection
 * verb, so the verb's stdout stays the daemon's own machine-readable JSON.
 */
internal fun demoCliLine(): String =
    "corral: DEMO - this daemon serves a simulated pool: no real device, no adb, no network, no gates"

/** `corral update` inside a demo: there is nothing to check and nothing to install (I5). */
internal fun demoUpdateRefusal(): String = "demo mode: updates are not applicable"

/**
 * The device host's doctor line when no local SDK shim exists. It must not tell the operator to
 * "fix CORRAL_ADB": that variable configures a daemon, and there is no daemon on this machine. The
 * adb binary here reaches the devices through the recorded tunnel socket instead.
 */
internal fun deviceHostShimMissingLine(socket: String?): String {
    val via = socket?.takeIf { it.isNotBlank() }?.let { " via ADB_SERVER_SOCKET=$it" }.orEmpty()
    return "sdk adb shim: skipped - no local SDK platform-tools/adb; this device host reaches devices$via"
}

/**
 * The device host's fatal doctor line when neither the environment nor the record names an adb
 * server. The CLI and wrapper refuse adb in exactly this state, so doctor must FAIL in step.
 */
internal fun deviceHostSocketMissingLine(recordPath: String): String =
    "adb server: FAIL - no ADB_SERVER_SOCKET (set it, or add ADB_SERVER_SOCKET=tcp:<host>:<port> to $recordPath)"

/**
 * Doctor's adb-server verdict for a device host. It is derived from the SAME [decide] the gate uses,
 * so doctor FAILS exactly where the gate would refuse and never where the gate would derive, use or
 * pass through (review 55: doctor used to fail a remote record with no socket, which the gate
 * derives). [line] is printed when non-null, [fail] counts as a problem, and [probe] is the socket
 * whose version the caller should ask for (null when there is nothing to probe).
 */
internal data class DoctorAdbVerdict(val line: String?, val fail: Boolean, val probe: String?)

/**
 * The one warning for a socket the gate cannot parse but still passes to adb verbatim. Both the
 * client-mode `Use` branch and the probe fallback print this same sentence, so operator output does
 * not depend on which path noticed it.
 */
internal fun unparseableSocketWarning(socket: String): String =
    "adb server: warning - ADB_SERVER_SOCKET ($socket) is not a tcp:host:port socket; adb will try it verbatim"

internal fun doctorAdbVerdict(
    decision: AdbServerDecision,
    socket: String?,
    recordPath: String,
): DoctorAdbVerdict = when (decision) {
    is AdbServerDecision.Refuse -> DoctorAdbVerdict(
        if (socket.isNullOrBlank()) deviceHostSocketMissingLine(recordPath)
        else "adb server: FAIL - ${decision.message.removePrefix("corral: ")}",
        fail = true, probe = null)
    // The gate derives tcp:<host>:5037 and lets adb use it; doctor probes that same socket.
    is AdbServerDecision.Derive ->
        DoctorAdbVerdict("adb server: derived ${decision.target} from the record's CORRAL_URL",
            fail = false, probe = decision.target)
    // The gate passes the socket to adb verbatim (the tunnel case), so an unparseable one is a
    // warning, never a FAIL: doctor may not be stricter than the gate.
    is AdbServerDecision.Use ->
        if (parseAdbServerSocket(decision.socket) == null)
            DoctorAdbVerdict(unparseableSocketWarning(decision.socket), fail = false, probe = null)
        else DoctorAdbVerdict(null, fail = false, probe = decision.socket)
    AdbServerDecision.Passthrough ->
        DoctorAdbVerdict(null, fail = false, probe = socket?.takeIf { it.isNotBlank() })
}

/** The doctor's one update line. Switches on the explicit state — never says "current" when unknown. */
internal fun updateLine(info: UpdateInfo?): String = when (info?.state) {
    null -> "update: unknown (could not read /api/update)"
    UpdateState.DISABLED -> "update: disabled (CORRAL_UPDATE_CHECK=off)"
    // UNKNOWN has several causes; name the one the daemon actually observed, never a guess
    UpdateState.UNKNOWN -> when (info.reason) {
        UpdateReason.NOT_CHECKED -> "update: unknown (no update check has run yet)"
        UpdateReason.UNREACHABLE -> "update: unknown (could not reach the release feed)"
        // 403 (and occasionally 429) is GitHub's answer when the unauthenticated 60/h limit is spent;
        // calling that "unknown" made a rate-limited install read as broken (A8 row 92).
        UpdateReason.HTTP_ERROR -> when (info.httpStatus) {
            403, 429 -> "update: rate-limited by GitHub (unauthenticated check answered HTTP " +
                "${info.httpStatus}; CORRAL_UPDATE_CHECK=off stops it)"
            else -> "update: unknown (release feed answered HTTP ${info.httpStatus})"
        }
        UpdateReason.UNPARSEABLE -> "update: unknown (release feed's tag is not a version)"
        null -> "update: unknown (cause not recorded)"
    }
    UpdateState.UPDATE_AVAILABLE -> {
        // tags arrive with or without a leading v; render one v either way
        val latest = info.latestVersion.orEmpty().removePrefix("v").removePrefix("V")
        "update: v${info.currentVersion} -> v$latest available (${info.releaseUrl})"
    }
    UpdateState.CURRENT -> "update: current"
}

/**
 * `corral update`'s summary: the console's own version on the first line, then the daemon's honest
 * update line. Naming the version makes the answer checkable even when no release is known.
 */
internal fun updateSummary(info: UpdateInfo?): String {
    val current = info?.currentVersion?.takeIf { it.isNotBlank() }
    return if (current == null) updateLine(info) else "corral v$current\n${updateLine(info)}"
}

/**
 * The version stamped into the daemon jar that is actually installed at `~/.corral`, read from its
 * `/corral-version` resource. `corral update --apply` reports THIS, not the release feed's tag: only
 * the bytes on disk are a claim the install performed, and an unreadable jar yields null (no claim).
 */
internal fun installedDaemonVersion(home: Path): String? = runCatching {
    val jar = home.resolve(".corral/corral-daemon-all.jar")
    if (!Files.isRegularFile(jar)) return@runCatching null
    JarFile(jar.toFile()).use { jf ->
        jf.getJarEntry("corral-version")?.let { entry ->
            jf.getInputStream(entry).bufferedReader().use { it.readText() }.trim().takeIf { it.isNotBlank() }
        }
    }
}.getOrNull()

/** True on Windows, where a `.bat`/`.cmd` shim is not a PE image and needs `cmd.exe /c`. */
internal val isWindows: Boolean = System.getProperty("os.name").startsWith("Windows")

/**
 * Search for a bare program the way Windows does: the current directory first, then System32,
 * Windows, and the rest of PATH (all of PATH here; the two system dirs are entries on it). Java's
 * CreateProcess never applies PATHEXT, so a bare `adb` whose real file is `adb.bat` is simply "not
 * found"; every directory is probed direct-name then by each PATHEXT suffix. Returns the first
 * existing candidate, or the program unchanged when it already has a path. [cwd] and [env] are
 * injected so the resolution order is testable without touching the process's real CWD or PATH.
 */
internal fun resolvePathProgram(
    program: String,
    env: Map<String, String> = System.getenv(),
    cwd: String = ".",
): String? {
    if (program.isEmpty() || program.contains('/') || program.contains('\\')) return program
    val exts = (env["PATHEXT"] ?: ".COM;.EXE;.BAT;.CMD").split(';').filter { it.isNotBlank() }
    val dirs = (listOf(cwd) + (env["PATH"] ?: "").split(File.pathSeparator)).filter { it.isNotBlank() }
    for (dir in dirs) {
        val base = dir.trim('"')
        val direct = File(base, program)
        if (direct.isFile) return direct.path
        for (ext in exts) {
            val f = File(base, program + ext.lowercase())
            if (f.isFile) return f.path
        }
    }
    return null
}

/**
 * The argv to hand to ProcessBuilder. Windows cannot CreateProcess a `.bat`/`.cmd` (no shebang,
 * no PE header), so a program that resolves to one is launched via `cmd.exe /c`.
 *
 * `cmd.exe /c` takes ONE command string, not an argv. Each argument containing whitespace (or an
 * empty one) is wrapped in its own quotes, so a batch shim's `%1` is the whole argument, not its
 * first word; the quoted program plus those args are then wrapped in one outer pair. cmd strips
 * exactly that outer pair (its /c rule 2), leaving `"<program>" <arg...>` — the program stays one
 * token, space-bearing arguments keep their boundaries, and space-free args stay unquoted. Java
 * leaves a start-and-end-quoted element untouched, so our quoting reaches cmd intact.
 *
 * Ceiling: arguments are otherwise passed through verbatim. Embedded double quotes inside an
 * argument and cmd percent-expansion (`%VAR%`) inside the .bat are NOT handled — cmd may mis-split
 * or expand them. cmd metacharacters are also not re-escaped (same-user interpretation, reviewed).
 * Linux and directly-executable targets are returned untouched, so behaviour there is unchanged.
 *
 * [onResolved] fires once with whether the Windows resolver found the program, so the caller can tell
 * a "not found" launch failure from a "found but refused" one without resolving a second time. It is
 * never called on a non-Windows host, where the resolver does not run.
 */
internal fun commandArgv(
    argv: List<String>,
    windows: Boolean = isWindows,
    resolve: (String) -> String? = { resolvePathProgram(it) },
    onResolved: (Boolean) -> Unit = {},
): List<String> {
    if (!windows || argv.isEmpty()) return argv
    val found = resolve(argv.first())
    onResolved(found != null)
    val program = found ?: argv.first()
    if (!program.endsWith(".bat", true) && !program.endsWith(".cmd", true))
        return listOf(program) + argv.drop(1)
    val args = argv.drop(1).joinToString(" ") {
        if (it.isEmpty() || it.any(Character::isWhitespace)) "\"$it\"" else it
    }
    val command = "\"$program\"" + if (args.isEmpty()) "" else " $args"
    return listOf("cmd.exe", "/c", "\"$command\"")
}

/**
 * The JDK's launch-failure prefix — `Cannot run program "adb": ` — is stripped before we print any
 * part of the OS error. Reprinting it inside our own message made a launch failure read exactly like
 * the daemon-unreachable line it replaced, so a log reader could not tell them apart without the exit
 * code. The rest of the detail (the CreateProcess error code) is kept: it is the useful part.
 */
private val jdkCannotRunPrefix = Regex("""^Cannot run program "[^"]*"(: )?""")

private fun launchDetail(e: Throwable): String =
    (e.message ?: e::class.simpleName ?: "unknown error")
        .replaceFirst(jdkCannotRunPrefix, "")
        .trim()
        .ifEmpty { "unknown error" }

/**
 * The launch-failure line, worded for what actually went wrong. [resolved] is the Windows resolver's
 * verdict: `false` = nothing on PATH/PATHEXT matched (on Windows almost always `%USERPROFILE%\bin`
 * being off PATH, where corral's shims live), `true` = the program was found but CreateProcess still
 * refused it, `null` = the resolver never ran (non-Windows), so we name neither.
 */
internal fun launchFailure(program: String?, resolved: Boolean?, detail: String): String = when (resolved) {
    false -> "corral: cannot find ${program} on PATH - is %USERPROFILE%\\bin on it? corral's shims live there"
    true -> "corral: found ${program} but could not start it ($detail)"
    null -> "corral: could not start ${program} ($detail) - check it is installed and on PATH"
}

/**
 * Stop [proc] and everything it started. Only a signal sent to this CLI's pid alone needs it: Ctrl-C
 * and GNU `timeout` signal the whole process group, so the child already sees those. A supervisor's
 * `kill <pid>` or `pkill -f 'corral lease'` does not reach the child, and without this the lease
 * would go back (it is tied to this process) while the command keeps driving the device — the next
 * waiter would start on a device still in use (review 45 §4).
 *
 * TERM for the tree, a short grace so a command can clean up, then KILL what is left. Bounded, so a
 * shutdown hook cannot outlive a supervisor's own kill deadline. Returns true when the child was
 * still running (a normal exit, where the command already ended, does nothing).
 */
internal fun stopChildTree(proc: Process, graceMillis: Long = 2000): Boolean {
    if (!proc.isAlive) return false
    val tree = proc.toHandle().descendants().toList() + proc.toHandle()
    tree.forEach { runCatching { it.destroy() } }
    val termDeadline = System.nanoTime() + graceMillis * 1_000_000
    while (System.nanoTime() < termDeadline && tree.any { it.isAlive }) Thread.sleep(20)
    val left = tree.filter { it.isAlive }
    left.forEach { runCatching { it.destroyForcibly() } }
    val killDeadline = System.nanoTime() + graceMillis * 1_000_000
    while (System.nanoTime() < killDeadline && left.any { it.isAlive }) Thread.sleep(20)
    return true
}

/**
 * The TTL every lease this CLI requests gets. `CORRAL_LEASE_TTL_SECONDS` is the one knob — the
 * `lease` claim, a queued ticket, `--all`, `claim`, `wait` and `renew` all use it — and the default
 * stays 1800 s. The knob is for short test holds, not a promise that every tiny value survives: a
 * TTL below [MIN_LEASE_TTL_SECONDS] cannot honour TTL/3 plus the renew POST's 2 s timeout, so it is
 * raised to the floor (the beat is then at least 3 s). An absurd value is clamped to
 * [MAX_LEASE_TTL_SECONDS] so the beat arithmetic cannot overflow, and a value that is not a positive
 * integer falls back to the default. Each of those replacements says so on stderr, once per process,
 * exactly as `--timeout` does; only an unset or blank knob is silent. A value too large for a `Long`
 * is not a positive integer the CLI can use, so it takes the fallback (review 49 §5a, 50 §2).
 */
internal const val DEFAULT_LEASE_TTL_SECONDS = 1800L
internal const val MIN_LEASE_TTL_SECONDS = 10L
internal const val MAX_LEASE_TTL_SECONDS = 86_400L

/**
 * A `lease` child on a device host holds a short, renewable TTL: the CLI cannot free a lease when
 * it is SIGKILLed, so the daemon's foreign-host rule (no PID visibility) would otherwise keep the
 * device for the full 30-minute default. A 300 s hold renewed every minute bounds that to ~5 min
 * while a live CLI never lets the lease lapse. Local host installs keep the requested TTL and their
 * PID-liveness reclaim.
 */
internal const val REMOTE_HOLDING_TTL_SECONDS = 300L
internal const val REMOTE_HOLDING_HEARTBEAT_MILLIS = 60_000L

/** The TTL a `lease` child requests: shortened only for a device-host view of the daemon. */
internal fun holdingTtlSeconds(configured: Long, deviceHost: Boolean): Long =
    if (deviceHost) configured.coerceAtMost(REMOTE_HOLDING_TTL_SECONDS) else configured

/** The child-holding beat: a minute on a device host, otherwise the TTL/3 rule. */
internal fun holdingHeartbeatMillis(ttlSeconds: Long, deviceHost: Boolean): Long =
    if (deviceHost) minOf(heartbeatMillis(ttlSeconds), REMOTE_HOLDING_HEARTBEAT_MILLIS)
    else heartbeatMillis(ttlSeconds)

/**
 * The one-line notice when a device host shortens the requested child-hold TTL. Behaviour is
 * unchanged — the hold is bounded so a SIGKILLed remote CLI frees its device in ~5 minutes — but the
 * clamp is SAID once instead of being silent (review 55, minor 4).
 */
internal fun holdingTtlNotice(requested: Long, held: Long, beatMillis: Long): String? =
    if (held < requested)
        "corral: device-host hold clamped to ${held}s; renewed every ${beatMillis / 1000}s while the command runs"
    else null

private val warnedLeaseTtl = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
private fun warnLeaseTtl(message: String) {
    if (warnedLeaseTtl.add(message)) System.err.println(message)
}

internal fun leaseTtlSeconds(
    env: String? = System.getenv("CORRAL_LEASE_TTL_SECONDS"),
    warn: (String) -> Unit = ::warnLeaseTtl,
): Long {
    val raw = env?.trim()
    if (raw.isNullOrEmpty()) return DEFAULT_LEASE_TTL_SECONDS
    val parsed = raw.toLongOrNull()
    if (parsed == null || parsed <= 0L) {
        warn("corral: CORRAL_LEASE_TTL_SECONDS=$raw is not a positive integer; using ${DEFAULT_LEASE_TTL_SECONDS}s")
        return DEFAULT_LEASE_TTL_SECONDS
    }
    if (parsed < MIN_LEASE_TTL_SECONDS) {
        warn("corral: CORRAL_LEASE_TTL_SECONDS=$raw is below the ${MIN_LEASE_TTL_SECONDS}s floor; using ${MIN_LEASE_TTL_SECONDS}s")
        return MIN_LEASE_TTL_SECONDS
    }
    if (parsed > MAX_LEASE_TTL_SECONDS) {
        warn("corral: CORRAL_LEASE_TTL_SECONDS=$raw clamped to ${MAX_LEASE_TTL_SECONDS}s (max $MAX_LEASE_TTL_SECONDS)")
        return MAX_LEASE_TTL_SECONDS
    }
    return parsed
}

/** How often the heartbeat beats: a third of the TTL, never faster than once a second. */
internal fun heartbeatMillis(ttlSeconds: Long): Long = (ttlSeconds / 3).coerceAtLeast(1) * 1000

/**
 * Keeps the CLI's lease alive while the command runs (review 48 §3): without a beat the TTL expires
 * mid-run and the device moves to the next ticket while the command still drives it. A daemon
 * thread, so it never keeps the JVM alive after the command ends; [stop] runs before the release,
 * so a beat cannot race a freed device. Best-effort like the pid registration: a failed beat is
 * ignored and never changes the command's exit code, and a daemon restart loses at most one beat.
 *
 * [stop] is a state, not just an interrupt: an interruptible `renew` can throw `InterruptedException`
 * and clear its own flag (the CLI's HTTP renew swallows that), so the loop checks [stopped] and the
 * join is bounded. That keeps a daemon-outage beat from hanging the release or the shutdown hook.
 */
internal class LeaseHeartbeat(
    ttlSeconds: Long,
    intervalMillis: Long = heartbeatMillis(ttlSeconds),
    private val renew: () -> Unit,
) {
    @Volatile private var stopped = false

    private val thread = Thread({
        while (!stopped) {
            try { Thread.sleep(intervalMillis) }
            catch (_: InterruptedException) { return@Thread }
            if (stopped) return@Thread
            runCatching { renew() }
        }
    }, "corral-lease-heartbeat").apply { isDaemon = true }

    fun start() = thread.start()

    fun stop() {
        stopped = true
        thread.interrupt()
        runCatching { thread.join(2_000) }   // bounded: a stuck renew must never hold the release
    }

    internal fun isRunning() = thread.isAlive
}

/**
 * Run the wrapped child, then hand the lease back no matter how it ends: a start failure and a
 * non-zero exit both fall through the finally. A start failure is an IOException (program missing)
 * or an IllegalArgumentException — a JVM started with `-Djdk.lang.Process.allowAmbiguousCommands=false`
 * rejects our start-and-end-quoted-element command in ProcessImpl.start before CreateProcess, which
 * is still a launch failure, so it gets the same teaching message and 127. Both are reported as
 * such, so a program that cannot be started never reads as an unreachable daemon. [release] is
 * owner-scoped (see release), so a foreign lease is never touched.
 *
 * A signal that ends this process runs the shutdown hook, not the finally: it stops the child's
 * tree FIRST and only then releases, so the device is never handed over while the command still
 * runs. On the normal path the child is already reaped, the hook is removed, and the release is
 * exactly what it was before. SIGKILL runs no hook at all, so [onStart] gets the started child to
 * register its pid with the daemon (row 42, review 46 §2); a failure there never fails the command.
 */
internal fun runLeased(
    cmd: List<String>,
    resolved: Boolean?,
    build: () -> ProcessBuilder,
    onStart: (Process) -> Unit = {},
    heartbeat: LeaseHeartbeat? = null,
    release: () -> Unit,
): Int {
    val child = AtomicReference<Process?>(null)
    val released = AtomicBoolean(false)
    val releaseOnce = { if (released.compareAndSet(false, true)) release() }
    val stopHook = Thread({
        heartbeat?.stop()   // never beat after the release, even on a signal
        child.get()?.let { runCatching { stopChildTree(it) } }
        releaseOnce()
    }, "corral-stop-child")
    runCatching { Runtime.getRuntime().addShutdownHook(stopHook) }   // a signal mid-startup: no hook, the finally still releases
    heartbeat?.start()
    return try {
        build().inheritIO().start().also { child.set(it); runCatching { onStart(it) } }.waitFor()
    } catch (e: IOException) {
        System.err.println(launchFailure(cmd.firstOrNull(), resolved, launchDetail(e)))
        127
    } catch (e: IllegalArgumentException) {
        System.err.println(launchFailure(cmd.firstOrNull(), resolved, launchDetail(e)))
        127
    } finally {
        heartbeat?.stop()
        runCatching { Runtime.getRuntime().removeShutdownHook(stopHook) }   // fails while already shutting down; the hook then releases
        releaseOnce()
    }
}

/**
 * `corral lease`'s own flags, split from the command. Everything after `--` is the command, so a
 * command flag can never be mistaken for a lease flag; a flag-shaped token BEFORE it that lease does
 * not know is an error, never a program to run (pass 44 §6).
 */
internal data class LeaseCliArgs(val all: Boolean, val timeoutSeconds: Long?, val cmd: List<String>)

/** null = a usage error: unknown flag, missing/negative/not-a-number timeout, or `--all` with `--timeout`. */
internal fun parseLeaseArgs(args: List<String>): LeaseCliArgs? {
    var all = false
    var timeout: Long? = null
    var i = 0
    while (i < args.size && args[i].startsWith("-")) {
        when {
            args[i] == "--" -> { i++; break }
            args[i] == "--all" -> { all = true; i++ }
            args[i] == "--timeout" -> {
                timeout = args.getOrNull(i + 1)?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
                i += 2
            }
            args[i].startsWith("--timeout=") -> {
                timeout = args[i].substringAfter("=").toLongOrNull()?.takeIf { it >= 0 } ?: return null
                i++
            }
            else -> return null
        }
    }
    if (all && timeout != null) return null   // `--all` holds everything it can; queueing is one device
    return LeaseCliArgs(all, timeout, args.drop(i))
}

/**
 * The one-line busy answer for `claim` and `lease`: what is connected, booting or leased, who holds
 * what, and the CLI form that queues and KEEPS the device — never the server's raw JSON (pass 44 §6;
 * pass 9 fixed claim the same way). Lenient on an unexpected body: a server that answers something
 * else must not crash the CLI with a parse trace.
 */
internal fun busyLine(selector: Selector, body: String): String {
    val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
        ?: return "corral: no free device matches $selector - corral status for holders"
    val matching = runCatching { obj["matching"]!!.jsonPrimitive.content.toInt() }.getOrNull()
    val booting = runCatching { obj["booting"]!!.jsonPrimitive.content.toInt() }.getOrNull() ?: 0
    val holders = runCatching {
        obj["busy"]!!.jsonArray.joinToString(", ") {
            it.jsonObject.let { o ->
                "${o["serial"]!!.jsonPrimitive.content} by ${o["owner"]!!.jsonPrimitive.content}"
            }
        }
    }.getOrNull().orEmpty()
    return when {
        matching == 0 -> "corral: no connected device matches $selector"
        booting > 0 -> "corral: no free device matches $selector ($booting emulator(s) booting) - " +
            "corral lease --timeout S --type emulator -- <cmd> queues until boot"
        else -> {
            val who = if (holders.isEmpty()) "" else ": $holders"
            "corral: no free device matches $selector (${matching ?: "some"} connected, all leased$who) - " +
                "corral lease --timeout S -- <cmd> queues and holds, corral status for holders"
        }
    }
}

/** The rule token the CLI presents, or null when this machine has no access file (legacy-local). */
internal fun accessRuleToken(path: Path = AccessFile.defaultPath()): String? =
    runCatching { AccessFile.load(path)?.ruleToken }.getOrNull()

internal const val MISSING_ACCESS_TOKEN_MESSAGE =
    "corral: no or wrong access token (~/.config/corral/access; copy the daemon host's CORRAL_RULE_TOKEN)"
internal const val ROLE_FORBIDDEN_MESSAGE = "corral: this token's role may not do that"

/**
 * The CLI's one line for a daemon HTTP failure that is neither a success nor one of the review-59
 * auth answers (401/403): name the status the daemon actually answered and its body. A 5xx means
 * the daemon WAS reached — it must never read as "unreachable" or be turned into "no free device"
 * (review 60).
 */
internal fun daemonHttpFailureLine(status: Int, body: String = ""): String =
    "daemon answered HTTP $status: ${body.trim()}"

/**
 * A claim/lease non-200 answer: 409 is the pool's own busy/no-free-device answer, every other
 * status is an HTTP failure (after the 401/403 mapping has had its chance).
 */
internal fun claimFailureLine(selector: Selector, status: Int, body: String): String =
    if (status == 409) busyLine(selector, body) else daemonHttpFailureLine(status, body)

/**
 * The CLI's one mapping from an auth status to its explanation: 401 names the missing/wrong token
 * and the access file to fix; 403 says the presented role may not do that. [passForbiddenBody]
 * keeps the daemon's own 403 text for claim/lease/free, which name the denied capability. Null
 * for every other status so ordinary endpoint errors keep their own handling.
 */
internal fun daemonAuthMessage(status: Int, body: String = "", passForbiddenBody: Boolean = false): String? =
    when (status) {
        401 -> MISSING_ACCESS_TOKEN_MESSAGE
        403 -> if (passForbiddenBody) body.trim().ifEmpty { ROLE_FORBIDDEN_MESSAGE } else ROLE_FORBIDDEN_MESSAGE
        else -> null
    }

/**
 * Doctor's daemon line when the daemon answered 401/403: name the auth cause, never "unreachable",
 * and keep the access-file hint — on a device host the file must hold the daemon host's rule token.
 */
internal fun doctorAuthFailureLine(status: Int, url: String, deviceHost: Boolean): String {
    val cause = when (status) {
        401 -> "no or wrong access token"
        else -> "this token's role may not do that"
    }
    val hint = if (deviceHost) {
        "~/.config/corral/access must contain the daemon host's CORRAL_RULE_TOKEN"
    } else {
        "check ~/.config/corral/access"
    }
    return "daemon: FAIL - $url answered HTTP $status ($cause; $hint)"
}

/** `Authorization` header spelling; null when there is no token to send. */
internal fun bearerAuthorization(token: String?): String? = token?.let { "Bearer $it" }

/**
 * `corral access token mint [--role monitor|rule]`: create the access file when absent (both tokens,
 * 0600) and fill only missing lines on an existing one; return the requested role's token. Minting
 * over an existing credential never replaces it — that is [rotateAccess]'s job.
 */
internal fun mintAccess(
    path: Path,
    role: DaemonRole,
    generate: () -> String = AccessFile::generate,
): String {
    if (AccessFile.load(path)?.ruleToken == null) AccessFile.upsert(path, DaemonRole.RULE, generate())
    if (AccessFile.load(path)?.monitorToken == null) AccessFile.upsert(path, DaemonRole.MONITOR, generate())
    val table = AccessFile.load(path)!!
    return when (role) {
        DaemonRole.RULE -> table.ruleToken!!
        DaemonRole.MONITOR -> table.monitorToken!!
    }
}

/**
 * `corral access token rotate [--role monitor|rule]`: replace exactly one line with a fresh token
 * and return it. The other role and every comment stay byte-for-byte; the daemon reloads on the
 * next request and revokes everything bound to the old generation.
 */
internal fun rotateAccess(
    path: Path,
    role: DaemonRole,
    generate: () -> String = AccessFile::generate,
): String {
    mintAccess(path, role, generate)
    val value = generate()
    AccessFile.upsert(path, role, value)
    return value
}

/** `--role monitor|rule`, defaulting to the monitor token: the one a remote console needs. */
internal fun accessRole(args: List<String>): DaemonRole? {
    var role = DaemonRole.MONITOR
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        val raw = when {
            arg == "--role" -> args.getOrNull(i + 1) ?: return null
            arg.startsWith("--role=") -> arg.substringAfter('=')
            else -> return null
        }
        role = when (raw) {
            "monitor" -> DaemonRole.MONITOR
            "rule" -> DaemonRole.RULE
            else -> return null
        }
        i += if (arg == "--role") 2 else 1
    }
    return role
}

/** Usage spelling for `corral machines`, shared by the help text and the CLI itself. */
internal const val MACHINES_USAGE =
    "machines list|show N|add <ip> --name N [--role monitor|rule] [--note T]|enable N|disable N|remove N --yes"

private fun machineRoleName(role: DaemonRole): String = when (role) {
    DaemonRole.RULE -> "rule"
    DaemonRole.MONITOR -> "monitor"
}

private fun machinesUsageError(): Int {
    System.err.println("corral: usage: corral $MACHINES_USAGE")
    return 2
}

private fun unknownMachine(name: String): Int {
    System.err.println("corral: unknown machine: $name")
    return 1
}

private fun addMachineEntry(dir: Path, rest: List<String>): Int {
    var ipRaw: String? = null
    var name: String? = null
    var role: DaemonRole? = null
    var roleSeen = false
    var note: String? = null
    var bad = false
    var i = 0
    while (i < rest.size) {
        val a = rest[i]
        when {
            a == "--name" || a.startsWith("--name=") -> {
                val v = if (a == "--name") rest.getOrNull(++i) else a.substringAfter('=')
                if (v == null || name != null) bad = true else name = v
            }
            a == "--role" || a.startsWith("--role=") -> {
                val v = if (a == "--role") rest.getOrNull(++i) else a.substringAfter('=')
                val parsed = when (v) {
                    "monitor" -> DaemonRole.MONITOR
                    "rule" -> DaemonRole.RULE
                    else -> null
                }
                if (parsed == null || roleSeen) bad = true else { role = parsed; roleSeen = true }
            }
            a == "--note" || a.startsWith("--note=") -> {
                val v = if (a == "--note") rest.getOrNull(++i) else a.substringAfter('=')
                if (v == null || note != null) bad = true else note = v
            }
            a.startsWith("-") -> bad = true
            ipRaw == null -> ipRaw = a
            else -> bad = true
        }
        i++
    }
    val nameValue = name
    if (bad || ipRaw == null || nameValue == null) return machinesUsageError()
    val ip = Whitelist.normalizeIp(ipRaw) ?: run {
        System.err.println("corral: invalid machine IP: $ipRaw")
        return 2
    }
    if (!Whitelist.validName(nameValue)) {
        System.err.println("corral: invalid machine name: $nameValue")
        return 2
    }
    val rawNote = note.orEmpty()
    Whitelist.noteError(rawNote)?.let {
        System.err.println("corral: invalid machine note: $it")
        return 2
    }
    val noteValue = rawNote.trim()
    if (Files.exists(dir.resolve(nameValue)) || Whitelist.load(dir).containsKey(nameValue)) {
        System.err.println("corral: machine already exists: $nameValue (conflict)")
        return 1
    }
    val entry = MachineEntry(
        name = nameValue,
        ip = ip,
        role = role ?: DaemonRole.MONITOR,
        enabled = true,
        created = Instant.now().toString(),
        note = noteValue,
    )
    Whitelist.write(dir, entry)
    println("added machine ${entry.name} (${entry.ip}, ${machineRoleName(entry.role)})")
    return 0
}

/**
 * `corral machines ...`: manage `whitelist.d` entries directly (like `corral access token`),
 * printing metadata only. Exit codes: 0 success, 1 unknown/invalid target or duplicate name,
 * 2 usage or bad input (and a remove without `--yes`).
 */
internal fun machinesCommand(args: List<String>, dir: Path = Whitelist.defaultDir()): Int {
    val sub = args.firstOrNull()
    val rest = args.drop(1)
    return when (sub) {
        "list" -> {
            if (rest.isNotEmpty()) return machinesUsageError()
            val machines = Whitelist.load(dir).values.sortedBy { it.name }
            if (machines.isEmpty()) {
                println("no machines")
            } else {
                println("NAME\tIP\tROLE\tSTATE\tNOTE")
                for (m in machines) {
                    println(listOf(
                        m.name, m.ip, machineRoleName(m.role),
                        if (m.enabled) "enabled" else "disabled", m.note,
                    ).joinToString("\t"))
                }
            }
            0
        }
        "show" -> {
            if (rest.size != 1) return machinesUsageError()
            val name = rest[0]
            if (!Whitelist.validName(name)) return unknownMachine(name)
            val entry = Whitelist.load(dir)[name] ?: return unknownMachine(name)
            println("name: ${entry.name}")
            println("ip: ${entry.ip}")
            println("role: ${machineRoleName(entry.role)}")
            println("enabled: ${entry.enabled}")
            if (entry.created.isNotEmpty()) println("created: ${entry.created}")
            if (entry.hostname.isNotEmpty()) println("hostname: ${entry.hostname}")
            println("note: ${entry.note}")
            0
        }
        "add" -> addMachineEntry(dir, rest)
        "enable", "disable" -> {
            if (rest.size != 1) return machinesUsageError()
            val name = rest[0]
            if (!Whitelist.validName(name)) return unknownMachine(name)
            val enabled = sub == "enable"
            if (!Whitelist.setEnabled(dir, name, enabled)) return unknownMachine(name)
            println(if (enabled) "enabled $name" else "disabled $name")
            0
        }
        "remove" -> {
            var name: String? = null
            var yes = false
            var bad = false
            for (a in rest) {
                when {
                    a == "--yes" -> yes = true
                    a.startsWith("-") || name != null -> bad = true
                    else -> name = a
                }
            }
            val nameValue = name
            if (bad || nameValue == null) return machinesUsageError()
            if (!Whitelist.validName(nameValue)) return unknownMachine(nameValue)
            if (!yes) {
                System.err.println("corral: refusing to remove machine $nameValue without confirmation; re-run with: corral machines remove $nameValue --yes")
                return 2
            }
            if (!Whitelist.remove(dir, nameValue)) return unknownMachine(nameValue)
            println("removed $nameValue")
            0
        }
        else -> machinesUsageError()
    }
}

/**
 * corral CLI — all logic in the jar (portable), launched by two-line shims.
 * claim: JVM exits right after printing -> no pid recorded -> TTL-bound lease (MVP `adb-lease claim` semantics).
 * lease: JVM outlives the child -> pid recorded -> instant crash recovery (MVP `withdev` semantics).
 */
object CorralCli {    // A record file means this is a device host (client mode), not the host running the daemon.
    private val homeDir = Path.of(System.getProperty("user.home"))
    private val recordPath = homeDir.resolve(".config/corral/url")
    private val recordPresent = runCatching { Files.isRegularFile(recordPath) }.getOrDefault(false)
    // env > install record > local default (see resolveCorralTarget); the record is what a
    // device-host install writes so a plain `corral` reaches the right daemon without the caller
    // setting anything. Its ADB_SERVER_SOCKET line is honoured when the URL came from it, or when
    // the environment names the same URL (the headless tunnel case).
    private val target = resolveCorralTarget(System.getenv(), recordPath)
    private val url = target.url
    private val clientMode = target.clientMode
    // A device host (a record file, or a directly remote URL) reaches a daemon whose PID table
    // cannot see this machine; only a plain host install has a local daemon and full-TTL leases.
    private val deviceHost = recordPresent || !isLoopbackHost(urlHost(url))

    /** The environment's socket when set, else the record's line (when the record applies to the URL). */
    private fun effectiveAdbSocket(): String? =
        System.getenv("ADB_SERVER_SOCKET")?.takeIf { it.isNotBlank() } ?: target.recordSocket

    private fun adbDecision(): AdbServerDecision =
        decide(url, effectiveAdbSocket(), clientMode = clientMode,
            recordPath = recordPath.toString(), recordUrl = target.recordUrl)

    // Resolved once per process so claim/free in one invocation use the same owner.
    private val owner: String by lazy { resolveOwner() }
    private val rules: GateRules by lazy { RulesFile.load() }

    /**
     * Lease owner identity — the declared corral identifier wins, else process ancestry:
     * CORRAL_OWNER > proc:<comm>:<pid>:<starttime> (universal) > user:$USER
     */
    private fun resolveOwner(): String {
        System.getenv("CORRAL_OWNER")?.takeIf { it.isNotBlank() }?.let { return it }
        processOwner()?.let { return it }
        return "user:" + (System.getenv("USER") ?: System.getProperty("user.name"))
    }

    // CORRAL_ADB first (the only SDK pointer the daemon unit sets; install.sh computed and
    // trusts it) — it points at the real binary (adb.real), the shim is its sibling "adb".
    // Then the same detection order as install.sh: ANDROID_HOME, ANDROID_SDK_ROOT, default path.
    private fun findSdkAdb(corralAdb: String? = System.getenv("CORRAL_ADB")): String? {
        val fromCorral = corralAdb?.let(::shimPathOf)
        // both spellings per source: extensionless on unix, adb.exe on Windows
        fun sdkCandidates(root: String) = listOf("$root/platform-tools/adb", "$root/platform-tools/adb.exe")
        val candidates = buildList {
            fromCorral?.let { add(it) }
            System.getenv("ANDROID_HOME")?.let { addAll(sdkCandidates(it)) }
            System.getenv("ANDROID_SDK_ROOT")?.let { addAll(sdkCandidates(it)) }
            // Windows installs the SDK under %LOCALAPPDATA%\Android\Sdk, not the user-home
            // default; the candidate simply does not exist on Linux, so behaviour is unchanged.
            System.getenv("LOCALAPPDATA")?.let { addAll(sdkCandidates("$it/Android/Sdk")) }
            addAll(sdkCandidates(System.getProperty("user.home") + "/Android/Sdk"))
        }
        return candidates.firstOrNull { File(it).exists() } ?: candidates.firstOrNull()
    }

    /** The real binary the wrapper must exec — never the corral shim, or we would recurse. */
    private fun findRealAdb(): String? {
        val sdk = findSdkAdb()
        val candidates = listOfNotNull(
            System.getenv("CORRAL_REAL_ADB")?.takeIf { it.isNotBlank() },
            System.getenv("CORRAL_ADB")?.takeIf { it.isNotBlank() }) +
            listOfNotNull(sdk?.let { if (File("$it.real").exists()) "$it.real" else null }) +
            listOfNotNull(sdk)
        return candidates.firstOrNull { File(it).canExecute() && !isCorralShim(it) }
    }

    private fun isCorralShim(path: String) =
        runCatching { File(path).inputStream().use { it.readNBytes(512).decodeToString().contains("corral adb wrapper") } }
            .getOrDefault(false)

    /**
     * Prepend the configured adb's directory to the wrapped child's PATH, so a bare `adb` resolves
     * even when the session that launched the CLI has no platform-tools on PATH (Windows smoke:
     * `corral lease -- adb ...` died with CreateProcess error=2). PATH key casing varies on Windows.
     */
    private fun ProcessBuilder.withAdbOnPath() = apply {
        val dir = findRealAdb()?.let { File(it).parent } ?: return@apply
        val env = environment()
        val key = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
        env[key] = env[key]?.takeIf { it.isNotBlank() }?.let { "$dir${File.pathSeparator}$it" } ?: dir
    }

    private fun execRealAdb(argv: List<String>, adbServer: AdbServerDecision): Nothing {
        val adb = findRealAdb() ?: run {
            System.err.println("corral: real adb not found; set CORRAL_ADB or CORRAL_REAL_ADB"); exitProcess(127) }
        val pb = ProcessBuilder(commandArgv(listOf(adb) + argv))
        applyTo(pb.environment(), adbServer)
        val code = try {
            pb.inheritIO().start().waitFor()
        } catch (e: IOException) {
            System.err.println("corral: failed to exec $adb (${e.message})"); exitProcess(127)
        }
        exitProcess(code)
    }

    private fun denyText(serial: String?, reason: String): String =
        "corral: " + (if (serial != null) "lease check failed for $serial: $reason" else reason) +
            "\nLease it first:\n  corral lease -- <cmd>\n  ser=\$(corral claim) && ANDROID_SERIAL=\$ser <cmd>\nstatus: corral status"

    // Walk up from the JVM's parent (like the wrapper starts at $PPID); the first
    // non-shell ancestor is the agent. Read /proc/<pid>/stat directly so comm and
    // starttime match the bash wrapper byte for byte.
    private fun processOwner(): String? = agentAncestor()?.let { "proc:${it.first}:${it.second}:${it.third}" }

    /** The agent's pid from the ancestry walk (see processOwner) — the holder that outlives this CLI. */
    private fun agentPid(): Long = agentAncestor()?.second ?: 0

    /**
     * The pid to record on a lease as a liveness hint, or 0 for TTL-bound.
     * Session id is the identity; a pid is only a valid liveness signal when the process
     * actually spans the work. A declared `CORRAL_OWNER` is a durable identity — the process
     * is not the session (Air starts a fresh process per prompt) — so pinning the lease to
     * the pid would break the hold; send 0 and lean on the TTL. Only `proc:` owners (process
     * ancestry, no declared identifier) get pid liveness, because there the process is the session.
     */
    private fun holderPid(): Long =
        if (owner.startsWith("proc:")) agentPid() else 0

    /** pid -> parent pid, cross-platform (ProcessHandle). */
    private fun parentPid(pid: Long): Long? =
        ProcessHandle.of(pid).orElse(null)?.parent()?.orElse(null)?.pid()

    /** (comm, start) from /proc when present, else from ProcessHandle — Linux keeps byte-parity. */
    private fun commAndStart(pid: Long): Pair<String, Long>? =
        statOf(pid) ?: processInfoOf(pid)

    /** First non-shell ancestor as (comm, pid, starttime), or null if none (→ user:$USER). */
    private fun agentAncestor(): Triple<String, Long, Long>? =
        pickAgentAncestor(ProcessHandle.current().pid(), ::parentPid, ::commAndStart,
            shellSkip = rules.shellSkip.ifEmpty { DEFAULT_SHELL_SKIP },
            initFloor = rules.initFloor.ifEmpty { DEFAULT_INIT_FLOOR })

    private val http = HttpClient.newHttpClient()

    /** The rule token every daemon call presents; null in legacy-local mode (no access file). */
    private val token: String? by lazy { accessRuleToken() }

    /** Attach the bearer from the access file to one outgoing call (never to a non-daemon URL). */
    private fun HttpRequest.Builder.corralAuth(): HttpRequest.Builder =
        apply { bearerAuthorization(token)?.let { header("Authorization", it) } }

    /** The startup grace is spent on this process's first daemon call; later failures are real. */
    @Volatile private var startupGraceSpent = false

    /**
     * Whether this daemon serves a simulated pool (I7), read once per invocation from
     * `/api/status`. False when it cannot be read — an unreachable daemon reports that itself —
     * and false for a daemon that predates the field, which is a real one.
     */
    private val demoDaemon: Boolean by lazy {
        runCatching {
            val r = http.send(HttpRequest.newBuilder(URI.create("$url/api/status"))
                .corralAuth().timeout(Duration.ofSeconds(DAEMON_CALL_TIMEOUT_SECONDS)).GET().build(),
                HttpResponse.BodyHandlers.ofString())
            if (r.statusCode() == 200) corralJson.decodeFromString<StatusResponse>(r.body()).demo else false
        }.getOrDefault(false)
    }

    /**
     * The DEMO line for an inspection verb. On stderr on purpose: `corral devices`/`status`/`queue`
     * print the daemon's own JSON on stdout, and a label must not break a pipe. The JSON carries the
     * machine-readable `demo` field; this is the human one.
     */
    private fun labelIfDemo() {
        if (demoDaemon) System.err.println(demoCliLine())
    }

    private fun get(path: String) = ok(sendGet(path)).body()

    /**
     * A bounded GET whose first use in the process tolerates the daemon's startup window. The grace
     * is spent once: if it expires the daemon is not coming back on this command, so later calls in
     * the same process fail at once rather than waiting the budget again.
     */
    private fun sendGet(path: String, timeoutSeconds: Long = DAEMON_CALL_TIMEOUT_SECONDS): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("$url$path"))
            .corralAuth().timeout(Duration.ofSeconds(timeoutSeconds)).GET().build()
        val send = { http.send(request, HttpResponse.BodyHandlers.ofString()) }
        if (startupGraceSpent) return send()
        startupGraceSpent = true
        return retryWhileConnecting(send = send)
    }

    /** The daemon's cached update check for the plumbing verbs; null when unreachable or non-200. */
    private fun fetchUpdate(): UpdateInfo? = runCatching {
        val r = sendGet("/api/update", UPDATE_CHECK_TIMEOUT_SECONDS)
        if (r.statusCode() == 200) corralJson.decodeFromString<UpdateInfo>(r.body()) else null
    }.getOrNull()

    /** Fetch a device PNG and exit; on non-200 print the denial body and exit 1. */
    private fun screenshot(serial: String, out: String): Nothing {
        val resp = http.send(
            HttpRequest.newBuilder(URI.create("$url/api/devices/${URLEncoder.encode(serial, StandardCharsets.UTF_8)}/screenshot" +
                "?owner=${URLEncoder.encode(owner, StandardCharsets.UTF_8)}"))
                .corralAuth().timeout(Duration.ofSeconds(SCREENSHOT_TIMEOUT_SECONDS)).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() != 200) {
            val body = String(resp.body(), StandardCharsets.UTF_8)
            // Review 59/60/61: the same mapping as every other CLI verb — 401 names the missing or
            // wrong token, 403 keeps the daemon's denial text (the monitor screenshot policy), and
            // any other HTTP failure says `daemon answered HTTP <code>: <body>`, never a bare
            // "screenshot failed" that hides the status.
            System.err.println(
                daemonAuthMessage(resp.statusCode(), body, passForbiddenBody = true)
                    ?: daemonHttpFailureLine(resp.statusCode(), body),
            )
            exitProcess(1)
        }
        try {
            Files.write(Path.of(out), resp.body())
        } catch (e: IOException) {
            System.err.println("corral: cannot write $out (${e.message})"); exitProcess(1)
        }
        writeProvenanceSidecar(serial, out)
        println("$out (${resp.body().size} bytes)")
        exitProcess(0)
    }

    /**
     * Record the device's build provenance beside the PNG (DN-1). The screenshot is already
     * written, so a provenance failure is recorded in the sidecar and warned on stderr, never
     * allowed to change the exit code: provenance is observational data.
     */
    private fun writeProvenanceSidecar(serial: String, out: String) {
        val sidecar = Path.of("$out.provenance.json")
        val (body, error) = try {
            val r = sendGet(
                "/api/devices/${URLEncoder.encode(serial, StandardCharsets.UTF_8)}/build-provenance",
                BUILD_PROVENANCE_TIMEOUT_SECONDS,
            )
            if (r.statusCode() == 200) r.body() to null
            else null to "HTTP ${r.statusCode()}: ${r.body()}"
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        }
        val text = body ?: corralJson.encodeToString(JsonObject(mapOf(
            "serial" to JsonPrimitive(serial),
            "checkedAt" to JsonPrimitive(System.currentTimeMillis()),
            "error" to JsonPrimitive(error!!.replace('\n', ' ').replace('\r', ' ')),
        )))
        try {
            Files.writeString(sidecar, text)
        } catch (e: Exception) {
            System.err.println("corral: cannot write provenance sidecar $sidecar (${e.message})")
        }
        if (error != null) {
            System.err.println("corral: provenance sidecar failed: ${error.replace('\n', ' ').replace('\r', ' ')}")
        }
    }

    /**
     * A POST/DELETE to the daemon, always bounded. [timeoutSeconds] is a bound, not a hint:
     * `HttpRequest.Builder.timeout` rejects a zero duration, so no call can be left unbounded —
     * that is the whole point (row 52).
     */
    private fun send(method: String, path: String, body: String,
                     timeoutSeconds: Long = DAEMON_CALL_TIMEOUT_SECONDS,
                     passForbiddenBody: Boolean = false) = http.send(
        HttpRequest.newBuilder(URI.create("$url$path"))
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json")
            .corralAuth().timeout(Duration.ofSeconds(timeoutSeconds))
            .build(),
        HttpResponse.BodyHandlers.ofString()).let { ok(it, passForbiddenBody) }.body()

    /** The same call without the `>= 400` abort: the caller reads the status itself. */
    private fun trySend(method: String, path: String, body: String,
                        timeoutSeconds: Long = DAEMON_CALL_TIMEOUT_SECONDS) = http.send(
        HttpRequest.newBuilder(URI.create("$url$path"))
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json")
            .corralAuth().timeout(Duration.ofSeconds(timeoutSeconds))
            .build(),
        HttpResponse.BodyHandlers.ofString())

    private fun ok(r: HttpResponse<String>, passForbiddenBody: Boolean = false) = r.also {
        daemonAuthMessage(it.statusCode(), it.body(), passForbiddenBody)?.let { msg ->
            System.err.println(msg)
            exitProcess(1)
        }
        if (it.statusCode() >= 400) {
            System.err.println(daemonHttpFailureLine(it.statusCode(), it.body()))
            exitProcess(1)
        }
    }

    /**
     * Hand the lease back. Bounded like the renew: this runs on the exit path and in the
     * shutdown hook, so a daemon that accepts the connection and never answers must not park the
     * CLI after the command has already finished (row 52). The lease is then freed by the
     * daemon's own TTL/pid machinery — the designed fallback, not a loss.
     */
    private fun release(serial: String) {
        runCatching {
            val r = http.send(HttpRequest.newBuilder(URI.create("$url/api/leases/$serial"))
                .timeout(Duration.ofSeconds(EXIT_PATH_TIMEOUT_SECONDS))
                .method("DELETE", HttpRequest.BodyPublishers.ofString(Json.encodeToString(FreeRequest(owner = owner))))
                .header("Content-Type", "application/json").corralAuth().build(), HttpResponse.BodyHandlers.ofString())
            if (r.statusCode() >= 400) {
                val line = daemonAuthMessage(r.statusCode(), r.body(), passForbiddenBody = true)
                    ?: daemonHttpFailureLine(r.statusCode(), r.body())
                System.err.println(line)
            }
        }
    }

    /**
     * Renew [serial] and register the pids still driving it — this CLI and the command it runs.
     * A SIGKILLed CLI runs no shutdown hook, so without the pid list the daemon would prune the
     * lease on the CLI's dead pid and hand a still-busy device to the next ticket (review 46 §2).
     * The heartbeat calls the same endpoint while the command runs, so the TTL of a live CLI never
     * runs out (review 48 §3). Owner-scoped by the renew, bounded, and best-effort: an unreachable
     * daemon leaves the old pid/TTL machinery in charge and never changes what the command returns.
     */
    private fun renewLease(serial: String, pids: List<Long>, ttlSeconds: Long = leaseTtlSeconds()) {
        runCatching {
            http.send(HttpRequest.newBuilder(URI.create("$url/api/leases/$serial/renew"))
                .timeout(Duration.ofSeconds(EXIT_PATH_TIMEOUT_SECONDS))
                .method("POST", HttpRequest.BodyPublishers.ofString(
                    Json.encodeToString(RenewRequest(owner = owner, ttlSeconds = ttlSeconds, pids = pids))))
                .header("Content-Type", "application/json").corralAuth().build(), HttpResponse.BodyHandlers.ofString())
        }
    }

    /** Claim one free device; retries on a raced busy (409 {"busy":...}), null when none free. */
    private fun claimFree(owner: String, pid: Long, selector: Selector = Selector(),
                          ttlSeconds: Long = leaseTtlSeconds()): String? {
        repeat(5) {
            val r = trySend("POST", "/api/leases",
                Json.encodeToString(ClaimRequest(selector = selector, owner = owner, pid = pid,
                    ttlSeconds = ttlSeconds, hostId = HostIdentity.id)))
            if (r.statusCode() == 200)
                return Json.parseToJsonElement(r.body()).jsonObject["serial"]!!.jsonPrimitive.content
            daemonAuthMessage(r.statusCode(), r.body(), passForbiddenBody = true)?.let {
                System.err.println(it); exitProcess(1)
            }
            if (r.statusCode() != 409) {
                System.err.println(daemonHttpFailureLine(r.statusCode(), r.body())); exitProcess(1)
            }
            if (r.body().contains("\"busy\"")) return@repeat // raced; try again
            return null // 409 no-free-device -> stop
        }
        return null
    }

    /** Claim one device now; on 409 print a plain message (not the raw busy JSON) and exit 1. */
    private fun claimOne(selector: Selector, pid: Long, ttlSeconds: Long = leaseTtlSeconds()): String {
        val r = trySend("POST", "/api/leases",
            Json.encodeToString(ClaimRequest(selector = selector, owner = owner, pid = pid,
                ttlSeconds = ttlSeconds, hostId = HostIdentity.id)))
        if (r.statusCode() == 200)
            return Json.parseToJsonElement(r.body()).jsonObject["serial"]!!.jsonPrimitive.content
        daemonAuthMessage(r.statusCode(), r.body(), passForbiddenBody = true)?.let {
            System.err.println(it); exitProcess(1)
        }
        System.err.println(claimFailureLine(selector, r.statusCode(), r.body()))
        exitProcess(1)
    }

    private fun String.str(field: String) =
        Json.parseToJsonElement(this).jsonObject[field]!!.jsonPrimitive.content

    /** Matching emulators still booting, read straight from the daemon's device list. */
    private fun bootingMatches(selector: Selector): Int = runCatching {
        decodeDeviceList(get("/api/devices"))
            .count { it.transport == "emulator" && !it.booted && selector.matchesFields(it) }
    }.getOrDefault(0)

    /** A ticket that hit its deadline: say so, naming the selector and — for emulators — a booting match. */
    private fun waitTimedOut(selector: Selector, waitSeconds: Long): Nothing {
        val booting = bootingMatches(selector)
        val tail = if (booting > 0) "; $booting matching emulator(s) still booting" else ""
        System.err.println("corral: gave up after ${waitSeconds}s waiting for $selector$tail")
        exitProcess(1)
    }

    /**
     * Enter the FIFO ticket queue, block until a matching device is offered (accepting it here), and
     * return its serial. From the acceptance on it is a normal owner-scoped lease: [holderPid] is the
     * liveness signal, and it lives until [release] or that pid dies. The shutdown hook always cancels
     * an UNSERVED ticket; with [releaseOnExit] it also hands a served lease back when this process
     * exits — `wait`'s documented contract. A queueing `lease` passes false: it releases in
     * [runHolding]'s finally, and a killed CLI is covered by the pid/TTL machinery like a plain claim.
     */
    private fun awaitServed(sel: Selector, waitSeconds: Long, holderPid: Long,
                            releaseOnExit: Boolean, ttlSeconds: Long = leaseTtlSeconds()): String {
        // Own pid: killing this CLI frees the ticket at once (the daemon skips dead pids).
        val ticket = send("POST", "/api/leases",
            Json.encodeToString(ClaimRequest(selector = sel, owner = owner,
                pid = ProcessHandle.current().pid(), ttlSeconds = ttlSeconds, waitSeconds = waitSeconds,
                hostId = HostIdentity.id)), passForbiddenBody = true).str("ticket")
        val served = AtomicReference<String?>(null)
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching {
                val s = served.get()
                if (s != null) { if (releaseOnExit) release(s) }
                else http.send(HttpRequest.newBuilder(URI.create("$url/api/leases/tickets/$ticket"))
                    .timeout(Duration.ofSeconds(EXIT_PATH_TIMEOUT_SECONDS))
                    .method("DELETE", HttpRequest.BodyPublishers.ofString(
                        Json.encodeToString(TicketCancelRequest(owner = owner))))
                    .header("Content-Type", "application/json")
                    .corralAuth()
                    .build(), HttpResponse.BodyHandlers.ofString())
            }
        })
        while (true) {
            val r = trySend("POST", "/api/leases/tickets/$ticket/poll",
                Json.encodeToString(TicketPollRequest(owner = owner, pid = holderPid)))
            when (r.statusCode()) {
                200 -> { val serial = r.body().str("serial"); served.set(serial); return serial }
                202 -> Thread.sleep(runCatching { r.body().str("retryAfterMs").toLong() }.getOrDefault(1000L))
                else -> {
                    daemonAuthMessage(r.statusCode(), r.body(), passForbiddenBody = true)?.let {
                        System.err.println(it); exitProcess(1)
                    }
                    if (r.statusCode() == 410) waitTimedOut(sel, waitSeconds)
                    System.err.println(daemonHttpFailureLine(r.statusCode(), r.body()))
                    exitProcess(1)
                }
            }
        }
    }

    /**
     * Run [cmd] holding [serial]: `ANDROID_SERIAL` and `CORRAL_OWNER` exported, the derived adb server
     * socket applied, the configured adb's directory on PATH, and the lease returned however the
     * command ends. This CLI process outlives
     * the child, so the pid recorded on the lease keeps it held for exactly the command's lifetime —
     * and for a CLI that is SIGKILLed instead of signalled, the child's own pid is registered with
     * the daemon as soon as it starts (review 46 §2). A heartbeat renews the lease while the command
     * runs, so the TTL bounds only a CLI that stopped renewing (review 48 §3).
     */
    private fun runHolding(serial: String, cmd: List<String>, adbServer: AdbServerDecision,
                           ttlSeconds: Long = leaseTtlSeconds()): Int {
        var resolved: Boolean? = null
        val launchArgv = commandArgv(cmd, onResolved = { resolved = it })
        val pids = AtomicReference(listOf(ProcessHandle.current().pid()))
        val heartbeat = LeaseHeartbeat(ttlSeconds,
            intervalMillis = holdingHeartbeatMillis(ttlSeconds, deviceHost)) {
            renewLease(serial, pids.get(), ttlSeconds)
        }
        return runLeased(cmd, resolved, {
            ProcessBuilder(launchArgv).apply {
                environment()["ANDROID_SERIAL"] = serial
                environment()["CORRAL_OWNER"] = owner
                applyTo(environment(), adbServer)
            }.withAdbOnPath()
        }, onStart = { child ->
            pids.set(listOf(ProcessHandle.current().pid(), child.pid()))
            renewLease(serial, pids.get(), ttlSeconds)
        }, heartbeat = heartbeat) {
            release(serial)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // enroll validates only its winning URL source, so a valid --url overrides a bad CORRAL_URL.
        if (args.firstOrNull() != "enroll") {
            unusableEnvCorralUrl(System.getenv())?.let {
                System.err.println("corral: CORRAL_URL ($it) is not a usable URL - fix the env or the record file")
                exitProcess(1)
            }
        }
        try {
            run(args)
        } catch (e: IOException) {
            System.err.println("corral: daemon unreachable at $url (${unreachableDetail(e)})")
            exitProcess(1)
        }
    }

    private fun run(args: Array<String>) {
        val pid = ProcessHandle.current().pid()
        when (args.firstOrNull() ?: "help") {
            // Version is answered from the jar's own resource, with no daemon and no device.
            "--version", "-V" -> { println(VersionSource.version); exitProcess(0) }
            "demo" -> exitProcess(runDemo(args.drop(1), demoOutput()))
            "devices" -> { labelIfDemo(); println(get("/api/devices")) }
            "status" -> { labelIfDemo(); println(get("/api/status")) }
            "owner" -> println(owner)
            "screenshot" -> {
                labelIfDemo()
                var serial = ""
                var out = ""
                val rest = args.drop(1)
                var i = 0
                while (i < rest.size) {
                    when {
                        rest[i] == "--out" -> out = rest.getOrNull(++i) ?: usage(2)
                        rest[i].startsWith("--out=") -> out = rest[i].substringAfter("=")
                        serial.isEmpty() -> serial = rest[i]
                        else -> usage(2)
                    }
                    i++
                }
                if (serial.isEmpty()) usage(2)
                screenshot(serial, out.ifEmpty { "$serial.png" })
            }
            "events" -> {
                labelIfDemo()
                val target = URI.create(url.replaceFirst("http", "ws") + "/ws/events")
                var backoff = 1000L
                while (true) {
                    val closed = CountDownLatch(1)
                    try {
                        val ws = http.newWebSocketBuilder()
                            .connectTimeout(Duration.ofSeconds(EVENTS_CONNECT_TIMEOUT_SECONDS))
                        bearerAuthorization(token)?.let { ws.header("Authorization", it) }
                        ws.buildAsync(target, object : WebSocket.Listener {
                            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean) =
                                CompletableFuture.completedFuture(webSocket).also { webSocket.request(1); println(data) }
                            override fun onError(webSocket: WebSocket, error: Throwable) { closed.countDown() }
                            override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletableFuture<*> {
                                closed.countDown(); return CompletableFuture.completedFuture(null)
                            }
                        }).join()
                        closed.await(); backoff = 1000L
                    } catch (_: Exception) { /* fall through to reconnect */ }
                    System.err.println("corral: events disconnected; retrying in ${backoff / 1000}s")
                    Thread.sleep(backoff); backoff = (backoff * 2).coerceAtMost(5000L)
                }
            }
            "doctor" -> {
                var problems = 0
                labelIfDemo()
                var poolStatus: Int? = null
                var poolBody = ""
                val pool: List<Device>? = try {
                    val r = sendGet("/api/devices")
                    poolStatus = r.statusCode()
                    poolBody = r.body()
                    if (r.statusCode() == 200) decodeDeviceList(r.body()) else null
                } catch (_: Exception) { null }
                val daemonLineStatus = poolStatus
                if (pool != null) println("daemon: ok ($url, ${pool.size} device(s))")
                else if (daemonLineStatus == 401 || daemonLineStatus == 403) {
                    println(doctorAuthFailureLine(daemonLineStatus!!, url, deviceHost = recordPresent))
                    problems++
                } else if (daemonLineStatus != null && daemonLineStatus != 200) {
                    println("daemon: FAIL - $url: ${daemonHttpFailureLine(daemonLineStatus, poolBody)}")
                    problems++
                } else {
                    println("daemon: FAIL - unreachable at $url (${daemonDownHint(deviceHost = recordPresent, home = homeDir)})")
                    problems++
                }
                // an empty pool is not a failure, but silence reads as "nothing is plugged in"
                emptyPoolHint(pool)?.let { println("devices: hint - $it") }
                // a wedged emulator is stuck, not booting: name it and its remedy (Windows smoke H2).
                // Read the daemon's own doctor layer, not the pool: a wedge before adb lists the AVD
                // has no pool serial to flag, so /api/doctor is the only place that knows about it.
                val doctor = runCatching {
                    val r = sendGet("/api/doctor")
                    if (r.statusCode() == 200) decodeDoctorResponse(r.body()) else null
                }.getOrNull()
                emulatorProblems(doctor).forEach {
                    println("emulators: FAIL - $it"); problems++
                }
                // A demo has no gate to probe and no network to reach: its own doctor already
                // reports the demo layer and both host layers as SKIPPED, so print that rather than
                // re-deriving local verdicts from a home a demo never uses (I2, I4, I7).
                if (demoDaemon) {
                    doctor?.layers?.filter { it.layer != "daemon" }?.forEach {
                        println("${it.layer}: ${it.status} - ${it.detail}")
                    }
                    println(demoUpdateRefusal())
                    if (problems > 0) exitProcess(1)
                    return
                }

                // Inbound-firewall posture: local daemon host only, read-only and advisory (never a
                // doctor failure). The local config record supplies CORRAL_BIND and CORRAL_PORT.
                // A device host cannot inspect the daemon host's firewall from here.
                if (deviceHost) {
                    println("firewall: skipped - not the daemon host; $FIREWALL_LOCAL_ONLY")
                } else {
                    val postureConfig = runCatching { localFirewallConfig() }.getOrNull()
                    if (postureConfig == null) {
                        println("firewall: could not inspect - local daemon config unavailable; $FIREWALL_LOCAL_ONLY")
                    } else {
                        firewallPostureLines(postureConfig.bindHost, postureConfig.port).forEach(::println)
                    }
                }

                // prefer the daemon's own configured adb (its unit env may differ from this shell's);
                // the unit points CORRAL_ADB at the real binary (adb.real), shimPathOf maps it to the
                // shim. No fallback chain here: a stale/moved SDK must FAIL, not silently pass this
                // shell's tree — the daemon wouldn't be using that one.
                // A device host (record file present) is the opposite case: the shim THIS shell sees
                // is the one gradle/AGP will run, so doctor checks the local tree and the adb server
                // at ADB_SERVER_SOCKET instead of the daemon host's configured binary.
                val daemonAdb = if (recordPresent) null else runCatching {
                    val r = sendGet("/api/status")
                    if (r.statusCode() != 200) return@runCatching null
                    Json.parseToJsonElement(r.body()).jsonObject["adb"]
                        ?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && ('/' in it || '\\' in it) }
                }.getOrNull()
                val shellAdb = findSdkAdb()
                val sdkAdb = if (recordPresent) shellAdb else daemonAdb?.let(::shimPathOf) ?: shellAdb
                if (!recordPresent && daemonAdb != null && sdkAdb != shellAdb)
                    println("sdk adb shim: checking the daemon's adb ($sdkAdb), not this shell's")
                val whose = if (!recordPresent && daemonAdb != null) " (the daemon's configured adb)" else ""
                when {
                    sdkAdb == null && recordPresent ->
                        println(deviceHostShimMissingLine(effectiveAdbSocket()))
                    sdkAdb == null -> println("sdk adb shim: skipped (no SDK platform-tools/adb found; set ANDROID_HOME)")
                    else -> {
                        // one vocabulary with /api/doctor: the probe classifies unmanaged paths as
                        // skipped and managed ones as ok/fail (the Windows smoke caught the two disagreeing)
                        val (status, detail) = SdkShim.probe(Path.of(sdkAdb))
                        println("sdk adb shim: $status - $detail$whose")
                        if (status == "fail") problems++
                    }
                }
                if (recordPresent) {
                    // Mirror the gate's own decision, not a separate rule: FAIL exactly where
                    // decide() refuses, and probe whatever socket it would derive, use or pass
                    // through. A remote record with no socket derives (the gate allows it), so it
                    // is no longer a FAIL here.
                    val socket = effectiveAdbSocket()
                    val verdict = doctorAdbVerdict(adbDecision(), socket, recordPath.toString())
                    verdict.line?.let(::println)
                    if (verdict.fail) problems++
                    val probe = verdict.probe
                    val target = probe?.let(::parseAdbServerSocket)
                    if (probe != null && target == null) {
                        println(unparseableSocketWarning(probe))
                    } else if (probe != null && target != null) {
                        runCatching { adbServerVersion(target) }.fold(
                            onSuccess = { version ->
                                println("adb server: ok (${probe.removePrefix("tcp:")}, version $version)")
                                val local = localAdbClientVersion(findRealAdb())
                                if (local != null && local != version)
                                    println("adb server: warning - server version $version differs from the local adb client $local; a mismatched client can kill the server")
                            },
                            onFailure = {
                                println("adb server: FAIL - unreachable at $probe (${it.message ?: it.javaClass.simpleName})")
                                problems++
                            })
                    }
                }
                val rulesPath = RulesFile.defaultPath()
                val parsed = RulesFile.load(rulesPath)
                when {
                    !rulesPath.toFile().exists() -> { println("rules: FAIL - $rulesPath missing"); problems++ }
                    parsed.readonly.isEmpty() || parsed.valueFlags.isEmpty() -> {
                        println("rules: FAIL - $rulesPath is missing readonly or valueflags"); problems++ }
                    else -> println("rules: ok ($rulesPath)")
                }
                // informational: an available update is not a failure, and an unknown must not read as current
                val info = runCatching {
                    val r = http.send(HttpRequest.newBuilder(URI.create("$url/api/update"))
                        .corralAuth().timeout(Duration.ofSeconds(UPDATE_CHECK_TIMEOUT_SECONDS)).GET().build(), HttpResponse.BodyHandlers.ofString())
                    if (r.statusCode() == 200) corralJson.decodeFromString<UpdateInfo>(r.body()) else null
                }.getOrNull()
                println(updateLine(info))
                if (problems > 0) exitProcess(1)
            }
            "update" -> {
                val rest = args.drop(1)
                val apply = rest.any { it == "--apply" }
                val repoFlag = parseRepoFlag(rest)
                val repo = repoFlag.value
                if (repoFlag.present && (repo == null || !validRepo(repo))) {
                    System.err.println("corral: --repo must be owner/name")
                    exitProcess(2)
                }
                // I5: a demo has no feed to read and nothing to install. Say so, and let --apply
                // fail: refusing loudly is the one honest answer to "install this".
                if (demoDaemon) {
                    println(demoUpdateRefusal())
                    exitProcess(if (apply) 1 else 0)
                }
                val info = fetchUpdate()
                println(updateSummary(info))
                // Without --apply this downloads nothing and runs nothing — the explicit-apply rule.
                if (!apply) { exitProcess(0) }
                val tag = info?.latestVersion
                if (info?.state != UpdateState.UPDATE_AVAILABLE || tag.isNullOrBlank()) {
                    System.err.println("corral: no update available to install - refusing to download or change anything")
                    exitProcess(1)
                }
                val applier = if (repo != null) UpdateApplier.forCli(tag, repo = repo) else UpdateApplier.forCli(tag)
                when (val result = applier.run()) {
                    is ApplyResult.Completed -> {
                        // The feed's tag is not a claim we verified; read the version back off disk.
                        val installed = installedDaemonVersion(Path.of(System.getProperty("user.home")))
                        println(if (installed != null) "update: installed v$installed" else "update: installed")
                        exitProcess(0)
                    }
                    is ApplyResult.Refused -> { System.err.println("corral: ${result.reason}"); exitProcess(1) }
                    is ApplyResult.Failed -> { System.err.println("corral: ${result.reason}"); exitProcess(1) }
                }
            }
            "check" -> {
                labelIfDemo()
                val checkOwner: String
                val serials: List<String>
                if (args.getOrNull(1) == "--owner") {
                    checkOwner = args.getOrNull(2) ?: usage(2)
                    serials = args.drop(3)
                } else {
                    checkOwner = owner
                    serials = args.drop(1)
                }
                val targets = if (serials.isEmpty())
                    Json.parseToJsonElement(get("/api/devices")).jsonArray
                        .filter { it.jsonObject["state"]!!.jsonPrimitive.content == "device" }
                        .map { it.jsonObject["serial"]!!.jsonPrimitive.content }
                else serials
                val denied = targets.mapNotNull { s ->
                    val obj = Json.parseToJsonElement(get("/api/check?serial=${URLEncoder.encode(s, StandardCharsets.UTF_8)}&owner=${URLEncoder.encode(checkOwner, StandardCharsets.UTF_8)}")).jsonObject
                    if (obj["allowed"]!!.jsonPrimitive.content == "true") null
                    else "  $s: ${obj["reason"]!!.jsonPrimitive.content}"
                }
                if (denied.isEmpty()) println("ok: ${targets.size} device(s) leased by $checkOwner")
                else {
                    System.err.println("corral: devices not leased by $checkOwner:")
                    denied.forEach(System.err::println)
                    exitProcess(1)
                }
            }
            "claim" -> {
                val (sel, rest) = parseSelector(args.drop(1).toTypedArray())
                when {
                    rest.firstOrNull() == "--all" -> {
                        var claimed = 0
                        while (true) {
                            val s = claimFree(owner, holderPid(), selector = sel) ?: break
                            println(s); claimed++
                        }
                        if (claimed == 0) { System.err.println("corral: no free device"); exitProcess(1) }
                    }
                    else -> {
                        val selector = rest.firstOrNull()?.let { sel.copy(serial = it) } ?: sel
                        println(claimOne(selector, holderPid()))
                    }
                }
            }
            "free" -> {
                val target = args.getOrNull(1)
                // A bare `corral free` frees the caller's own leases, exactly like `free --all`;
                // `free <serial>` keeps its owner-scoped DELETE. Neither touches a foreign lease.
                if (target == "--all" || target == null) {
                    val owned = Json.parseToJsonElement(get("/api/status")).jsonObject["devices"]!!.jsonArray
                        .filter { (it.jsonObject["lease"] as? JsonObject)?.get("owner")?.jsonPrimitive?.content == owner }
                        .map { it.jsonObject["serial"]!!.jsonPrimitive.content }
                    if (owned.isEmpty()) println("no leases owned by $owner")
                    else {
                        // The release's own endpoint and body, so it gets the release's bound.
                        owned.forEach {
                            send("DELETE", "/api/leases/$it", Json.encodeToString(FreeRequest(owner = owner)),
                                timeoutSeconds = EXIT_PATH_TIMEOUT_SECONDS, passForbiddenBody = true)
                        }
                        println("freed: ${owned.joinToString(", ")}")
                    }
                } else {
                    send("DELETE", "/api/leases/$target", Json.encodeToString(FreeRequest(owner = owner)),
                        timeoutSeconds = EXIT_PATH_TIMEOUT_SECONDS, passForbiddenBody = true)
                    println("freed $target")
                }
            }
            "renew" -> {
                val serial = args.getOrNull(1) ?: usage(2)
                send("POST", "/api/leases/$serial/renew",
                    Json.encodeToString(RenewRequest(owner = owner, ttlSeconds = leaseTtlSeconds())),
                    timeoutSeconds = EXIT_PATH_TIMEOUT_SECONDS)
                println("renewed $serial")
            }
            "lease" -> {
                val (sel, rest0) = parseSelector(args.drop(1).toTypedArray())
                val leaseArgs = parseLeaseArgs(rest0) ?: usage(2)
                val cmd = leaseArgs.cmd
                if (cmd.isEmpty()) usage(2)
                val isGradle = cmd.firstOrNull()?.let { File(it).name } in setOf("gradle", "gradlew")
                val requested = leaseArgs.timeoutSeconds
                // The daemon caps a ticket at MAX_WAIT_S; say so instead of letting "601" read as honest.
                if (requested != null && requested > MAX_WAIT_S)
                    System.err.println("corral: --timeout $requested clamped to ${MAX_WAIT_S}s (max $MAX_WAIT_S)")
                val queueSeconds = requested?.takeIf { it > 0 }?.coerceAtMost(MAX_WAIT_S)
                // A child-holding lease uses the shorter renewable TTL on a device host (see
                // holdingTtlSeconds); `claim`/`wait` without a child keep the configured TTL. The
                // clamp is announced once, so a longer CORRAL_LEASE_TTL_SECONDS is not silently cut —
                // but only after the gate decision, so a refusal stays the final, clean line.
                val configuredTtl = leaseTtlSeconds()
                val holdTtl = holdingTtlSeconds(configuredTtl, deviceHost)
                val ttlNotice = holdingTtlNotice(configuredTtl, holdTtl,
                    holdingHeartbeatMillis(holdTtl, deviceHost))
                val adbServer = adbDecision()
                if (adbServer is AdbServerDecision.Refuse) {
                    System.err.println(adbServer.message)
                    exitProcess(1)
                }
                ttlNotice?.let(::warnLeaseTtl)
                when {
                    leaseArgs.all -> {
                        val claimed = mutableListOf<String>()
                        while (true) {
                            val s = claimFree(owner, pid, selector = sel, ttlSeconds = holdTtl) ?: break
                            claimed += s
                        }
                        if (claimed.isEmpty()) { System.err.println("corral: no free device"); exitProcess(1) }
                        val gradleFlag = if (isGradle) listOf("-PcorralOwner=$owner") else emptyList()
                        val argv = cmd + gradleFlag
                        var resolved: Boolean? = null
                        val launchArgv = commandArgv(argv, onResolved = { resolved = it })
                        val pids = AtomicReference(listOf(pid))
                        val rc = runLeased(argv, resolved, {
                            ProcessBuilder(launchArgv).apply {
                                environment()["CORRAL_OWNER"] = owner
                                applyTo(environment(), adbServer)
                            }.withAdbOnPath()
                        }, onStart = { child ->
                            pids.set(listOf(pid, child.pid()))
                            claimed.forEach { renewLease(it, pids.get(), holdTtl) }
                        }, heartbeat = LeaseHeartbeat(holdTtl,
                            intervalMillis = holdingHeartbeatMillis(holdTtl, deviceHost)) {
                            claimed.forEach { renewLease(it, pids.get(), holdTtl) }
                        }) {
                            claimed.forEach { release(it) }
                        }
                        exitProcess(rc)
                    }
                    // Row 35: wait in the FIFO queue, then run HOLDING the served device. The lease is
                    // accepted under this CLI's live pid and released only when the command exits, so
                    // the next ticket cannot take it while the command runs (the `wait` inversion).
                    queueSeconds != null -> {
                        val serial = awaitServed(sel, queueSeconds, pid, releaseOnExit = false,
                            ttlSeconds = holdTtl)
                        exitProcess(runHolding(serial, cmd, adbServer, ttlSeconds = holdTtl))
                    }
                    else -> {
                        val r = trySend("POST", "/api/leases",
                            Json.encodeToString(ClaimRequest(selector = sel, owner = owner, pid = pid,
                                ttlSeconds = holdTtl, hostId = HostIdentity.id)))
                        if (r.statusCode() != 200) {
                            daemonAuthMessage(r.statusCode(), r.body(), passForbiddenBody = true)?.let {
                                System.err.println(it); exitProcess(1)
                            }
                            System.err.println(claimFailureLine(sel, r.statusCode(), r.body()))
                            exitProcess(1)
                        }
                        val serial = Json.parseToJsonElement(r.body()).jsonObject["serial"]!!.jsonPrimitive.content
                        exitProcess(runHolding(serial, cmd, adbServer, ttlSeconds = holdTtl))
                    }
                }
            }
            "wait" -> {
                val (sel, rest) = parseSelector(args.drop(1).toTypedArray())
                val i = rest.indexOf("--timeout")
                val requested = if (i >= 0) rest.getOrNull(i + 1)?.toLongOrNull() ?: usage(2) else 600L
                // Same input handling as `lease`: a negative value is a usage error, and the daemon's
                // MAX_WAIT_S cap is stated at the moment it bites instead of silently shortening the wait.
                if (requested < 0) usage(2)
                val waitSeconds = if (requested > MAX_WAIT_S) {
                    System.err.println("corral: --timeout $requested clamped to ${MAX_WAIT_S}s (max $MAX_WAIT_S)")
                    MAX_WAIT_S
                } else requested
                if (waitSeconds == 0L) { println(claimOne(sel, holderPid())); return }
                // A served lease outlives this process only as long as the process does: hand it back on
                // exit (normal or signal-driven; a SIGKILL leaves the TTL/pid-prune machinery in charge).
                // Use `lease --timeout` when the device must stay held to run a command.
                println(awaitServed(sel, waitSeconds, holderPid(), releaseOnExit = true))
            }
            "gate" -> {
                if (rules.readonly.isEmpty() || rules.valueFlags.isEmpty()) {
                    System.err.println("corral: gate rules missing or incomplete at ${RulesFile.defaultPath()} - failing closed. Re-run install.sh or start the daemon to self-heal.")
                    exitProcess(1)
                }
                val adbServer = adbDecision()
                if (adbServer is AdbServerDecision.Refuse) {
                    System.err.println(adbServer.message)
                    exitProcess(1)
                }
                var gateOwner = owner
                var rest = args.drop(1)
                if (rest.firstOrNull() == "--owner") { gateOwner = rest.getOrNull(1) ?: usage(2); rest = rest.drop(2) }
                if (rest.firstOrNull() == "--") rest = rest.drop(1)
                when (val d = Gate.classify(rest, System.getenv("ANDROID_SERIAL"), rules)) {
                    is GateDecision.Pass -> {}
                    is GateDecision.Deny -> { System.err.println(denyText(null, d.reason)); exitProcess(1) }
                    is GateDecision.Check -> {
                        val obj = Json.parseToJsonElement(get(
                            "/api/check?serial=${URLEncoder.encode(d.serial, StandardCharsets.UTF_8)}&owner=${URLEncoder.encode(gateOwner, StandardCharsets.UTF_8)}")).jsonObject
                        val allowed = (obj["allowed"] as? JsonPrimitive)?.contentOrNull == "true"
                        if (!allowed) {
                            val reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull ?: "unexpected check response"
                            System.err.println(denyText(d.serial, reason)); exitProcess(1)
                        }
                    }
                }
                execRealAdb(rest, adbServer)
            }
            "queue" -> { labelIfDemo(); println(get("/api/queue")) }
            "avd" -> {
                labelIfDemo()
                when (args.getOrNull(1) ?: "list") {
                    "list" -> {
                        val avds = Json.parseToJsonElement(get("/api/emulators")).jsonArray
                        if (avds.isEmpty()) println("no AVDs")
                        else avds.forEach { o ->
                            val obj = o.jsonObject
                            val name = obj["avd"]!!.jsonPrimitive.content
                            val serials = obj["runningSerials"]!!.jsonArray.map { it.jsonPrimitive.content }
                            println((listOf(name) + serials).joinToString(" "))
                        }
                    }
                    "start" -> {
                        val avd = args.getOrNull(2) ?: usage(2)
                        // An AVD takes minutes to boot: the emulator bound is generous on purpose.
                        println(send("POST", "/api/emulators/${pathSegment(avd)}/start", "{}",
                            timeoutSeconds = EMULATOR_CALL_TIMEOUT_SECONDS))
                    }
                    "stop" -> {
                        val avd = args.getOrNull(2) ?: usage(2)
                        val force = args.drop(3).any { it == "--force" }
                        println(send("POST", "/api/emulators/${pathSegment(avd)}/stop",
                            Json.encodeToString(StopBody(force)), timeoutSeconds = EMULATOR_CALL_TIMEOUT_SECONDS))
                    }
                    else -> usage(2)
                }
            }
            "access" -> {
                if (args.getOrNull(1) != "token") usage(2)
                val op = args.getOrNull(2) ?: usage(2)
                val role = accessRole(args.drop(3)) ?: usage(2)
                val path = AccessFile.defaultPath()
                val value = when (op) {
                    "mint" -> mintAccess(path, role)
                    "rotate" -> rotateAccess(path, role)
                    else -> usage(2)
                }
                println(value)
            }
            "machines" -> exitProcess(machinesCommand(args.drop(1)))
            "enroll" -> exitProcess(enrollCommand(args.drop(1)))
            "install" -> exitProcess(runInstallCommand(args.drop(1)))
            "help" -> usage(0)
            else -> usage(2)
        }
    }

    /** Pulls --serial/--model/--os/--type/--avd out of args; returns (selector, remaining positional args). */
    private fun parseSelector(args: Array<String>): Pair<Selector, List<String>> {
        var sel = Selector(); val rest = mutableListOf<String>(); var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--serial" -> sel = sel.copy(serial = args.getOrNull(++i) ?: usage(2))
                "--model" -> sel = sel.copy(model = args.getOrNull(++i) ?: usage(2))
                "--os" -> sel = sel.copy(minOs = args.getOrNull(++i) ?: usage(2))
                "--type" -> sel = sel.copy(transport = args.getOrNull(++i) ?: usage(2))
                "--avd" -> sel = sel.copy(avd = args.getOrNull(++i) ?: usage(2))
                "--" -> { rest.addAll(args.drop(i)); i = args.size }
                else -> rest += args[i]
            }
            i++
        }
        return sel to rest
    }

    private fun usage(code: Int): Nothing {
        println("usage: corral devices|status|queue|owner|doctor|check [--owner <o>] [<serial>...]" +
            "|update [--apply] [--repo owner/name]" +
            "|claim [--all|<serial>] [selector]|free [--all|<serial>]|renew <serial>" +
            "|wait [--timeout S (max 600)] [selector]|lease [--all | --timeout S (max 600)] [selector] -- <cmd>" +
            "|gate [--owner o] -- <adb args>" +
            "|screenshot <serial> [--out F]|events" +
            "|avd [list|start A|stop A [--force]]" +
            "|access token mint|rotate [--role monitor|rule]" +
            "|$MACHINES_USAGE" +
            "|$ENROLL_USAGE" +
            "|install [--home DIR] (interactive: profile agent|monitor|both)" +
            "|demo [--port P] [--speed X] [--loop] [--no-script] [--keep] [--plain] [--home DIR] | --clean" +
            "\n  selector: --serial S --model M --os V(min) --type usb|wifi|emulator --avd A" +
            "\n  note: a device host's `lease` child holds a ${REMOTE_HOLDING_TTL_SECONDS}s TTL renewed" +
            " every ${REMOTE_HOLDING_HEARTBEAT_MILLIS / 1000}s; a SIGKILLed remote CLI lets it run to that TTL." +
            " A host install keeps CORRAL_LEASE_TTL_SECONDS (default 1800s).")
        exitProcess(code)
    }
}
