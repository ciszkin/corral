package dev.corral

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.JsonConvertException
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException

/** Refusal body in demo mode: the demo serves a simulated pool and manages no real machines. */
internal const val MACHINES_DEMO_REFUSAL = "corral: machine management is not available in demo"

private const val MAX_TEXT_LENGTH = 512

private fun MachineEntry.toResponse() = MachineResponse(
    name = name, ip = ip, role = roleName(role), enabled = enabled,
    created = created, hostname = hostname, note = note,
)

/** Wire role strings are lowercase `rule`/`monitor` only. */
private fun roleOf(raw: String): DaemonRole? = when (raw) {
    "rule" -> DaemonRole.RULE
    "monitor" -> DaemonRole.MONITOR
    else -> null
}

/** Free-form informational fields must not smuggle control chars or grow without bound. */
private fun textError(field: String, value: String): String? = when {
    value.hasControlChars() -> "$field must not contain control characters"
    value.length > MAX_TEXT_LENGTH -> "$field must be at most $MAX_TEXT_LENGTH characters"
    else -> null
}

private suspend fun ApplicationCall.respondError(status: HttpStatusCode, message: String) {
    respond(status, mapOf("error" to message))
}

/**
 * Decode the request body with the shared apiJson (unknown keys ignored). Returns null after
 * responding 400 for malformed JSON or 415 for a missing/wrong Content-Type, matching PUT /api/config.
 */
private suspend fun ApplicationCall.receiveMachineRequest(): MachineUpsertRequest? {
    return try {
        receive<MachineUpsertRequest>()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val malformed = e is JsonConvertException || e.cause is JsonConvertException ||
            e is SerializationException
        if (malformed) {
            val why = (e as? JsonConvertException ?: e.cause as? JsonConvertException)
                ?.message?.lineSequence()?.firstOrNull() ?: e.message?.lineSequence()?.firstOrNull()
            respondError(HttpStatusCode.BadRequest,
                "malformed JSON body" + (why?.let { ": $it" } ?: ""))
        } else {
            respondError(HttpStatusCode.UnsupportedMediaType,
                "send Content-Type: application/json (PowerShell: Invoke-RestMethod -ContentType 'application/json')")
        }
        null
    }
}

private val invalidNameMessage =
    "invalid machine name - use 1-63 chars of a-z, 0-9, '.', '_' or '-', starting with a-z or 0-9"

/**
 * Rule-only machine management routes (the gate classifies every shape as MACHINE_ADMIN in
 * [AccessControl], monitors are refused there before routing). Writes go through [Whitelist] so
 * the live-reloading gate picks them up on the next request; [AppEnv.whitelistDir] is the seam.
 */
internal fun Route.machinesRoutes(env: AppEnv, hosts: HostAllowList) {
    val dir = env.whitelistDir

    get("/api/machines") {
        if (env.demo) {
            call.respondText(MACHINES_DEMO_REFUSAL, status = HttpStatusCode.Conflict)
            return@get
        }
        call.respond(Whitelist.load(dir).values.map { it.toResponse() }.sortedBy { it.name })
    }

    post("/api/machines") {
        if (call.rejectsForeignOrigin(hosts)) return@post
        if (env.demo) {
            call.respondText(MACHINES_DEMO_REFUSAL, status = HttpStatusCode.Conflict)
            return@post
        }
        val req = call.receiveMachineRequest() ?: return@post
        val name = req.name
        if (name == null || !Whitelist.validName(name)) {
            call.respondError(HttpStatusCode.BadRequest, invalidNameMessage)
            return@post
        }
        val ip = req.ip?.let { Whitelist.normalizeIp(it) }
        if (ip == null) {
            call.respondError(HttpStatusCode.BadRequest,
                "invalid machine IP - use an IPv4 or IPv6 literal")
            return@post
        }
        val role = req.role?.let { roleOf(it) }
        if (req.role != null && role == null) {
            call.respondError(HttpStatusCode.BadRequest, "invalid machine role - use rule or monitor")
            return@post
        }
        val note = req.note ?: ""
        textError("note", note)?.let {
            call.respondError(HttpStatusCode.BadRequest, it)
            return@post
        }
        if (Files.exists(dir.resolve(name))) {
            call.respondError(HttpStatusCode.Conflict, "machine '$name' already exists")
            return@post
        }
        val entry = MachineEntry(
            name = name,
            ip = ip,
            role = role ?: DaemonRole.MONITOR,
            enabled = req.enabled ?: true,
            created = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
            hostname = "",
            note = note,
        )
        Whitelist.write(dir, entry)
        call.respond(HttpStatusCode.Created, entry.toResponse())
    }

    post("/api/machines/{name}") {
        if (call.rejectsForeignOrigin(hosts)) return@post
        if (env.demo) {
            call.respondText(MACHINES_DEMO_REFUSAL, status = HttpStatusCode.Conflict)
            return@post
        }
        val name = call.parameters["name"].orEmpty()
        if (!Whitelist.validName(name)) {
            call.respondError(HttpStatusCode.BadRequest, invalidNameMessage)
            return@post
        }
        val req = call.receiveMachineRequest() ?: return@post
        val existing = Whitelist.load(dir)[name]
        if (existing == null) {
            call.respondError(HttpStatusCode.NotFound, "machine '$name' not found")
            return@post
        }
        var role = existing.role
        if (req.role != null) {
            val parsed = roleOf(req.role)
            if (parsed == null) {
                call.respondError(HttpStatusCode.BadRequest, "invalid machine role - use rule or monitor")
                return@post
            }
            role = parsed
        }
        val note = req.note ?: existing.note
        textError("note", note)?.let {
            call.respondError(HttpStatusCode.BadRequest, it)
            return@post
        }
        // Name and IP are not editable here: any name/ip in the body are ignored.
        val updated = existing.copy(
            role = role,
            enabled = req.enabled ?: existing.enabled,
            note = note,
        )
        Whitelist.write(dir, updated)
        call.respond(updated.toResponse())
    }

    delete("/api/machines/{name}") {
        if (call.rejectsForeignOrigin(hosts)) return@delete
        if (env.demo) {
            call.respondText(MACHINES_DEMO_REFUSAL, status = HttpStatusCode.Conflict)
            return@delete
        }
        val name = call.parameters["name"].orEmpty()
        if (!Whitelist.validName(name)) {
            call.respondError(HttpStatusCode.BadRequest, invalidNameMessage)
            return@delete
        }
        if (!Whitelist.remove(dir, name)) {
            call.respondError(HttpStatusCode.NotFound, "machine '$name' not found")
            return@delete
        }
        call.respond(mapOf("removed" to true))
    }
}
