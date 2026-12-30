package dev.corral

import dev.corral.EnrollmentApproveResult.Approved
import dev.corral.EnrollmentApproveResult.Conflict as ApproveConflict
import dev.corral.EnrollmentApproveResult.NotFound as ApproveNotFound
import dev.corral.EnrollmentCreateResult.Conflict as CreateConflict
import dev.corral.EnrollmentCreateResult.Created
import dev.corral.EnrollmentCreateResult.Invalid
import dev.corral.EnrollmentCreateResult.RateLimited
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentCharset
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Token-mode-only refusal; contains no secret-field words. */
internal const val ENROLLMENT_MODE_REFUSAL =
    "corral: machine enrollment requires an access-file daemon and is unavailable in demo"

/** Hard cap on enrollment request bodies; valid create/approve/reject bodies are a few hundred bytes. */
internal const val MAX_ENROLL_BODY_BYTES = 8192

private val enrollmentJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class EnrollmentRateLimitBody(val error: String, val retryAfterSeconds: Long)

private fun isoInstant(epochMs: Long): String = Instant.ofEpochMilli(epochMs).toString()

/** Wire role strings are lowercase `rule`/`monitor` only. */
private fun enrollmentRoleOf(raw: String): DaemonRole? = when (raw) {
    "rule" -> DaemonRole.RULE
    "monitor" -> DaemonRole.MONITOR
    else -> null
}

private fun ApplicationCall.hasJsonContentType(): Boolean {
    val raw = request.header(HttpHeaders.ContentType) ?: return false
    return runCatching { ContentType.parse(raw).match(ContentType.Application.Json) }.getOrDefault(false)
}

private suspend fun ApplicationCall.respondEnrollmentError(status: HttpStatusCode, message: String) {
    respond(status, mapOf("error" to message))
}

/**
 * Reads at most [MAX_ENROLL_BODY_BYTES] bytes from the request body channel (answering 413 beyond it
 * before Content-Type or JSON checks and before any state change), so empty bodies are accepted on
 * approve/reject without a Content-Type, non-empty bodies without JSON Content-Type get 415, and
 * malformed JSON gets 400. Only [SerializationException] from in-memory decoding is caught:
 * [kotlinx.coroutines.CancellationException] from the channel read propagates untouched.
 */
private suspend fun <T> ApplicationCall.receiveEnrollmentBody(
    emptyValue: T,
    decode: (String) -> T,
): T? {
    val charset = request.contentCharset() ?: Charsets.UTF_8
    val channel = receiveChannel()
    val buf = ByteArray(MAX_ENROLL_BODY_BYTES + 1)
    var read = 0
    while (read < buf.size) {
        val n = channel.readAvailable(buf, read, buf.size - read)
        if (n <= 0) break
        read += n
    }
    if (read > MAX_ENROLL_BODY_BYTES) {
        respondEnrollmentError(HttpStatusCode.PayloadTooLarge, "request body too large")
        return null
    }
    val raw = String(buf, 0, read, charset)
    if (raw.isEmpty()) return emptyValue
    if (!hasJsonContentType()) {
        respondEnrollmentError(HttpStatusCode.UnsupportedMediaType,
            "send Content-Type: application/json (PowerShell: Invoke-RestMethod -ContentType 'application/json')")
        return null
    }
    return try {
        decode(raw)
    } catch (e: SerializationException) {
        respondEnrollmentError(HttpStatusCode.BadRequest, "malformed JSON body")
        null
    }
}

private suspend fun ApplicationCall.tokenModeAccessOrRefuse(env: AppEnv): AccessControl? {
    val access = env.access
    if (env.demo || access == null || !access.tokenMode) {
        respondEnrollmentError(HttpStatusCode.Conflict, ENROLLMENT_MODE_REFUSAL)
        return null
    }
    return access
}

/**
 * Credential-free enrollment routes (machine whitelist phase 2). The gate in [AccessControl] allows
 * only collection POST and four-segment status GET tokenless and classifies collection GET and
 * approve/reject as `machine:admin`; every route still refuses outside token mode (or demo) with 409.
 * The only source address consulted is [AccessControl.sourceAddressOf]; headers and body IPs are never read.
 */
internal fun Route.enrollmentRoutes(env: AppEnv, hosts: HostAllowList) {
    val dir = env.whitelistDir

    post("/api/enroll/requests") {
        if (call.rejectsForeignOrigin(hosts)) return@post
        val access = call.tokenModeAccessOrRefuse(env) ?: return@post
        val req = call.receiveEnrollmentBody(EnrollmentCreateRequest()) { raw ->
            enrollmentJson.decodeFromString<EnrollmentCreateRequest>(raw)
        } ?: return@post
        val role = if (req.role == null) DaemonRole.MONITOR else enrollmentRoleOf(req.role)
        if (role == null) {
            call.respondEnrollmentError(HttpStatusCode.BadRequest, "invalid role - use monitor or rule")
            return@post
        }
        val result = env.enrollment.create(
            name = req.name.orEmpty(),
            hostname = req.hostname.orEmpty(),
            role = role,
            note = req.note ?: "",
            sourceAddress = access.sourceAddressOf(call).orEmpty(),
            whitelistDir = dir,
        )
        when (result) {
            is Created -> call.respond(HttpStatusCode.Created, EnrollmentCreatedResponse(
                requestId = result.record.id,
                status = "pending",
                pendingExpiresAt = isoInstant(result.record.expiresAtMs),
            ))
            is Invalid -> call.respondEnrollmentError(HttpStatusCode.BadRequest, result.reason)
            is CreateConflict -> call.respondEnrollmentError(HttpStatusCode.Conflict, result.reason)
            is RateLimited -> {
                call.response.header(HttpHeaders.RetryAfter, result.retryAfterSeconds.toString())
                call.respond(HttpStatusCode.TooManyRequests,
                    EnrollmentRateLimitBody("enrollment request rate limit exceeded", result.retryAfterSeconds))
            }
        }
    }

    get("/api/enroll/requests") {
        call.tokenModeAccessOrRefuse(env) ?: return@get
        val now = env.enrollment.nowMillis()
        call.respond(env.enrollment.pending().map { r ->
            EnrollmentRequestResponse(
                requestId = r.id,
                name = r.name,
                hostname = r.hostname,
                role = roleName(r.requestedRole),
                note = r.note,
                sourceIp = r.sourceIp,
                ageSeconds = maxOf(0L, (now - r.createdAtMs) / 1000),
                pendingExpiresAt = isoInstant(r.expiresAtMs),
            )
        })
    }

    get("/api/enroll/requests/{id}") {
        call.tokenModeAccessOrRefuse(env) ?: return@get
        val record = env.enrollment.status(call.parameters["id"].orEmpty())
        if (record == null || record.status == EnrollmentStatus.EXPIRED) {
            call.respond(HttpStatusCode.NotFound, EnrollmentStatusResponse("expired", null, null))
            return@get
        }
        val status = when (record.status) {
            EnrollmentStatus.PENDING -> "pending"
            EnrollmentStatus.APPROVED -> "approved"
            EnrollmentStatus.REJECTED -> "rejected"
            EnrollmentStatus.EXPIRED -> "expired"
        }
        val role = if (record.status == EnrollmentStatus.APPROVED)
            record.approvedRole ?: record.requestedRole else record.requestedRole
        call.respond(EnrollmentStatusResponse(status, record.name, roleName(role)))
    }

    post("/api/enroll/requests/{id}/approve") {
        if (call.rejectsForeignOrigin(hosts)) return@post
        call.tokenModeAccessOrRefuse(env) ?: return@post
        val req = call.receiveEnrollmentBody(EnrollmentApproveRequest()) { raw ->
            enrollmentJson.decodeFromString<EnrollmentApproveRequest>(raw)
        } ?: return@post
        val role = if (req.role == null) DaemonRole.MONITOR else enrollmentRoleOf(req.role)
        if (role == null) {
            call.respondEnrollmentError(HttpStatusCode.BadRequest, "invalid role - use monitor or rule")
            return@post
        }
        when (val result = env.enrollment.approve(call.parameters["id"].orEmpty(), role, dir)) {
            is Approved -> call.respond(EnrollmentStatusResponse(
                "approved", result.record.name, roleName(result.entry.role)))
            is ApproveConflict -> call.respondEnrollmentError(HttpStatusCode.Conflict, result.reason)
            ApproveNotFound -> call.respondEnrollmentError(
                HttpStatusCode.NotFound, "enrollment request not found or not pending")
        }
    }

    post("/api/enroll/requests/{id}/reject") {
        if (call.rejectsForeignOrigin(hosts)) return@post
        call.tokenModeAccessOrRefuse(env) ?: return@post
        call.receiveEnrollmentBody(JsonObject(emptyMap())) { raw ->
            enrollmentJson.decodeFromString<JsonObject>(raw)
        } ?: return@post
        val rejected = env.enrollment.reject(call.parameters["id"].orEmpty())
        if (rejected == null) {
            call.respondEnrollmentError(HttpStatusCode.NotFound, "enrollment request not found or not pending")
            return@post
        }
        call.respond(EnrollmentStatusResponse("rejected", rejected.name, roleName(rejected.requestedRole)))
    }
}
