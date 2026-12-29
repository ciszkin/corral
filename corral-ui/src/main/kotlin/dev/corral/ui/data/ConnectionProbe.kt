package dev.corral.ui.data

import dev.corral.ui.CorralApi
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Both checks are capped at one second each; a slow peer reports a failure instead of hanging. */
const val PROBE_TIMEOUT_MS = 1_000L

/** The daemon's Host-guard refusal body (`Api.kt`); another 403 is not this guard. */
internal const val HOST_GUARD_BODY = "corral: local only"

/** One probe's verdict. Daemon and socket verdicts are separate types so the UI never merges them. */
sealed interface ProbeOutcome {
    data class DaemonOk(val version: String) : ProbeOutcome
    data class DaemonFailed(
        val reason: String,
        /** The 403 body was exactly the daemon's Host guard, not merely any refusal. */
        val hostGuard: Boolean = false,
        /** The bounded wait expired before the daemon answered at all. */
        val timeout: Boolean = false,
        /** A non-guard 403 whose body is the daemon's screenshot-policy denial. */
        val screenshotPolicy: Boolean = false,
    ) : ProbeOutcome
    data class SocketOk(val target: String) : ProbeOutcome
    data class SocketFailed(val target: String, val reason: String) : ProbeOutcome
}

/** The last test's verdicts, plus whether a test is running so both rows can say `Checking…`. */
data class ProbeState(
    val daemon: ProbeOutcome? = null,
    val socket: ProbeOutcome? = null,
    val testing: Boolean = false,
)

/**
 * Parses the gates' socket spelling: `tcp:host:port` or `tcp:[ipv6]:port`. A URL (`tcp://…`), a
 * bare `host:port`, a missing/empty host and an out-of-range port are all null — the editor refuses
 * them rather than writing a socket the wrapper would misread.
 */
internal fun parseSocketTarget(socket: String): Pair<String, Int>? {
    val raw = socket.trim()
    if (!raw.startsWith("tcp:")) return null
    val rest = raw.removePrefix("tcp:")
    if (rest.startsWith("//")) return null
    if (rest.startsWith("[")) {
        val close = rest.indexOf(']')
        if (close <= 1) return null
        val host = rest.substring(1, close)
        val tail = rest.substring(close + 1)
        if (!tail.startsWith(':')) return null
        val port = tail.substring(1).toIntOrNull() ?: return null
        return if (port.isTcpPort()) host to port else null
    }
    val colon = rest.lastIndexOf(':')
    if (colon <= 0 || colon == rest.lastIndex) return null
    val host = rest.substring(0, colon)
    if (host.contains(':')) return null
    val port = rest.substring(colon + 1).toIntOrNull() ?: return null
    return if (port.isTcpPort()) host to port else null
}

private fun Int.isTcpPort(): Boolean = this in 1..65535

/**
 * Bounded `/api/status` check. A 403 is the daemon's host guard refusing a direct remote URL — an
 * expected condition with a tunnel recipe, not a network failure — so it gets its own reason.
 */
suspend fun probeDaemon(api: CorralApi, timeoutMs: Long = PROBE_TIMEOUT_MS): ProbeOutcome {
    val result = withTimeoutOrNull(timeoutMs) {
        try {
            Result.success(api.status())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    } ?: return ProbeOutcome.DaemonFailed("no answer within ${timeoutMs} ms", timeout = true)
    val loaded = result.getOrNull()
    if (loaded != null) return ProbeOutcome.DaemonOk(loaded.version)
    val error = result.exceptionOrNull() ?: return ProbeOutcome.DaemonFailed(reason = "probe failed")
    val forbidden = error.forbiddenBody()
    return ProbeOutcome.DaemonFailed(
        reason = daemonFailureReason(error),
        hostGuard = forbidden?.hostGuard == true,
        screenshotPolicy = forbidden?.screenshotPolicy == true,
    )
}

private data class ForbiddenBody(val hostGuard: Boolean, val screenshotPolicy: Boolean)

/**
 * The exact shipped Host-guard text, read once; a screenshot-policy 403 must not match it and is
 * classified separately so the Doctor row can name the grant instead of calling the daemon silent.
 */
private suspend fun Throwable.forbiddenBody(): ForbiddenBody? {
    if (this !is ClientRequestException) return null
    if (response.status != HttpStatusCode.Forbidden) return null
    val body = try {
        response.bodyAsText().trim()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ""
    }
    val hostGuard = body == HOST_GUARD_BODY
    val policy = !hostGuard && (
        body.lowercase().contains("screenshot") ||
            body.contains("CORRAL_SCREENSHOT_OBSERVERS") ||
            body.contains("CORRAL_MONITOR_SCREENSHOTS")
        )
    return ForbiddenBody(hostGuard = hostGuard, screenshotPolicy = policy)
}

internal fun daemonFailureReason(error: Throwable): String = when {
    error is ClientRequestException && error.response.status == HttpStatusCode.Forbidden ->
        "HTTP 403 — the daemon refused the request"
    error is ClientRequestException -> "HTTP ${error.response.status.value}"
    else -> error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
}

/**
 * Bounded TCP check for the adb server socket. The connect runs on [Dispatchers.IO]; the injected
 * [connect] keeps the offline tests free of a real socket.
 */
suspend fun probeSocket(
    socket: String,
    timeoutMs: Int = PROBE_TIMEOUT_MS.toInt(),
    connect: (String, Int, Int) -> Boolean = ::tcpConnect,
): ProbeOutcome {
    val target = socket.trim()
    val parsed = parseSocketTarget(target)
        ?: return ProbeOutcome.SocketFailed(target, "invalid adb socket. Use tcp:<host>:<port>")
    val (host, port) = parsed
    val reachable = withContext(Dispatchers.IO) { connect(host, port, timeoutMs) }
    return if (reachable) {
        ProbeOutcome.SocketOk(target)
    } else {
        ProbeOutcome.SocketFailed(target, "could not connect within ${timeoutMs} ms")
    }
}

internal fun tcpConnect(host: String, port: Int, timeoutMs: Int): Boolean = runCatching {
    Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
    true
}.getOrDefault(false)
