package dev.corral

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** The address of a local daemon when nothing says otherwise. */
private const val DEFAULT_CORRAL_URL = "http://127.0.0.1:8798"

/** The key the environment and the record file share. */
private const val CORRAL_URL_KEY = "CORRAL_URL"

/** The record's adb-server key (a device host's tunnel/forward target). */
private const val ADB_SERVER_SOCKET_KEY = "ADB_SERVER_SOCKET"

/** Where the CLI's effective daemon URL came from. The source decides the adb-server rule. */
enum class CorralUrlSource { ENV, RECORD, DEFAULT }

/**
 * The resolved daemon address plus the record's socket line. [recordSocket] is non-null when the
 * URL came from the record, or when an environment URL names the SAME address the record does — the
 * headless tunnel case, where the caller exports the recorded URL but no socket. An environment URL
 * for a different address does not inherit the record's socket; [recordUrl] keeps the record's value
 * so the refusal can say the environment overrides it instead of misdescribing the record.
 * [clientMode] is true when a record file exists and the effective URL is a loopback endpoint or came
 * from the record: a loopback URL on a device host is a tunnel, never an invitation to drive this
 * machine's own adb server.
 */
data class CorralTarget(
    val url: String,
    val source: CorralUrlSource,
    val recordSocket: String?,
    val clientMode: Boolean = false,
    val recordUrl: String? = null,
)

/** Both lines a device-host record can carry. Null means the line is absent, blank or unusable. */
data class RecordConfig(val url: String?, val adbSocket: String?)

/**
 * Where this CLI should reach the daemon: a non-blank `CORRAL_URL` in the environment wins, then
 * the first usable `CORRAL_URL=` line of the install record, then the local default. The record file
 * is what a remote (device-host) install writes so a plain `corral` talks to the right machine
 * without the caller setting anything; the CLI reads it, while [DaemonConfig] writes its own
 * file-backed settings with the opposite precedence (file > env), so the two are deliberately
 * separate.
 *
 * A recorded or environment value may be a bare `host:port`; it gets `http://` the way the UI's
 * `httpBaseUrl` does. Both sources are held to the same usability rule, so an installer-written bare
 * value and a caller-exported one behave alike. An environment value that is still unusable after
 * scheme-defaulting is NOT silently replaced: [unusableEnvCorralUrl] names it so the CLI can refuse
 * with one line instead of a URI stack trace.
 *
 * The file read is best-effort: a missing, unreadable, blank-value or unusable record is the same
 * as no record at all, and nothing is logged — a bad record never fails a command.
 */
fun resolveCorralUrl(env: Map<String, String>, urlFile: Path?): String =
    resolveCorralTarget(env, urlFile).url

/**
 * The URL and its source, plus the record's `ADB_SERVER_SOCKET` line when the record supplied the
 * URL or the environment names that same URL. The precedence is unchanged (env > record > default);
 * the source and [CorralTarget.clientMode] tell the CLI and the wrapper whether a loopback URL is a
 * plain host install or a device host reaching the daemon through a tunnel — the one case where a
 * loopback URL still needs an explicit adb socket. An environment URL for a DIFFERENT loopback
 * address is a misconfiguration: the record's socket is not inherited, so the gate fails closed
 * with the same line the record-only case prints.
 */
fun resolveCorralTarget(env: Map<String, String>, urlFile: Path?): CorralTarget {
    val recordPresent = urlFile?.let { runCatching { Files.isRegularFile(it) }.getOrDefault(false) } ?: false
    val record = readRecordConfig(urlFile)
    env[CORRAL_URL_KEY]?.takeIf { it.isNotBlank() }?.let(::usableCorralUrl)?.let { envUrl ->
        val sameAsRecord = record.url == envUrl
        return CorralTarget(
            envUrl,
            CorralUrlSource.ENV,
            recordSocket = if (sameAsRecord) record.adbSocket else null,
            clientMode = recordPresent && isLoopbackCorralUrl(envUrl),
            recordUrl = record.url,
        )
    }
    record.url?.let {
        return CorralTarget(it, CorralUrlSource.RECORD, record.adbSocket,
            clientMode = true, recordUrl = it)
    }
    return CorralTarget(DEFAULT_CORRAL_URL, CorralUrlSource.DEFAULT, recordSocket = null)
}

/**
 * The non-blank environment value when it cannot address a daemon, or null when it is unset, blank
 * or usable. The CLI refuses before its first request so a garbage `CORRAL_URL` reads as one clear
 * sentence rather than a `URI.create` stack trace.
 */
fun unusableEnvCorralUrl(env: Map<String, String>): String? =
    env[CORRAL_URL_KEY]?.takeIf { it.isNotBlank() }?.takeIf { usableCorralUrl(it) == null }

/** The scheme-defaulted form when it is usable, or null. */
internal fun usableCorralUrl(value: String): String? =
    value.withDefaultScheme().takeIf { it.hasUsableAuthority() }

/** A bare `host:port` record would make every request URL unparseable — default the scheme. */
private fun String.withDefaultScheme(): String = if (contains("://")) this else "http://$this"

/**
 * The record's two lines. Each is the FIRST usable such line: the line is trimmed before matching
 * (an indented key is honoured), whole-line `#` comments are skipped, and a URL value is taken only
 * when it is non-blank, has a scheme after defaulting, and carries a host (see
 * [hasUsableAuthority]). A blank URL value, or one still unparseable after defaulting (a bare
 * `fd00::5:8798` would become `http://fd00::5:8798`), is skipped like a comment, so the next line —
 * or the local default — wins instead of a garbage host. The socket line only has to be non-blank;
 * the exact `tcp:host:port` shape is checked where it is used.
 */
fun readRecordConfig(urlFile: Path?): RecordConfig = urlFile?.let { path ->
    runCatching {
        var url: String? = null
        var socket: String? = null
        Files.readAllLines(path).forEach { line ->
            val trimmed = line.trim()
            if (url == null && trimmed.startsWith("$CORRAL_URL_KEY=")) {
                url = trimmed.substringAfter('=').trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let(::usableCorralUrl)
            } else if (socket == null && trimmed.startsWith("$ADB_SERVER_SOCKET_KEY=")) {
                socket = trimmed.substringAfter('=').trim().takeIf { it.isNotEmpty() }
            }
        }
        RecordConfig(url, socket)
    }.getOrDefault(RecordConfig(null, null))
} ?: RecordConfig(null, null)

/**
 * Whether this URL can address a daemon: a non-empty authority whose host is either a bracketed
 * IPv6 literal (`[::1]`, `[fd00::5]:8798`) or colon-free apart from an optional `:port`. Mirrored
 * by the adb wrapper's `record_usable`, so both readers accept — and skip — exactly the same lines.
 */
private fun String.hasUsableAuthority(): Boolean {
    val authority = substringAfter("://", "")
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .substringAfterLast('@')
    if (authority.isEmpty()) return false
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        return close > 1 && (authority.length == close + 1 || authority[close + 1] == ':')
    }
    return authority.substringBefore(':').isNotEmpty() &&
        authority.indexOf(':') == authority.lastIndexOf(':')
}

/** The host part of [url], or null when it is not a parseable absolute URL. */
fun urlHost(url: String): String? = runCatching { URI(url).host }.getOrNull()

/**
 * Whether [host] names this machine. The loopback set — matched case-insensitively, as DNS names
 * are — is an empty host (a `http://:8798` URL, which the adb wrapper also treats as local),
 * `localhost` with or without the root dot (`localhost.`), `0.0.0.0` (the wildcard bind a local
 * daemon may report), any `127.*` address, the IPv6 loopback in either the bare (`::1`) or the
 * URI-literal (`[::1]`) form, and its IPv4-mapped spellings (`::ffff:127.0.0.1`, mapped wildcard
 * `::ffff:0.0.0.0`, and the hex forms `::ffff:7f00:1` / `::ffff:0:0`). A null host — an unparseable
 * or hostless URL — is not loopback, because it cannot be shown to be local; anything else stays
 * remote and fail-closed, as the wrapper does.
 */
fun isLoopbackHost(host: String?): Boolean {
    val lower = host?.lowercase() ?: return false
    val h = lower.removeSuffix(".").removePrefix("[").removeSuffix("]")
    return h.isEmpty() || h == "localhost" || h == "0.0.0.0" || h == "::1" ||
        h.startsWith("127.") || h.startsWith("::ffff:127.") || h == "::ffff:0.0.0.0" ||
        h.startsWith("::ffff:7f") || h == "::ffff:0:0"
}
