package dev.corral

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

internal const val ENROLL_USAGE =
    "enroll [--url URL] [--name N] [--role monitor|rule] [--note T]"

internal data class EnrollOptions(val url: String?, val name: String?,
    val role: DaemonRole, val note: String)

internal data class EnrollHttpResponse(val status: Int, val body: String,
    val retryAfterSeconds: Long? = null)

internal interface EnrollHttp {
    fun request(method: String, url: String, body: String?): EnrollHttpResponse
}

/**
 * Bounded Java HTTP adapter for credential-free enrollment: never reads a token/access file,
 * never attaches Authorization (or any credential header), and never follows a redirect.
 */
internal class JavaEnrollHttp : EnrollHttp {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(DAEMON_CALL_TIMEOUT_SECONDS))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun request(method: String, url: String, body: String?): EnrollHttpResponse {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(DAEMON_CALL_TIMEOUT_SECONDS))
        if (body != null) builder.header("Content-Type", "application/json")
        val request = when {
            method == "GET" -> builder.GET().build()
            body != null -> builder.method(method, HttpRequest.BodyPublishers.ofString(body)).build()
            else -> builder.method(method, HttpRequest.BodyPublishers.noBody()).build()
        }
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        val retryAfter = response.headers().firstValue("Retry-After").orElse(null)?.trim()?.toLongOrNull()
        return EnrollHttpResponse(response.statusCode(), response.body(), retryAfter)
    }
}

private const val ENROLL_DEFAULT_URL = "http://127.0.0.1:8798"
private const val ENROLL_POLL_INTERVAL_MS = 2_000L

private fun enrollUsageError(): Int {
    System.err.println("corral: usage: corral $ENROLL_USAGE")
    return 2
}

private fun parseEnrollArgs(args: List<String>): EnrollOptions? {
    var url: String? = null
    var name: String? = null
    var role = DaemonRole.MONITOR
    var note = ""
    val seen = mutableSetOf<String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        val flag = when {
            a == "--url" || a.startsWith("--url=") -> "--url"
            a == "--name" || a.startsWith("--name=") -> "--name"
            a == "--role" || a.startsWith("--role=") -> "--role"
            a == "--note" || a.startsWith("--note=") -> "--note"
            else -> return null
        }
        if (!seen.add(flag)) return null
        val value = if (a == flag) {
            val next = args.getOrNull(i + 1) ?: return null
            if (next.startsWith("--")) return null
            next
        } else {
            a.substringAfter('=')
        }
        when (flag) {
            "--url" -> url = value
            "--name" -> name = value
            "--role" -> role = when (value) {
                "monitor" -> DaemonRole.MONITOR
                "rule" -> DaemonRole.RULE
                else -> return null
            }
            "--note" -> note = value
        }
        i += if (a == flag) 2 else 1
    }
    return EnrollOptions(url, name, role, note)
}

internal fun defaultEnrollmentName(hostname: String): String {
    val candidate = hostname.lowercase().substringBefore('.')
        .map { ch -> if (ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') ch else '-' }
        .joinToString("")
        .dropWhile { it !in 'a'..'z' && it !in '0'..'9' }
        .take(63)
    return candidate.takeIf { Whitelist.validName(it) } ?: "machine"
}

/**
 * Precedence: explicit `--url` > non-blank `CORRAL_URL` > install record > local default.
 * Only the winning source is validated: a bad explicit `--url` or `CORRAL_URL` fails with exit 2
 * rather than silently falling through to the next source.
 */
private fun resolveEnrollBaseUrl(urlFlag: String?, env: Map<String, String>, recordPath: Path?): String? {
    val envUrl = env["CORRAL_URL"]?.takeIf { it.isNotBlank() }
    val raw = when {
        urlFlag != null -> urlFlag
        envUrl != null -> envUrl
        else -> readRecordConfig(recordPath).url ?: ENROLL_DEFAULT_URL
    }
    val normalized = usableCorralUrl(raw) ?: return null
    val uri = runCatching { URI.create(normalized) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
    return normalized.trimEnd('/')
}

private fun failureLine(r: EnrollHttpResponse): String {
    val retry = r.retryAfterSeconds?.let { " (retry after ${it}s)" }.orEmpty()
    return daemonHttpFailureLine(r.status, r.body) + retry
}

private fun requestOrNull(http: EnrollHttp, method: String, url: String, body: String?): EnrollHttpResponse? {
    try {
        return http.request(method, url, body)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        System.err.println("corral: enrollment interrupted")
        return null
    } catch (e: Exception) {
        val detail = if (e is IOException) unreachableDetail(e) else (e.message ?: e.javaClass.simpleName)
        System.err.println("corral: enrollment request failed at $url ($detail)")
        return null
    }
}

/**
 * `corral enroll`: asks the daemon for an enrollment request with no credential, polls every 2 s
 * until approved/rejected/expired, and writes nothing to disk on any path (approval authorizes
 * this machine's tailnet socket IP on the daemon, so there is no token to store).
 */
internal fun enrollCommand(
    args: List<String>, env: Map<String, String> = System.getenv(),
    recordPath: Path? = Path.of(System.getProperty("user.home"), ".config", "corral", "url"),
    hostname: String = machineHostNames(env).firstOrNull() ?: "unknown",
    sleep: (Long) -> Unit = { Thread.sleep(it) }, http: EnrollHttp = JavaEnrollHttp(),
): Int {
    val options = parseEnrollArgs(args) ?: return enrollUsageError()
    if (options.name != null && !Whitelist.validName(options.name)) {
        System.err.println("corral: invalid machine name: ${options.name}")
        return 2
    }
    val note = options.note.trim()
    Whitelist.noteError(note)?.let {
        System.err.println("corral: invalid machine note: $it")
        return 2
    }
    val baseUrl = resolveEnrollBaseUrl(options.url, env, recordPath) ?: run {
        val source = when {
            options.url != null -> "--url"
            env["CORRAL_URL"]?.isNotBlank() == true -> "CORRAL_URL"
            else -> "record/default URL"
        }
        System.err.println("corral: enrollment $source is not a usable URL (use host:port or http://host:port)")
        return 2
    }

    val name = options.name ?: defaultEnrollmentName(hostname)
    val payload = corralJson.encodeToString(EnrollmentCreateRequest(
        name = name, hostname = hostname, role = roleName(options.role), note = note,
    ))
    val created = requestOrNull(http, "POST", "$baseUrl/api/enroll/requests", payload) ?: return 1
    if (created.status != 201) {
        System.err.println(failureLine(created))
        return 1
    }
    val requestId = runCatching {
        corralJson.decodeFromString<EnrollmentCreatedResponse>(created.body)
    }.getOrNull()?.requestId?.takeIf { it.isNotBlank() }
    if (requestId == null) {
        System.err.println("corral: malformed enrollment create response from $baseUrl")
        return 1
    }

    val pollUrl = "$baseUrl/api/enroll/requests/${pathSegment(requestId)}"
    while (true) {
        try {
            sleep(ENROLL_POLL_INTERVAL_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            System.err.println("corral: enrollment interrupted")
            return 1
        }
        val polled = requestOrNull(http, "GET", pollUrl, null) ?: return 1
        when (polled.status) {
            200 -> {
                val status = runCatching {
                    corralJson.decodeFromString<EnrollmentStatusResponse>(polled.body)
                }.getOrNull()
                if (status == null) {
                    System.err.println("corral: malformed enrollment status response from $baseUrl")
                    return 1
                }
                when (status.status) {
                    "pending" -> continue
                    "approved" -> {
                        val approvedName = status.name
                        val approvedRole = status.role
                        if (approvedName == null || approvedRole == null) {
                            System.err.println("corral: malformed approved enrollment status response")
                            return 1
                        }
                        println("enrolled as $approvedName ($approvedRole) - this machine is authorized by its tailnet IP")
                        return 0
                    }
                    "rejected" -> {
                        System.err.println("corral: enrollment request rejected")
                        return 1
                    }
                    "expired" -> {
                        System.err.println("corral: enrollment request expired")
                        return 1
                    }
                    else -> {
                        System.err.println("corral: unexpected enrollment status '${status.status}'")
                        return 1
                    }
                }
            }
            404 -> {
                System.err.println("corral: enrollment request expired (or unknown to the daemon)")
                return 1
            }
            else -> {
                System.err.println(failureLine(polled))
                return 1
            }
        }
    }
}
