package dev.corral.ui.data

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * Client-link diagnosis for a console on an agent machine. The socket decision itself is never
 * re-made here: [CliDoctorClientLinkSource] runs the installed `corral doctor`, whose adb rule is
 * the same `decide()` the gate uses, and every line it prints is kept verbatim. Only the record
 * fact (row 102's parser), the daemon-link classification (row 103's bounded probe) and the
 * version hint (the shipped function) are added on this side.
 */

/** One fact in the order the link actually depends on. */
enum class ClientLinkKey {
    RECORD,
    SOCKET_SOURCE,
    SOCKET_REACH,
    ADB_VERSION,
    VERSION,
    DAEMON,
    LINK,
    HINT,
    NOTE,
}

enum class ClientLinkStatus { OK, FAIL, SKIP, WARN, INFO }

/**
 * Console-authored copy. It is kept as a key (not a literal) so both string bundles are used at
 * render time; [ClientLinkLine.detail] stays reserved for shipped doctor text.
 */
enum class ClientLinkCopy {
    RECORD_PARSED,
    RECORD_UNPARSED,
    DAEMON_REACHABLE,
    DAEMON_REACHABLE_NO_VERSION,
    DAEMON_HOST_GUARD,
    DAEMON_SCREENSHOT_POLICY,
    DAEMON_TIMEOUT,
    DAEMON_UNREACHABLE,
    UNAVAILABLE,
    HINT_SOCKET_REACH,
    HINT_NO_SOCKET,
    HINT_RECORD,
    HINT_HOST_GUARD,
    HINT_UNREACHABLE,
    HINT_UNAVAILABLE,
}

/**
 * One Doctor line. [detail] is shipped `corral doctor` / probe text, verbatim. A line authored by
 * the console carries [copy] instead and leaves [detail] blank, so no host or socket target can
 * leak into new copy.
 */
data class ClientLinkLine(
    val key: ClientLinkKey,
    val status: ClientLinkStatus,
    val detail: String = "",
    val copy: ClientLinkCopy? = null,
    val copyArg: String = "",
)

data class ClientLinkSnapshot(
    /** False when `corral doctor` itself could not run; its lines then never guess a socket. */
    val available: Boolean,
    val lines: List<ClientLinkLine>,
)

/** The Doctor rail badge also lights for a client-link failure. */
fun clientLinkFailed(snapshot: ClientLinkSnapshot?): Boolean =
    snapshot?.lines?.any { it.status == ClientLinkStatus.FAIL } == true

/** One source of the shipped doctor's stdout; tests replace the process with a canned result. */
fun interface ClientLinkSource {
    suspend fun read(): Result<String>
}

/** How long the console waits for one `corral doctor` run before calling it unavailable. */
internal const val CLI_DOCTOR_TIMEOUT_MS = 30_000L

/**
 * Runs the installed CLI exactly as `scripts/corral` does: the same jar (`CORRAL_JAR` overrides
 * the install path) and the same `dev.corral.CorralCli doctor` entry point. The runner is injected
 * so tests never spawn a process.
 */
class CliDoctorClientLinkSource(
    private val command: () -> List<String>? = { installedDoctorCommand() },
    private val runner: (List<String>?) -> Result<String> = { runInstalledDoctor(it) },
) : ClientLinkSource {
    override suspend fun read(): Result<String> = withContext(Dispatchers.IO) { runner(command()) }
}

/** The installed CLI jar, or null when this machine has no client install to run. */
internal fun installedDoctorCommand(
    env: Map<String, String> = System.getenv(),
    home: String = System.getProperty("user.home"),
    javaHome: String = System.getProperty("java.home"),
    windows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
): List<String>? {
    val jar = env["CORRAL_JAR"]?.takeIf { it.isNotBlank() }
        ?: Path.of(home, ".corral", "corral-daemon-all.jar").toString()
    if (!runCatching { Files.isRegularFile(Path.of(jar)) }.getOrDefault(false)) return null
    val java = Path.of(javaHome, "bin", if (windows) "java.exe" else "java").toString()
    return listOf(java, "-cp", jar, "dev.corral.CorralCli", "doctor")
}

/** Bounded, read-only: a non-zero exit still carries doctor's printed findings (it exits 1 on FAIL). */
internal fun runInstalledDoctor(
    command: List<String>?,
    timeoutMs: Long = CLI_DOCTOR_TIMEOUT_MS,
): Result<String> {
    if (command == null) return Result.failure(IllegalStateException("corral doctor is not installed"))
    return runCatching {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            error("corral doctor did not finish")
        }
        val text = process.inputStream.bufferedReader().use { it.readText() }
        if (text.isBlank() && process.exitValue() != 0) error("corral doctor exited ${process.exitValue()}")
        text
    }
}

/**
 * Builds the snapshot from the three independent facts. [daemon] is row 103's bounded probe; when
 * it ran it owns the single DAEMON line (fresher and version-bearing), otherwise the shipped
 * doctor line is shown. Unknown doctor lines are preserved as notes, never dropped.
 */
fun clientLinkLines(
    record: RecordFact,
    doctor: Result<String>,
    daemon: ProbeOutcome?,
    versionHint: String?,
): ClientLinkSnapshot {
    val lines = mutableListOf<ClientLinkLine>()

    when (record) {
        is RecordFact.Usable -> lines += authored(ClientLinkKey.RECORD, ClientLinkStatus.INFO, ClientLinkCopy.RECORD_PARSED)
        RecordFact.Unusable -> {
            lines += authored(ClientLinkKey.RECORD, ClientLinkStatus.WARN, ClientLinkCopy.RECORD_UNPARSED)
            lines += hint(ClientLinkCopy.HINT_RECORD)
        }
        RecordFact.Absent -> Unit
    }

    val ran = doctor.isSuccess && doctor.getOrNull()?.isNotBlank() == true
    if (!ran) {
        lines += authored(ClientLinkKey.LINK, ClientLinkStatus.INFO, ClientLinkCopy.UNAVAILABLE)
        lines += hint(ClientLinkCopy.HINT_UNAVAILABLE)
    }

    val printed = if (ran) doctorLines(doctor.getOrThrow()) else emptyList()
    val socket = printed.filter { it.key == ClientLinkKey.SOCKET_SOURCE || it.key == ClientLinkKey.SOCKET_REACH }
    val adbVersion = printed.filter { it.key == ClientLinkKey.ADB_VERSION }
    val doctorDaemon = printed.filter { it.key == ClientLinkKey.DAEMON }
    val notes = printed.filter { it.key == ClientLinkKey.NOTE }

    socket.forEach { line ->
        lines += line
        when {
            line.key == ClientLinkKey.SOCKET_SOURCE && line.status == ClientLinkStatus.FAIL ->
                lines += hint(ClientLinkCopy.HINT_NO_SOCKET)
            line.key == ClientLinkKey.SOCKET_REACH && line.status == ClientLinkStatus.FAIL ->
                lines += hint(ClientLinkCopy.HINT_SOCKET_REACH)
        }
    }
    lines += adbVersion

    val daemonLine = daemonLine(daemon) ?: doctorDaemon.lastOrNull()
    if (daemonLine != null) {
        lines += daemonLine
        if (daemonLine.status == ClientLinkStatus.FAIL) {
            when (daemonLine.copy) {
                ClientLinkCopy.DAEMON_HOST_GUARD -> lines += hint(ClientLinkCopy.HINT_HOST_GUARD)
                ClientLinkCopy.DAEMON_SCREENSHOT_POLICY -> Unit
                else -> lines += hint(ClientLinkCopy.HINT_UNREACHABLE)
            }
        }
    }

    if (versionHint != null) {
        lines += ClientLinkLine(ClientLinkKey.VERSION, ClientLinkStatus.WARN, detail = versionHint)
    }

    lines += notes

    return ClientLinkSnapshot(available = ran, lines = lines)
}

/** Maps one doctor line by its shipped prefix; every unrecognised line survives as a note. */
internal fun doctorLines(text: String): List<ClientLinkLine> =
    text.lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map(::doctorLine)
        .toList()

private fun doctorLine(line: String): ClientLinkLine = when {
    line.startsWith("daemon:") -> ClientLinkLine(ClientLinkKey.DAEMON, statusOf(line), detail = line)
    line.startsWith("adb server:") -> adbServerLine(line)
    else -> ClientLinkLine(ClientLinkKey.NOTE, ClientLinkStatus.INFO, detail = line)
}

private fun adbServerLine(line: String): ClientLinkLine = when {
    line.startsWith("adb server: warning") && line.contains("not a tcp:") ->
        ClientLinkLine(ClientLinkKey.SOCKET_SOURCE, ClientLinkStatus.WARN, detail = line)
    line.startsWith("adb server: warning") && line.contains("server version") ->
        ClientLinkLine(ClientLinkKey.ADB_VERSION, ClientLinkStatus.WARN, detail = line)
    line.startsWith("adb server: derived") ->
        ClientLinkLine(ClientLinkKey.SOCKET_SOURCE, ClientLinkStatus.OK, detail = line)
    line.startsWith("adb server: ok") || line.startsWith("adb server: FAIL - unreachable") ->
        ClientLinkLine(ClientLinkKey.SOCKET_REACH, statusOf(line), detail = line)
    else -> ClientLinkLine(ClientLinkKey.SOCKET_SOURCE, statusOf(line), detail = line)
}

private fun statusOf(line: String): ClientLinkStatus = when {
    line.contains(": FAIL") -> ClientLinkStatus.FAIL
    line.contains(": warning") -> ClientLinkStatus.WARN
    line.contains(": ok") -> ClientLinkStatus.OK
    line.contains(": skipped") -> ClientLinkStatus.SKIP
    else -> ClientLinkStatus.INFO
}

private fun daemonLine(outcome: ProbeOutcome?): ClientLinkLine? = when (outcome) {
    is ProbeOutcome.DaemonOk ->
        if (outcome.version.isBlank()) {
            authored(ClientLinkKey.DAEMON, ClientLinkStatus.OK, ClientLinkCopy.DAEMON_REACHABLE_NO_VERSION)
        } else {
            authored(
                ClientLinkKey.DAEMON, ClientLinkStatus.OK, ClientLinkCopy.DAEMON_REACHABLE,
                arg = outcome.version,
            )
        }
    is ProbeOutcome.DaemonFailed -> authored(
        ClientLinkKey.DAEMON,
        ClientLinkStatus.FAIL,
        when {
            outcome.hostGuard -> ClientLinkCopy.DAEMON_HOST_GUARD
            outcome.screenshotPolicy -> ClientLinkCopy.DAEMON_SCREENSHOT_POLICY
            outcome.timeout -> ClientLinkCopy.DAEMON_TIMEOUT
            else -> ClientLinkCopy.DAEMON_UNREACHABLE
        },
    )
    else -> null
}

private fun authored(key: ClientLinkKey, status: ClientLinkStatus, copy: ClientLinkCopy, arg: String = "") =
    ClientLinkLine(key, status, copy = copy, copyArg = arg)

private fun hint(copy: ClientLinkCopy) = ClientLinkLine(ClientLinkKey.HINT, ClientLinkStatus.INFO, copy = copy)
