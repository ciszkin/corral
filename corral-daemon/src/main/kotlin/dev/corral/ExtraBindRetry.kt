package dev.corral

import java.net.BindException
import java.nio.channels.UnresolvedAddressException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Retry loop for the extra non-loopback TCP listener. The loopback listener is already serving
 * immediately; this attempts the extra bind now and every [intervalMs] indefinitely, logging one
 * ASCII line per failure (never a stack trace) and one line when it starts serving.
 * Both a raw [BindException]/[UnresolvedAddressException] and Ktor's wrapped
 * JobCancellationException are treated as "not available yet".
 */
internal class ExtraBindRetry(
    private val host: String,
    private val port: Int,
    private val start: suspend () -> Unit,
    private val intervalMs: Long = 30_000L,
    private val log: (String) -> Unit = { System.err.println(it) },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun run() {
        val safeHost = asciiPreview(host)
        while (true) {
            val failure = try {
                start()
                null
            } catch (e: CancellationException) {
                // Ktor reports a failed connector start as JobCancellationException. Only our own
                // coroutine being cancelled is a real cancellation; otherwise it is a bind failure.
                if (!currentCoroutineContext().isActive) throw e
                e
            } catch (e: Throwable) {
                e
            }
            if (failure == null) {
                log("corral: CORRAL_BIND $safeHost is now serving on port $port")
                return
            }
            log("corral: CORRAL_BIND $safeHost not available yet (${bindFailureReason(failure)}) - retrying; loopback stays up")
            pause(intervalMs)
        }
    }
}

/** Root cause's message (or a short reason for the two expected bind failures), ASCII-sanitized. */
internal fun bindFailureReason(error: Throwable): String {
    var root = error
    val seen = HashSet<Throwable>()
    while (root.cause != null && root.cause !== root && seen.add(root)) root = root.cause!!
    val detail = root.message?.takeIf { it.isNotBlank() } ?: when (root) {
        is UnresolvedAddressException -> "address not resolved"
        is BindException -> "cannot assign requested address"
        else -> root.javaClass.simpleName.ifBlank { "bind failed" }
    }
    return asciiPreview(detail)
}
