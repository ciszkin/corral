package dev.corral

import dev.corral.EnrollmentApproveResult.Approved
import dev.corral.EnrollmentApproveResult.Conflict as ApproveConflict
import dev.corral.EnrollmentApproveResult.NotFound
import dev.corral.EnrollmentCreateResult.Conflict as CreateConflict
import dev.corral.EnrollmentCreateResult.Created
import dev.corral.EnrollmentCreateResult.Invalid
import dev.corral.EnrollmentCreateResult.RateLimited
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

enum class EnrollmentStatus { PENDING, APPROVED, REJECTED, EXPIRED }

data class EnrollmentRecord(
    val id: String, val name: String, val hostname: String,
    val requestedRole: DaemonRole, val note: String, val sourceIp: String,
    val createdAtMs: Long, val expiresAtMs: Long,
    val status: EnrollmentStatus, val approvedRole: DaemonRole? = null,
    val completedAtMs: Long? = null,
)

private val ENROLLMENT_RANDOM = SecureRandom()

/** 128 bits of SecureRandom as 32 lowercase hex characters; never an authorization credential. */
internal fun secureRandom128Hex(): String {
    val bytes = ByteArray(16)
    ENROLLMENT_RANDOM.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

sealed interface EnrollmentCreateResult {
    data class Created(val record: EnrollmentRecord) : EnrollmentCreateResult
    data class Invalid(val reason: String) : EnrollmentCreateResult
    data class Conflict(val reason: String) : EnrollmentCreateResult
    data class RateLimited(val retryAfterSeconds: Long) : EnrollmentCreateResult
}

sealed interface EnrollmentApproveResult {
    data class Approved(val record: EnrollmentRecord, val entry: MachineEntry) : EnrollmentApproveResult
    data class Conflict(val reason: String) : EnrollmentApproveResult
    data object NotFound : EnrollmentApproveResult
}

/**
 * Credential-free machine enrollment: the daemon's monitor token holder submits a named machine
 * request from the machine's own socket, an operator approves it, and only then is a whitelist
 * entry written. Queue and rate history are memory-only; a daemon restart drops them.
 */
class Enrollment(
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = ::secureRandom128Hex,
) {
    companion object {
        const val PENDING_TTL_MS = 600_000L
        const val TERMINAL_TTL_MS = 600_000L
        const val RATE_WINDOW_MS = 600_000L
        const val MAX_PENDING_PER_SOURCE = 3
        const val MAX_PENDING_GLOBAL = 20
        const val MAX_CREATE_PER_SOURCE = 5

        private val ISO_SECONDS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC)
    }

    private val lock = Any()
    private val records = LinkedHashMap<String, EnrollmentRecord>()
    private val creations = HashMap<String, MutableList<Long>>()

    /** The injected clock, shared with the route layer's DTO age/expiry mapping. */
    fun nowMillis(): Long = now()

    fun create(
        name: String,
        hostname: String,
        role: DaemonRole,
        note: String,
        sourceAddress: String,
        whitelistDir: Path,
    ): EnrollmentCreateResult = synchronized(lock) {
        val t = now()
        sweepLocked(t)
        if (!Whitelist.validName(name)) return Invalid("invalid machine name: $name")
        val host = Whitelist.normalizeHostname(hostname)
            ?: return Invalid(Whitelist.hostnameError(hostname) ?: "invalid hostname")
        val trimmedNote = Whitelist.normalizeNote(note)
            ?: return Invalid(Whitelist.noteError(note) ?: "invalid note")
        val source = Whitelist.normalizeIp(sourceAddress)
            ?: return Invalid("unparseable source address")
        if (isLoopback(source)) return Invalid("loopback addresses cannot enroll: $source")

        // Duplicate check before caps: pending duplicate name, or an existing whitelist
        // name/IP (enabled or not), refuses. A further request from a source with pending
        // ones is governed by the per-source pending cap below, not by duplicates.
        for (r in records.values) {
            if (r.status != EnrollmentStatus.PENDING) continue
            if (r.name == name) return CreateConflict("name already pending enrollment: $name")
        }
        val existing = Whitelist.load(whitelistDir)
        if (name in existing) return CreateConflict("name already whitelisted: $name")
        if (existing.values.any { it.ip == source }) return CreateConflict("IP already whitelisted: $source")

        val perSource = records.values.filter {
            it.status == EnrollmentStatus.PENDING && it.sourceIp == source
        }
        val global = records.values.filter { it.status == EnrollmentStatus.PENDING }
        val rateTimes = creations.getOrDefault(source, emptyList())
        val waits = mutableListOf<Long>()
        if (perSource.size >= MAX_PENDING_PER_SOURCE) {
            waits += perSource.minOf { it.expiresAtMs } - t
        }
        if (global.size >= MAX_PENDING_GLOBAL) {
            waits += global.minOf { it.expiresAtMs } - t
        }
        if (rateTimes.size >= MAX_CREATE_PER_SOURCE) {
            waits += rateTimes.min() + RATE_WINDOW_MS - t
        }
        if (waits.isNotEmpty()) return RateLimited(ceilingSeconds(waits.max()))
        val record = EnrollmentRecord(
            id = newId(),
            name = name,
            hostname = host,
            requestedRole = role,
            note = trimmedNote,
            sourceIp = source,
            createdAtMs = t,
            expiresAtMs = t + PENDING_TTL_MS,
            status = EnrollmentStatus.PENDING,
        )
        records[record.id] = record
        creations.getOrPut(source) { mutableListOf() }.add(t)
        return Created(record)
    }

    /** Pending requests, oldest first. */
    fun pending(): List<EnrollmentRecord> = synchronized(lock) {
        sweepLocked(now())
        records.values.filter { it.status == EnrollmentStatus.PENDING }
    }

    /** The record for [id], including retained terminal states; null when purged or unknown. */
    fun status(id: String): EnrollmentRecord? = synchronized(lock) {
        sweepLocked(now())
        records[id]
    }

    fun approve(
        id: String,
        role: DaemonRole = DaemonRole.MONITOR,
        whitelistDir: Path,
    ): EnrollmentApproveResult = synchronized(lock) {
        val t = now()
        sweepLocked(t)
        val record = records[id] ?: return NotFound
        if (record.status != EnrollmentStatus.PENDING) return NotFound
        // Approval-time race recheck against the authoritative store.
        val existing = Whitelist.load(whitelistDir)
        if (record.name in existing) return ApproveConflict("name already whitelisted: ${record.name}")
        if (existing.values.any { it.ip == record.sourceIp }) {
            return ApproveConflict("IP already whitelisted: ${record.sourceIp}")
        }
        val entry = MachineEntry(
            name = record.name,
            ip = record.sourceIp,
            role = role,
            enabled = true,
            created = ISO_SECONDS.format(Instant.ofEpochMilli(t).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)),
            hostname = record.hostname,
            note = record.note,
        )
        Whitelist.write(whitelistDir, entry)
        val approved = record.copy(
            status = EnrollmentStatus.APPROVED,
            approvedRole = role,
            completedAtMs = t,
        )
        records[id] = approved
        Approved(approved, entry)
    }

    /** Reject [id]; null when absent, expired or already terminal. Writes no whitelist entry. */
    fun reject(id: String): EnrollmentRecord? = synchronized(lock) {
        val t = now()
        sweepLocked(t)
        val record = records[id] ?: return null
        if (record.status != EnrollmentStatus.PENDING) return null
        val rejected = record.copy(status = EnrollmentStatus.REJECTED, completedAtMs = t)
        records[id] = rejected
        rejected
    }

    /** Expires due pending records, purges terminal records past retention, prunes rate history. */
    private fun sweepLocked(t: Long) {
        for ((id, r) in records) {
            if (r.status == EnrollmentStatus.PENDING && r.expiresAtMs <= t) {
                records[id] = r.copy(status = EnrollmentStatus.EXPIRED, completedAtMs = t)
            }
        }
        records.values.removeAll {
            it.status != EnrollmentStatus.PENDING && it.completedAtMs!! + TERMINAL_TTL_MS <= t
        }
        for (times in creations.values) {
            times.removeAll { it + RATE_WINDOW_MS <= t }
        }
    }

    private fun isLoopback(ip: String): Boolean = ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip.startsWith("127.")

    private fun ceilingSeconds(waitMs: Long): Long = maxOf(1L, (waitMs + 999) / 1000)
}
