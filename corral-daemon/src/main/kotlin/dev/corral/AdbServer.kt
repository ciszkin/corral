package dev.corral

import java.net.URI

/** The adb server port the derivation pins: the one `scripts/adb-wrapper` has always used. */
private const val ADB_SERVER_PORT = 5037

/**
 * What the CLI should do with `ADB_SERVER_SOCKET` before execing adb or a leased child. The
 * contract mirrors `scripts/adb-wrapper` exactly, because both readers reach the same daemon:
 *
 * - [Passthrough] — leave the environment alone: a loopback daemon (today's local install), or a
 *   remote one whose socket is already exactly `tcp:<host>:5037`.
 * - [Derive] — a remote daemon and no socket: the caller's adb must act on the host's devices, so
 *   set `ADB_SERVER_SOCKET` to the derived target.
 * - [Use] — a device-host record with a loopback URL (the tunnel case) and an explicit socket:
 *   the child must carry that socket verbatim, because loopback on a device host no longer means
 *   "the local server is right".
 * - [Refuse] — a socket that points anywhere else, or a device-host record whose loopback URL has
 *   no socket anywhere: fail closed rather than silently drive a stale local server.
 */
sealed interface AdbServerDecision {
    data object Passthrough : AdbServerDecision
    data class Derive(val target: String) : AdbServerDecision
    data class Use(val socket: String) : AdbServerDecision
    data class Refuse(val message: String) : AdbServerDecision
}

/**
 * The pinned refusal line. Same sentence as the wrapper's message, but with ASCII ` - ` instead of
 * an em dash so the CLI prints it under LANG=C, plus the bracketed `tcp:<hint>:5037` suggestion.
 * [socket] is null-safe because an unparseable URL can be refused before any socket exists; [host]
 * and [socketHint] are then empty, rendering the degenerate `tcp::5037` hint rather than hiding
 * the failure.
 */
internal fun adbSocketRefusal(socket: String?, host: String, socketHint: String): String =
    "corral: ADB_SERVER_SOCKET (${socket.orEmpty()}) does not point at the daemon host ($host) - " +
        "failing closed. Unset it or set it to tcp:$socketHint:$ADB_SERVER_PORT so adb acts on the host's devices."

/**
 * The one-line refusal for a device-host record whose daemon URL is loopback (the tunnel case) and
 * which names no adb socket. The tunnel's adb server is unknowable, and the local `:5037` is
 * exactly the wrong one; the wrapper prints the same message shape for the same record.
 */
internal fun clientSocketMissingMessage(corralUrl: String, recordPath: String? = null): String {
    val where = recordPath?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
    return "corral: this device host's record$where names a loopback CORRAL_URL ($corralUrl) but no " +
        "ADB_SERVER_SOCKET - the tunnel's adb server is unknown; add ADB_SERVER_SOCKET=tcp:<host>:<port> " +
        "to the record or export it, failing closed."
}

/**
 * The one-line refusal for an environment URL that differs from the record's. The record may well
 * name a loopback URL WITH a socket, so [clientSocketMissingMessage] would misdescribe it: what is
 * wrong is that the environment overrides the record, so the record's socket was written for
 * another address and is not used. Both fixes are named, as in the record-only sentence.
 */
internal fun envUrlMismatchMessage(envUrl: String, recordUrl: String): String =
    "corral: CORRAL_URL ($envUrl) differs from the record's ($recordUrl), so the record's " +
        "ADB_SERVER_SOCKET is not used - export ADB_SERVER_SOCKET matching the environment URL, " +
        "or unset CORRAL_URL to use the record, failing closed."

/**
 * Decide what a remote daemon means for adb. [corralUrl] must be a full URL (the CLI's resolved
 * `url`); [adbServerSocket] is the effective socket — the environment's value when set, else the
 * record's line — with unset and empty both meaning "not set", as the wrapper's `-z` test does.
 * [clientMode] is true when the URL came from the device-host record: only then does a loopback URL
 * still need an explicit socket (the tunnel case), and only then is a missing socket a refusal.
 * [recordUrl] is the record's own URL, when it has one: a differing [corralUrl] is an environment
 * override whose refusal says that, rather than claiming the record names a socketless URL. Pure:
 * no environment is read here, so both branches are unit-testable.
 *
 * The host is read with [urlHost] and the loopback test with [isLoopbackHost], the same pair the
 * wrapper's bash mirrors (case-insensitive DNS names, one trailing root dot, the IPv4-mapped hex
 * spellings). A null host has two causes, and only one of them is local: an HTTP(S) URL whose
 * authority is empty except for an optional port (`http://:8798`) is the CLI's spelling of the
 * wrapper's empty host, which the wrapper treats as loopback — see [isBareAuthorityUrl] — while
 * anything else (no scheme, not a URL at all) cannot be shown to be local and refuses.
 *
 * Remote + unset derives `tcp:<host>:5037`, bracketing an IPv6 host so the socket parse cannot split
 * on its colons. Remote + set passes through only for exactly `tcp:<host>:5037`: host compared
 * case-insensitively with any bracket pair stripped, port literally 5037. A different host, a wrong
 * port or a non-`tcp:` scheme refuses — stricter than the older plan, matching the hardened wrapper.
 */
internal fun decide(
    corralUrl: String,
    adbServerSocket: String?,
    clientMode: Boolean = false,
    recordPath: String? = null,
    recordUrl: String? = null,
): AdbServerDecision {
    // A blank value counts as unset, the same rule CORRAL_URL uses (`isNotBlank`); the wrapper
    // collapses whitespace-only sockets the same way, so `ADB_SERVER_SOCKET="   "` means "no socket"
    // to both readers and the remote branch derives exactly as it does for an unset value.
    val socket = adbServerSocket?.takeIf { it.isNotBlank() }
    val rawHost = urlHost(corralUrl)
    if (rawHost == null) {
        return if (isBareAuthorityUrl(corralUrl))
            loopbackDecision(corralUrl, socket, clientMode, recordPath, recordUrl)
        else AdbServerDecision.Refuse(adbSocketRefusal(socket, "", ""))
    }
    if (isLoopbackHost(rawHost)) return loopbackDecision(corralUrl, socket, clientMode, recordPath, recordUrl)
    val host = rawHost.removeSurrounding("[", "]")
    val hint = if (':' in host) "[$host]" else host
    if (socket == null) return AdbServerDecision.Derive("tcp:$hint:$ADB_SERVER_PORT")

    var socketHost = ""
    var socketPort = ""
    if (socket.startsWith("tcp:")) {
        val rest = socket.removePrefix("tcp:")
        socketPort = rest.substringAfterLast(':')
        socketHost = rest.substringBeforeLast(':')
        if (socketHost.startsWith("[") && socketHost.endsWith("]"))
            socketHost = socketHost.removeSurrounding("[", "]")
    }
    val matches = socket.startsWith("tcp:") && socketPort == "$ADB_SERVER_PORT" &&
        socketHost.equals(host, ignoreCase = true)
    return if (matches) AdbServerDecision.Passthrough
    else AdbServerDecision.Refuse(adbSocketRefusal(socket, host, hint))
}

/**
 * A loopback URL is the local server on a host install (unchanged), but on a device host it is a
 * tunnel to the daemon host and the local server is exactly the wrong one: use the explicit socket,
 * or refuse when there is none.
 */
private fun loopbackDecision(
    corralUrl: String,
    socket: String?,
    clientMode: Boolean,
    recordPath: String?,
    recordUrl: String?,
): AdbServerDecision = when {
    !clientMode -> AdbServerDecision.Passthrough
    socket == null -> AdbServerDecision.Refuse(
        if (recordUrl != null && recordUrl != corralUrl) envUrlMismatchMessage(corralUrl, recordUrl)
        else clientSocketMissingMessage(corralUrl, recordPath))
    else -> AdbServerDecision.Use(socket)
}

/** An authority that names no host at all, only an optional port: `""`, `":"`, `":8798"`. */
private val BARE_AUTHORITY = Regex(":?\\d*")

/**
 * Whether [url] names a loopback endpoint with the same rules [decide] uses: a loopback host, or an
 * empty-host HTTP(S) URL, which the wrapper reads as the empty string and treats as local.
 */
internal fun isLoopbackCorralUrl(url: String): Boolean {
    val host = urlHost(url) ?: return isBareAuthorityUrl(url)
    return isLoopbackHost(host)
}

/**
 * Whether [url] is an absolute HTTP(S) URL whose authority carries no host, only an optional port
 * (`http://:8798`). [urlHost] reports such a URL as null, exactly as it reports garbage, but the
 * wrapper reads the host as the empty string and [isLoopbackHost] calls the empty host loopback —
 * so the CLI must pass it through too, or the two readers disagree for the same `CORRAL_URL`.
 *
 * Narrow on purpose: only a port-only authority qualifies. A host the URI parser rejects but a
 * browser would not (`http://my_host:8798`) still has a name and stays remote, matching the wrapper.
 */
private fun isBareAuthorityUrl(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.isOpaque) return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "http" && scheme != "https") return false
    return BARE_AUTHORITY.matches(uri.rawAuthority ?: return false)
}

/** Apply [decision] to a child's environment: [Derive] and [Use] name a socket to carry. */
internal fun applyTo(env: MutableMap<String, String>, decision: AdbServerDecision) {
    when (decision) {
        is AdbServerDecision.Derive -> env["ADB_SERVER_SOCKET"] = decision.target
        is AdbServerDecision.Use -> env["ADB_SERVER_SOCKET"] = decision.socket
        else -> Unit
    }
}
