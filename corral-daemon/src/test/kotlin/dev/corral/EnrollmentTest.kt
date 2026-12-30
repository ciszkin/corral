package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnrollmentTest {
    private val dir: Path = createTempDirectory("enrollment").resolve("whitelist.d")
    private var t = 1_700_000_000_123L
    private var counter = 0
    private val clock = { t }
    private val ids = { "%032x".format(counter++) }

    private fun queue(): Enrollment = Enrollment(now = clock, newId = ids)
    private fun enroll(
        e: Enrollment,
        name: String = "agent-1",
        hostname: String = "agent-1.tailnet",
        role: DaemonRole = DaemonRole.MONITOR,
        note: String = "desk box",
        source: String = "100.64.0.7",
    ): EnrollmentCreateResult = e.create(name, hostname, role, note, source, dir)

    private fun pendingOf(e: Enrollment) = e.pending()

    private fun entry(
        name: String = "agent-1",
        ip: String = "100.64.0.1",
        role: DaemonRole = DaemonRole.MONITOR,
        enabled: Boolean = true,
    ) = MachineEntry(name, ip, role, enabled)

    @Test fun createYieldsPendingRecordWithHexIdNormalizedSourceAndTtl() {
        val e = queue()
        val r = (enroll(e, source = " 100.64.0.7 ") as EnrollmentCreateResult.Created).record
        assertTrue(Regex("^[0-9a-f]{32}$").matches(r.id), r.id)
        assertEquals("100.64.0.7", r.sourceIp)
        assertEquals("agent-1.tailnet", r.hostname)
        assertEquals("desk box", r.note)
        assertEquals(DaemonRole.MONITOR, r.requestedRole)
        assertEquals(EnrollmentStatus.PENDING, r.status)
        assertEquals(Enrollment.PENDING_TTL_MS, r.expiresAtMs - r.createdAtMs)
        assertEquals(listOf(r), pendingOf(e))
        assertEquals(t, e.nowMillis())
    }

    @Test fun ipv6SourceIsNormalized() {
        val e = queue()
        val r = (enroll(e, name = "v6", source = "FD7A:115C:A1E0:0:0:0:0:1") as EnrollmentCreateResult.Created).record
        assertEquals(Whitelist.normalizeIp("fd7a:115c:a1e0::1"), r.sourceIp)
    }

    @Test fun secureRandomIdsAre32LowercaseHexAndDiffer() {
        val a = secureRandom128Hex()
        val b = secureRandom128Hex()
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a), a)
        assertNotEquals(a, b)
    }

    @Test fun invalidInputsAreRejectedWithoutWritingFiles() {
        val e = queue()
        val cases = listOf(
            "invalid machine name" to { enroll(e, name = "Bad Name") },
            "invalid machine name" to { enroll(e, name = ".hidden") },
            "hostname must not be blank" to { enroll(e, hostname = "   ") },
            "hostname must be at most 253 characters" to { enroll(e, hostname = "h".repeat(254)) },
            "hostname must not contain control characters" to { enroll(e, hostname = "host\nname") },
            "hostname must not contain '#'" to { enroll(e, hostname = "host#tag") },
            "hostname must not be wrapped in matching quotes" to { enroll(e, hostname = "\"host\"") },
            "note must not contain '#'" to { enroll(e, note = "a#b") },
            "note must be at most 512 characters" to { enroll(e, note = "n".repeat(513)) },
            "unparseable source address" to { enroll(e, source = "not-an-ip") },
        )
        val reasons = mutableSetOf<String>()
        for ((expected, call) in cases) {
            val result = call()
            assertTrue(result is EnrollmentCreateResult.Invalid, "$expected -> $result")
            assertTrue(result.reason.startsWith(expected), result.reason)
            reasons += result.reason
        }
        assertEquals(cases.size, reasons.size)
        assertTrue(pendingOf(e).isEmpty())
        assertEquals(0L, Whitelist.fingerprintOf(dir))
    }

    @Test fun loopbackSourcesCannotEnroll() {
        val e = queue()
        for (source in listOf("127.0.0.1", "127.250.9.9", "::1", "0:0:0:0:0:0:0:1")) {
            val result = enroll(e, name = "m-" + source.replace(":", "-").replace(".", "-"), source = source)
            assertTrue(result is EnrollmentCreateResult.Invalid, "$source -> $result")
            assertTrue(result.reason.startsWith("loopback"), result.reason)
        }
        assertTrue(pendingOf(e).isEmpty())
        assertEquals(0L, Whitelist.fingerprintOf(dir))
    }

    @Test fun duplicatePendingNameConflictsAndSameSourceMayEnrollAnotherName() {
        val e = queue()
        enroll(e, name = "agent-1", source = "100.64.0.7")
        assertEquals(
            "name already pending enrollment: agent-1",
            (enroll(e, name = "agent-1", source = "100.64.0.8") as EnrollmentCreateResult.Conflict).reason,
        )
        // A different machine name from the same pending source is a new request, not a duplicate.
        assertTrue(enroll(e, name = "agent-2", source = "100.64.0.7") is EnrollmentCreateResult.Created)
        assertEquals(2, pendingOf(e).size)
        assertEquals(0L, Whitelist.fingerprintOf(dir))
    }

    @Test fun existingWhitelistNameOrIpConflictsWhetherEnabledOrNot() {
        Whitelist.write(dir, entry(name = "taken", ip = "100.64.0.9", enabled = true))
        Whitelist.write(dir, entry(name = "off", ip = "100.64.0.10", enabled = false))
        val e = queue()
        assertEquals("name already whitelisted: taken", (enroll(e, name = "taken") as EnrollmentCreateResult.Conflict).reason)
        assertEquals("IP already whitelisted: 100.64.0.9", (enroll(e, name = "new1", source = "100.64.0.9") as EnrollmentCreateResult.Conflict).reason)
        assertEquals("name already whitelisted: off", (enroll(e, name = "off") as EnrollmentCreateResult.Conflict).reason)
        assertEquals("IP already whitelisted: 100.64.0.10", (enroll(e, name = "new2", source = "100.64.0.10") as EnrollmentCreateResult.Conflict).reason)
        assertTrue(pendingOf(e).isEmpty())
        assertEquals(2, Whitelist.load(dir).size)
    }

    @Test fun fourthPendingFromOneSourceIsLimitedToItsEarliestExpiry() {
        val e = queue()
        val first = (enroll(e, name = "a1") as EnrollmentCreateResult.Created).record
        enroll(e, name = "a2")
        enroll(e, name = "a3")
        val limited = enroll(e, name = "a4") as EnrollmentCreateResult.RateLimited
        assertEquals((first.expiresAtMs - t + 999) / 1000, limited.retryAfterSeconds)
        assertEquals(600L, limited.retryAfterSeconds)
        assertEquals(3, pendingOf(e).size)
        // A different source is unaffected by A's per-source cap.
        assertTrue(enroll(e, name = "b1", source = "100.64.0.8") is EnrollmentCreateResult.Created)
    }

    @Test fun twentyFirstGlobalPendingIsLimited() {
        val e = queue()
        for (i in 1..20) enroll(e, name = "m$i", source = "100.64.$i.1")
        val limited = enroll(e, name = "m21", source = "100.64.99.1") as EnrollmentCreateResult.RateLimited
        assertEquals(600L, limited.retryAfterSeconds)
        assertEquals(20, pendingOf(e).size)
    }

    @Test fun sixthCreateInWindowIsLimitedEvenAfterRejections() {
        val e = queue()
        for (i in 1..5) {
            val r = (enroll(e, name = "m$i") as EnrollmentCreateResult.Created).record
            assertNotNull(e.reject(r.id))
        }
        assertTrue(pendingOf(e).isEmpty())
        val limited = enroll(e, name = "m6") as EnrollmentCreateResult.RateLimited
        assertEquals(600L, limited.retryAfterSeconds)
        // Another source is unaffected.
        assertTrue(enroll(e, name = "other", source = "100.64.0.8") is EnrollmentCreateResult.Created)
    }

    @Test fun rateHistoryIsPrunedExactlyAtTheWindowBoundary() {
        val e = queue()
        for (i in 1..5) e.reject((enroll(e, name = "m$i") as EnrollmentCreateResult.Created).record.id)
        t += Enrollment.RATE_WINDOW_MS - 1
        assertTrue(enroll(e, name = "m6") is EnrollmentCreateResult.RateLimited)
        t += 1
        assertTrue(enroll(e, name = "m6") is EnrollmentCreateResult.Created)
    }

    @Test fun overlappingCapsReturnTheLongestWait() {
        val e = queue()
        for (i in 1..2) e.reject((enroll(e, name = "early$i") as EnrollmentCreateResult.Created).record.id)
        t += 400_000
        for (i in 1..3) enroll(e, name = "late$i")
        // Per-source pending wait: earliest expiry (t + 600_000) is 600 s away.
        // Creation-rate wait: oldest creation (t0) hits the window in 200 s.
        val limited = enroll(e, name = "one-more") as EnrollmentCreateResult.RateLimited
        assertEquals(600L, limited.retryAfterSeconds)
    }

    @Test fun retrySecondsRoundUpAndAreAtLeastOne() {
        val e = queue()
        for (i in 1..3) enroll(e, name = "m$i")
        t += 598_500
        assertEquals(2L, (enroll(e, name = "m4") as EnrollmentCreateResult.RateLimited).retryAfterSeconds)
        t += 1_499
        assertEquals(1L, (enroll(e, name = "m4") as EnrollmentCreateResult.RateLimited).retryAfterSeconds)
    }

    @Test fun expiryFreesPendingCapacityAndKeepsStatusVisible() {
        val e = queue()
        for (i in 1..3) enroll(e, name = "m$i")
        val id = pendingOf(e).first().id
        t += Enrollment.PENDING_TTL_MS - 1
        assertEquals(EnrollmentStatus.PENDING, e.status(id)?.status)
        t += 1
        assertEquals(EnrollmentStatus.EXPIRED, e.status(id)?.status)
        assertTrue(pendingOf(e).isEmpty())
        assertNull(e.status("no-such-id"))
        // Pending capacity is freed; the same source and name can enroll again.
        assertTrue(enroll(e, name = "m1") is EnrollmentCreateResult.Created)
        assertEquals(1, pendingOf(e).size)
    }

    @Test fun approvalDefaultsToMonitorAndWritesTheCapturedFields() {
        val e = queue()
        val created = (enroll(e, source = " 100.64.0.7 ") as EnrollmentCreateResult.Created).record
        t += 540_000
        val result = e.approve(created.id, whitelistDir = dir) as EnrollmentApproveResult.Approved
        assertEquals(EnrollmentStatus.APPROVED, result.record.status)
        assertEquals(DaemonRole.MONITOR, result.record.approvedRole)
        assertEquals(t, result.record.completedAtMs)
        assertEquals(DaemonRole.MONITOR, result.record.approvedRole)
        val entry = result.entry
        assertEquals("agent-1", entry.name)
        assertEquals("100.64.0.7", entry.ip)
        assertEquals(DaemonRole.MONITOR, entry.role)
        assertTrue(entry.enabled)
        assertEquals("agent-1.tailnet", entry.hostname)
        assertEquals("desk box", entry.note)
        assertEquals("2023-11-14T22:22:20Z", entry.created)
        assertEquals(entry, Whitelist.load(dir).getValue("agent-1"))
        assertTrue(pendingOf(e).isEmpty())
    }

    @Test fun approvalWithExplicitRoleIsRecorded() {
        val e = queue()
        val created = (enroll(e, name = "rule-box", role = DaemonRole.RULE) as EnrollmentCreateResult.Created).record
        val result = e.approve(created.id, role = DaemonRole.RULE, whitelistDir = dir) as EnrollmentApproveResult.Approved
        assertEquals(DaemonRole.RULE, result.record.approvedRole)
        assertEquals(DaemonRole.RULE, result.entry.role)
        assertEquals(DaemonRole.RULE, Whitelist.load(dir).getValue("rule-box").role)
    }

    @Test fun approvalNameOrIpRaceKeepsTheExistingFileAndTheRequestPending() {
        val e = queue()
        val created = (enroll(e, name = "agent-1", source = "100.64.0.7") as EnrollmentCreateResult.Created).record

        Whitelist.write(dir, entry(name = "agent-1", ip = "100.64.0.9"))
        val before = Files.readString(dir.resolve("agent-1"))
        assertEquals("name already whitelisted: agent-1", (e.approve(created.id, whitelistDir = dir) as EnrollmentApproveResult.Conflict).reason)
        assertEquals(before, Files.readString(dir.resolve("agent-1")))
        assertEquals(EnrollmentStatus.PENDING, e.status(created.id)?.status)

        Whitelist.remove(dir, "agent-1")
        Whitelist.write(dir, entry(name = "other", ip = "100.64.0.7"))
        val otherBefore = Files.readString(dir.resolve("other"))
        assertEquals("IP already whitelisted: 100.64.0.7", (e.approve(created.id, whitelistDir = dir) as EnrollmentApproveResult.Conflict).reason)
        assertEquals(otherBefore, Files.readString(dir.resolve("other")))
        assertEquals(EnrollmentStatus.PENDING, e.status(created.id)?.status)

        Whitelist.remove(dir, "other")
        assertTrue(e.approve(created.id, whitelistDir = dir) is EnrollmentApproveResult.Approved)
    }

    @Test fun failingApprovalWriterLeavesTheRequestPending() {
        val base = createTempDirectory("blocked")
        Files.writeString(base.resolve("f"), "x")
        val badDir = base.resolve("f").resolve("whitelist.d")
        val e = queue()
        val created = (enroll(e) as EnrollmentCreateResult.Created).record
        assertFailsWith<Exception> { e.approve(created.id, whitelistDir = badDir) }
        assertEquals(EnrollmentStatus.PENDING, e.status(created.id)?.status)
        assertTrue(e.approve(created.id, whitelistDir = dir) is EnrollmentApproveResult.Approved)
    }

    @Test fun secondTransitionIsRefused() {
        val e = queue()
        val created = (enroll(e) as EnrollmentCreateResult.Created).record
        assertTrue(e.approve(created.id, whitelistDir = dir) is EnrollmentApproveResult.Approved)
        assertEquals(EnrollmentApproveResult.NotFound, e.approve(created.id, whitelistDir = dir))
        assertNull(e.reject(created.id))
        assertEquals(EnrollmentApproveResult.NotFound, e.approve("no-such-id", whitelistDir = dir))
    }

    @Test fun rejectWritesNothingAndMarksRejected() {
        val e = queue()
        val created = (enroll(e) as EnrollmentCreateResult.Created).record
        val rejected = e.reject(created.id)!!
        assertEquals(EnrollmentStatus.REJECTED, rejected.status)
        assertEquals(t, rejected.completedAtMs)
        assertEquals(0L, Whitelist.fingerprintOf(dir))
        assertTrue(pendingOf(e).isEmpty())
        assertEquals(EnrollmentStatus.REJECTED, e.status(created.id)?.status)
    }

    @Test fun approvedAtMinute9IsPollableUntilMinute19() {
        val e = queue()
        val created = (enroll(e) as EnrollmentCreateResult.Created).record
        t += 540_000
        assertTrue(e.approve(created.id, whitelistDir = dir) is EnrollmentApproveResult.Approved)
        t += 600_000 - 1
        assertEquals(EnrollmentStatus.APPROVED, e.status(created.id)?.status)
        t += 1
        assertNull(e.status(created.id))
        assertEquals(EnrollmentApproveResult.NotFound, e.approve(created.id, whitelistDir = dir))
    }

    @Test fun expiredApprovalRaceLeavesThePendingRecordIntact() {
        val e = queue()
        val created = (enroll(e) as EnrollmentCreateResult.Created).record
        t += Enrollment.PENDING_TTL_MS
        assertEquals(EnrollmentStatus.EXPIRED, e.status(created.id)?.status)
        assertEquals(EnrollmentApproveResult.NotFound, e.approve(created.id, whitelistDir = dir))
        assertNull(e.reject(created.id))
        assertEquals(0L, Whitelist.fingerprintOf(dir))
    }
}
