package dev.corral

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LeaseManagerTest {
    private var now = 1000L

    private fun freshMgr() = LeaseManager(
        devices = { listOf(Device("dev1", "device"), Device("dev2", "device")) },
        db = null, clock = { now })

    /** A PID that was real and is now gone: the liveness signal a dead local holder leaves behind. */
    private fun deadPid(): Long {
        val java = ProcessHandle.current().info().command().orElse("java")
        val p = ProcessBuilder(java, "-version").start()
        p.waitFor()
        return p.pid()
    }

    @Test fun concurrentClaimsSingleWinner() = runBlocking(Dispatchers.Default) {
        val mgr = freshMgr()
        val start = CountDownLatch(1)
        val results = (1..50).map { i ->
            async {
                start.await()
                runCatching { mgr.claim("dev1", "agent$i") }.getOrNull()
            }
        }
        start.countDown()
        val winners = results.awaitAll().count { it != null }
        assertEquals(1, winners)
    }

    @Test fun expiredLeaseReclaimed() = runTest {
        val mgr = freshMgr()
        mgr.claim("dev1", "agentA", ttl = 10)
        now += 11
        assertEquals("dev1", mgr.claim("dev1", "agentB")?.serial)
    }

    @Test fun deadPidReclaimedInstantly() = runTest {
        val mgr = freshMgr()
        val pid = ProcessHandle.current().pid()
        mgr.claim("dev1", "agentA", pid = pid, ttl = 99999)
        assertTrue(runCatching { mgr.claim("dev1", "agentB") }.exceptionOrNull() is LeaseBusyException)
        val java = ProcessHandle.current().info().command().orElse("java")
        val p = ProcessBuilder(java, "-version").start(); p.waitFor()
        val deadPid = p.pid()
        mgr.free("dev1", "agentA", force = true)
        mgr.claim("dev1", "agentA2", pid = deadPid, ttl = 99999)
        assertEquals("dev1", mgr.claim("dev1", "agentB")?.serial)
    }

    // Review 54 §5: a remote claimant's PID is invisible to this daemon, so it must not be looked up
    // as a liveness signal. The lease lives until its TTL; the same dead PID on THIS host still dies.
    @Test fun remoteLeaseWithAnUnknownPidIsNotReclaimed() = runTest {
        val mgr = LeaseManager({ listOf(Device("dev1", "device")) }, null, { now }, hostId = "daemon-host")
        mgr.claim("dev1", "remote", pid = deadPid(), ttl = 100, hostId = "device-host")
        assertTrue(runCatching { mgr.claim("dev1", "agentB") }.exceptionOrNull() is LeaseBusyException,
            "a remote PID that does not exist here must not free the lease")
        now += 101
        assertEquals("dev1", mgr.claim("dev1", "agentB")?.serial, "the TTL still bounds a remote lease")
    }

    @Test fun localLeaseWithADeadPidIsStillReclaimed() = runTest {
        val mgr = LeaseManager({ listOf(Device("dev1", "device")) }, null, { now }, hostId = "daemon-host")
        mgr.claim("dev1", "local", pid = deadPid(), ttl = 99999, hostId = "daemon-host")
        assertEquals("dev1", mgr.claim("dev1", "agentB")?.serial)
    }

    // Review 55 E: the short device-host TTL plus renewal. A foreign lease with no renewal expires
    // within the short hold; a renewal before it lapses keeps the device, and the same TTL bounds it
    // after the renewals stop (the SIGKILLed remote CLI's honest end).
    @Test fun aShortRemoteHoldExpiresUnlessRenewed() = runTest {
        val mgr = LeaseManager({ listOf(Device("dev1", "device")) }, null, { now }, hostId = "daemon-host")
        mgr.claim("dev1", "remote", pid = 0, ttl = 300, hostId = "device-host")
        now += 200
        mgr.renew("dev1", "remote", ttl = 300)
        now += 200   // 400 s after the claim, 200 s after the renewal: still held
        assertTrue(runCatching { mgr.claim("dev1", "agentB") }.exceptionOrNull() is LeaseBusyException)
        now += 101   // 501 s after the claim, 301 s after the last renewal: expired
        assertEquals("dev1", mgr.claim("dev1", "agentB")?.serial)
    }

    @Test fun remoteTicketWithAnUnknownPidSurvivesSweep() = runTest {
        val mgr = LeaseManager({ listOf(Device("dev2", "device")) }, null, { now }, hostId = "daemon-host")
        mgr.enqueue(Selector(serial = "dev2"), "remote", deadPid(), ttl = 100, waitSeconds = 100,
            hostId = "device-host")
        mgr.sweep()
        assertEquals(1, mgr.queueSnapshot().size)
    }

    @Test fun localTicketWithADeadPidIsDroppedBySweep() = runTest {
        val mgr = LeaseManager({ listOf(Device("dev2", "device")) }, null, { now }, hostId = "daemon-host")
        mgr.enqueue(Selector(serial = "dev2"), "local", deadPid(), ttl = 100, waitSeconds = 100,
            hostId = "daemon-host")
        mgr.sweep()
        assertTrue(mgr.queueSnapshot().isEmpty())
    }

    @Test fun freeRefusesForeigner() = runTest {
        val mgr = freshMgr()
        mgr.claim("dev1", "agentA")
        val e = runCatching { mgr.free("dev1", "agentB") }.exceptionOrNull()!!
        assertTrue(e is IllegalStateException && "not yours" in e.message!!)
        assertTrue("force=true" !in e.message!!, e.message!!)
        assertTrue("force-freed from the console" in e.message!!, e.message!!)
        mgr.free("dev1", "agentB", force = true)
    }

    @Test fun checkAllowsOnlyLiveOwner() = runTest {
        val mgr = freshMgr()
        val serial = mgr.claim("dev1", "agentA")!!.serial
        assertTrue(mgr.check(serial, "agentA").allowed)
        assertFalse(mgr.check(serial, "agentB").allowed)
        assertFalse(mgr.check("unknown", "agentA").allowed)
    }

    @Test fun claimBusyReportsOwnerAndTtl() = runTest {
        val mgr = freshMgr()
        mgr.claim("dev1", "agentA", ttl = 100)
        val e = runCatching { mgr.claim("dev1", "agentB") }.exceptionOrNull()!!
        assertTrue(e is LeaseBusyException && e.busy.single().owner == "agentA")
    }

    @Test fun unknownSerialRejected() = runTest {
        val mgr = freshMgr()
        assertNull(mgr.claim("nope", "agentA"))
    }

    @Test fun renewExtendsTtlForOwner() = runTest {
        val mgr = freshMgr()
        mgr.claim("dev1", "agentA", ttl = 10)
        now += 5
        val renewed = mgr.renew("dev1", "agentA", ttl = 100)
        assertEquals(now + 100, renewed.expiresAt)
        assertTrue(mgr.check("dev1", "agentA").allowed)
    }

    @Test fun renewRefusesForeigner() = runTest {
        val mgr = freshMgr()
        mgr.claim("dev1", "agentA")
        val e = runCatching { mgr.renew("dev1", "agentB") }.exceptionOrNull()!!
        assertTrue(e is IllegalStateException)
    }

    // Row 42 (review 46 §2): the CLI reports the command it started, so a SIGKILLed CLI's lease
    // lives while that command does, and frees once both are gone. Real pids, killed for real.
    @Test fun liveRegisteredChildPidKeepsALeaseWhoseCliIsGone() = runTest {
        val mgr = freshMgr()
        val cli = ProcessBuilder("sh", "-c", "exec sleep 300").start()
        val child = ProcessBuilder("sh", "-c", "exec sleep 300").start()
        mgr.claim("dev1", "agentA", pid = cli.pid(), ttl = 99999)
        mgr.renew("dev1", "agentA", pids = listOf(child.pid()))
        cli.destroyForcibly(); cli.waitFor()                       // the CLI is SIGKILLed; its child is not
        assertTrue(runCatching { mgr.claim("dev1", "agentB") }.exceptionOrNull() is LeaseBusyException,
            "a live registered pid must keep the CLI's lease")
        assertEquals(listOf(child.pid()), mgr.snapshot["dev1"]!!.pids)
        child.destroyForcibly(); child.waitFor()
    }

    @Test fun leaseFreedWhenTheCliPidAndEveryRegisteredPidAreGone() = runTest {
        val mgr = freshMgr()
        val cli = ProcessBuilder("sh", "-c", "exec sleep 300").start()
        val child = ProcessBuilder("sh", "-c", "exec sleep 300").start()
        mgr.claim("dev1", "agentA", pid = cli.pid(), ttl = 99999)
        mgr.renew("dev1", "agentA", pids = listOf(child.pid()))
        cli.destroyForcibly(); child.destroyForcibly(); cli.waitFor(); child.waitFor()
        assertEquals("dev1", mgr.claim("dev1", "agentB")?.serial)
    }

    @Test fun renewWithoutPidsLeavesTheRegisteredOnesAlone() = runTest {
        val mgr = freshMgr()
        val child = ProcessHandle.current().pid()
        mgr.claim("dev1", "agentA", pid = child, ttl = 10)
        mgr.renew("dev1", "agentA", pids = listOf(child))
        assertEquals(listOf(child), mgr.renew("dev1", "agentA", ttl = 20).pids)
    }

    @Test fun sweepRemovesExpiredKeepsLive() = runTest {
        val mgr = freshMgr()
        mgr.claim("dev1", "agentA", ttl = 10)
        mgr.claim("dev2", "agentB", ttl = 100)
        now += 11
        mgr.sweep()
        assertNull(mgr.snapshot["dev1"])
        assertEquals("agentB", mgr.snapshot["dev2"]?.owner)
    }

    @Test fun emulatorLeaseIsDroppedWhenItsSerialLeavesThePool() = runTest {
        var pool = listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
        val mgr = LeaseManager({ pool }, null, { now })
        mgr.claim("emulator-5554", "agentA", ttl = 99999)
        pool = listOf(Device("emulator-5556", "device", avd = "SmallAVD", booted = true))
        mgr.sweep()
        assertNull(mgr.snapshot["emulator-5554"])
    }

    @Test fun emulatorLeaseSurvivesSweepWhileThePoolIsEmpty() = runTest {
        var pool = listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
        val mgr = LeaseManager({ pool }, null, { now })
        mgr.claim("emulator-5554", "agentA", ttl = 99999)
        pool = emptyList()                    // daemon restart: no track-devices frame yet
        mgr.sweep()
        assertEquals("agentA", mgr.snapshot["emulator-5554"]?.owner)
    }

    @Test fun reusedEmulatorSerialIsFreeToClaimAgain() = runTest {
        var pool = listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
        val mgr = LeaseManager({ pool }, null, { now })
        mgr.claim("emulator-5554", "agentA", ttl = 99999)
        pool = listOf(Device("emulator-5556", "device", avd = "OtherAVD", booted = true)); mgr.sweep()
        pool = listOf(Device("emulator-5554", "device", avd = "SmallAVD", booted = true))
        assertEquals("agentB", mgr.claim("emulator-5554", "agentB")?.owner)
    }

    @Test fun physicalAndWifiLeasesSurviveAReplug() = runTest {
        var pool = listOf(Device("R58M123", "device"), Device("192.168.0.5:5555", "device"))
        val mgr = LeaseManager({ pool }, null, { now })
        mgr.claim("R58M123", "agentA", ttl = 99999)
        mgr.claim("192.168.0.5:5555", "agentB", ttl = 99999)
        pool = emptyList()
        mgr.sweep()
        assertEquals("agentA", mgr.snapshot["R58M123"]?.owner)
        assertEquals("agentB", mgr.snapshot["192.168.0.5:5555"]?.owner)
    }

    @Test fun recoverPersistedKeepsOnlyLive() = runTest {
        val db = Db(createTempDirectory("corral").resolve("leases.db"))
        db.upsertLease(Lease("dev1", "agentA", expiresAt = now + 100))
        db.upsertLease(Lease("dev2", "agentB", expiresAt = now - 1))
        val mgr = LeaseManager(
            devices = { listOf(Device("dev1", "device"), Device("dev2", "device")) },
            db = db, clock = { now })
        mgr.recoverPersisted()
        assertEquals(setOf("dev1"), mgr.snapshot.keys)
    }

    @Test fun sameOwnerReclaimIsRefused() = runTest {
        val mgr = freshMgr()
        mgr.claim("dev1", "agentA")
        assertFailsWith<LeaseBusyException> { mgr.claim("dev1", "agentA") }
    }

    @Test fun claimAnyPicksFirstFreeThenReportsBusy() = runTest {
        val mgr = freshMgr()
        assertEquals("dev1", mgr.claimAny("agentA")?.serial)
        assertEquals("dev2", mgr.claimAny("agentB")?.serial)
        val e = runCatching { mgr.claimAny("agentC") }.exceptionOrNull()!!
        assertTrue(e is LeaseBusyException)
    }

    @Test fun busyErrorNamesBootingEmulators() = runTest {
        val mgr = LeaseManager({ listOf(Device("emulator-5554", "device", booted = false)) }, null, { now })
        val e = runCatching { mgr.requestClaim(Selector(transport = "emulator"), "A") }.exceptionOrNull()!!
        assertTrue(e is LeaseBusyException)
        assertTrue("booting" in e.message!!, "must name booting: ${e.message}")
        assertTrue("corral wait --type emulator" in e.message!!, "must teach the remedy: ${e.message}")
    }

    @Test fun busyErrorNamesBootingBesideALeasedEmulator() = runTest {
        val pool = listOf(Device("emulator-5554", "device", booted = true),
                          Device("emulator-5556", "device", booted = false))
        val mgr = LeaseManager({ pool }, null, { now })
        mgr.claim("emulator-5554", "A", ttl = 99999)
        val e = runCatching { mgr.requestClaim(Selector(transport = "emulator"), "B") }.exceptionOrNull()!!
        assertTrue(e is LeaseBusyException)
        assertEquals(1, e.booting)
        assertTrue("booting" in e.message!!, "must name booting beside a lease: ${e.message}")
        assertTrue("corral wait --type emulator" in e.message!!, "must teach the remedy: ${e.message}")
    }
}
