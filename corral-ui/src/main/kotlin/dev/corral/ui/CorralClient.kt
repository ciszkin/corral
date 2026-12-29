package dev.corral.ui

import dev.corral.Device
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.UpdateInfo
import dev.corral.corralJson
import dev.corral.ui.data.ConfigErrors
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.DoctorResponse
import dev.corral.ui.data.PutConfigRequest
import dev.corral.ui.data.PutConfigResponse
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path

@Serializable private data class FreeBody(val owner: String, val force: Boolean)

@Serializable private data class StopBody(val force: Boolean)

/** The `/api/whoami` payload the console maps into [Capabilities]. Unknown fields are ignored. */
@Serializable internal data class WhoamiPayload(
    val role: String = "",
    val capabilities: Map<String, Boolean> = emptyMap(),
)

/**
 * whoami → the existing capability seam. `rule` is the local owner (the daemon's host); `monitor`
 * is read-only everywhere; anything else — an unreadable/absent answer — is all-false with a null
 * daemon statement, which row 104's resolver turns into the fail-closed MONITOR default.
 */
internal fun whoamiCapabilities(who: WhoamiPayload?): Capabilities = when (who?.role) {
    "rule" -> Capabilities(canForceFree = true, canSaveConfig = true, canControlEmulators = true,
        canInstallUpdate = true, daemonHost = true)
    "monitor" -> Capabilities(canForceFree = false, canSaveConfig = false, canControlEmulators = false,
        canInstallUpdate = false, daemonHost = false)
    else -> Capabilities(canForceFree = false, canSaveConfig = false, canControlEmulators = false,
        canInstallUpdate = false, daemonHost = null)
}

/**
 * The rule token a local console presents, read from the shared access file with the same tolerant
 * grammar the daemon uses. Null when this machine has no access file (legacy-local) — the console
 * then sends nothing, exactly as before row 86.
 */
internal fun readAccessRuleToken(
    path: Path = System.getProperty("corral.access.file")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        ?: Path.of(System.getProperty("user.home"), ".config", "corral", "access"),
): String? {
    val lines = runCatching { Files.readAllLines(path) }.getOrNull() ?: return null
    for (raw in lines) {
        val line = raw.substringBefore('#').trim()
        val eq = line.indexOf('=')
        if (eq <= 0) continue
        if (line.substring(0, eq).trim() != "CORRAL_RULE_TOKEN") continue
        var value = line.substring(eq + 1).trim()
        if (value.length >= 2 && ((value.first() == '"' && value.last() == '"') ||
                (value.first() == '\'' && value.last() == '\''))) value = value.substring(1, value.length - 1)
        return value.takeIf { it.isNotBlank() }
    }
    return null
}

/** Shared client config: non-2xx throws, so callers (the store) can surface policy denials. */
internal fun HttpClientConfig<*>.corralClientConfig(token: String? = null) {
    expectSuccess = true
    install(ContentNegotiation) { json(corralJson) }
    install(WebSockets)
    // One bearer for every request, the WS upgrade included: the daemon requires it in token mode.
    if (!token.isNullOrBlank()) defaultRequest { header(HttpHeaders.Authorization, "Bearer $token") }
}

/** The one real CorralApi: ktor CIO + websockets against a daemon base URL. */
class CorralClient internal constructor(
    baseUrl: String,
    private val owner: String,
    private val http: HttpClient,
) : CorralApi {
    private val baseUrl = baseUrl.httpBaseUrl().trimEnd('/')
    private val wsBase = baseUrl.websocketBase()

    /** Null token = legacy-local: no access file, no header (the daemon asks for none). */
    constructor(baseUrl: String, owner: String, token: String? = null) :
        this(baseUrl, owner, HttpClient(CIO) { corralClientConfig(token) })

    @Volatile private var cachedCapabilities: Capabilities = Capabilities(canForceFree = false)

    override suspend fun status(): StatusResponse = http.get("$baseUrl/api/status").body()
    override suspend fun devices(): List<Device> = http.get("$baseUrl/api/devices").body()
    override suspend fun queue(): List<QueueEntry> = http.get("$baseUrl/api/queue").body()
    override suspend fun screenshot(serial: String): ByteArray = try {
        http.get("$baseUrl/api/devices/${serial.encodeURLParameter()}/screenshot?owner=${owner.encodeURLParameter()}").bodyAsBytes()
    } catch (e: ClientRequestException) {
        if (e.response.status == HttpStatusCode.Forbidden) {
            val reason = try {
                e.response.bodyAsText().trim().takeIf(String::isNotEmpty)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            }
            throw ScreenshotDeniedException(reason, e)
        } else throw e
    }

    override suspend fun forceFree(serial: String) {
        try {
            http.delete("$baseUrl/api/leases/${serial.encodeURLParameter()}") {
                contentType(ContentType.Application.Json)
                setBody(FreeBody(owner, force = true))
            }
        } catch (e: ClientRequestException) {
            throw e.asRefusalOrSelf()
        }
    }

    override suspend fun config(): ConfigResponse = http.get("$baseUrl/api/config").body()

    override suspend fun putConfig(settings: Map<String, String>, rules: ConfigRules?): Result<PutConfigResponse> = try {
        Result.success(http.put("$baseUrl/api/config") {
            contentType(ContentType.Application.Json)
            setBody(PutConfigRequest(settings, rules))
        }.body())
    } catch (e: ClientRequestException) {
        when {
            e.response.status == HttpStatusCode.BadRequest -> {
                val errors = runCatching { e.response.body<ConfigErrors>().errors }
                    .getOrElse { listOf(e.message ?: "bad request") }
                Result.failure(ConfigApiException(errors, e))
            }
            else -> throw e.asRefusalOrSelf()
        }
    }

    override suspend fun update(force: Boolean): UpdateInfo = http.get("$baseUrl/api/update") {
        if (force) parameter("force", "1")
    }.body()

    override suspend fun doctor(): DoctorResponse = http.get("$baseUrl/api/doctor").body()

    override suspend fun emulators(): List<AvdStatus> = http.get("$baseUrl/api/emulators").body()

    override suspend fun emulatorStart(avd: String) {
        try {
            http.post("$baseUrl/api/emulators/${avd.encodeURLParameter()}/start")
        } catch (e: ClientRequestException) {
            throw e.asRefusalOrSelf()
        }
    }

    override suspend fun emulatorStop(avd: String, force: Boolean) {
        try {
            http.post("$baseUrl/api/emulators/${avd.encodeURLParameter()}/stop") {
                contentType(ContentType.Application.Json)
                setBody(StopBody(force))
            }
        } catch (e: ClientRequestException) {
            throw e.asRefusalOrSelf()
        }
    }

    override fun events(): Flow<String> = flow {
        val ws = http.webSocketSession { url("$wsBase/ws/events") }
        try { for (frame in ws.incoming) if (frame is Frame.Text) emit(frame.readText()) }
        finally { withContext(NonCancellable) { ws.close() } }
    }

    override suspend fun refreshCapabilities() {
        cachedCapabilities = try {
            val who = withTimeoutOrNull(CAPABILITY_TIMEOUT_MS) {
                http.get("$baseUrl/api/whoami").body<WhoamiPayload>()
            }
            whoamiCapabilities(who)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // fail closed: no answer ⇒ no daemon statement ⇒ MONITOR, never a promoted session
            whoamiCapabilities(null)
        }
    }

    override fun capabilities(): Capabilities = cachedCapabilities

    override fun close() { http.close() }
}

/** The whoami call is a local/loopback round-trip; a hung daemon must not stall the console. */
private const val CAPABILITY_TIMEOUT_MS = 2_000L

/**
 * A 401/403 from a mutating route becomes [DaemonRefusedException] carrying the daemon's own reason;
 * every other status keeps its ktor type. Screenshot policy denial is mapped separately in
 * [CorralClient.screenshot] and must never pass through here.
 */
private suspend fun ClientRequestException.asRefusalOrSelf(): Exception {
    if (response.status != HttpStatusCode.Unauthorized && response.status != HttpStatusCode.Forbidden) return this
    val reason = try {
        response.bodyAsText().trim().takeIf(String::isNotEmpty)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Exception) {
        null
    }
    return DaemonRefusedException(response.status.value, reason, this)
}

/** A bare `CORRAL_URL=host:port` would make every request URL unparseable — default the scheme. */
internal fun String.httpBaseUrl() = when {
    isEmpty() || startsWith("http") -> this
    else -> "http://$this"
}

private fun String.websocketBase() = when {
    startsWith("https") -> "wss${removePrefix("https")}"
    startsWith("http") -> "ws${removePrefix("http")}"
    else -> this
}
