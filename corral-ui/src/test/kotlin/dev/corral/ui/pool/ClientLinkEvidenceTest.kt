package dev.corral.ui.pool

import dev.corral.Device
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.UpdateInfo
import dev.corral.UpdateState
import dev.corral.ui.AvdStatus
import dev.corral.ui.Capabilities
import dev.corral.ui.CorralApi
import dev.corral.ui.app.AppIntent
import dev.corral.ui.app.AppViewModel
import dev.corral.ui.app.Role
import dev.corral.ui.app.RoleSource
import dev.corral.ui.data.ClientLinkCopy
import dev.corral.ui.data.ClientLinkKey
import dev.corral.ui.data.ClientLinkSource
import dev.corral.ui.data.ClientRecordWriter
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.DoctorResponse
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.PROBE_TIMEOUT_MS
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.ProbeOutcome
import dev.corral.ui.data.PutConfigResponse
import dev.corral.ui.data.RecordFact
import dev.corral.ui.data.UiPrefs
import dev.corral.ui.data.probeDaemon
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Acceptance evidence for the QA gate: the serialization of concurrent gathers, the configured
 * probe bound, the read-only character of Re-check and the client-link applicability branch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClientLinkEvidenceTest {

    /** Every daemon call is recorded by name, so a mutating request cannot hide behind a fake. */
    private class RecordingApi(var statusHangs: Boolean = false) : CorralApi {
        val calls = mutableListOf<String>()
        var statusCalls = 0

        override suspend fun status(): StatusResponse {
            calls += "status"; statusCalls++
            if (statusHangs) awaitCancellation()
            return StatusResponse(emptyList(), "/adb", version = "0.1.9")
        }

        override suspend fun devices(): List<Device> { calls += "devices"; return emptyList() }
        override suspend fun queue(): List<QueueEntry> { calls += "queue"; return emptyList() }
        override suspend fun screenshot(serial: String): ByteArray { calls += "screenshot"; return byteArrayOf(1) }
        override suspend fun forceFree(serial: String) { calls += "forceFree" }
        override suspend fun config(): ConfigResponse {
            calls += "config"
            return ConfigResponse(emptyList(), ConfigRules(), "", "")
        }
        override suspend fun putConfig(settings: Map<String, String>, rules: ConfigRules?): Result<PutConfigResponse> {
            calls += "putConfig"
            return Result.failure(IllegalStateException("Re-check must never write config"))
        }
        override suspend fun update(force: Boolean): UpdateInfo {
            calls += "update"
            return UpdateInfo(currentVersion = "", state = UpdateState.DISABLED)
        }
        override suspend fun doctor(): DoctorResponse { calls += "doctor"; return DoctorResponse("/adb", emptyList()) }
        override suspend fun emulators(): List<AvdStatus> { calls += "emulators"; return emptyList() }
        override suspend fun emulatorStart(avd: String) { calls += "emulatorStart" }
        override suspend fun emulatorStop(avd: String, force: Boolean) { calls += "emulatorStop" }
        override fun events(): Flow<String> { calls += "events"; return flow { } }
        override fun capabilities(): Capabilities = Capabilities(true, daemonHost = true)
    }

    private class RecordingRecord : ClientRecordWriter {
        val writes = mutableListOf<Pair<String, String>>()
        override fun write(url: String, socket: String): Result<Unit> {
            writes += url to socket
            return Result.success(Unit)
        }
    }

    private fun TestScope.newPool(
        api: CorralApi,
        clientLinkSource: ClientLinkSource? = null,
        daemonLinkProbe: (suspend (CorralApi) -> ProbeOutcome)? = null,
        recordFact: () -> RecordFact = { RecordFact.Absent },
        urlSource: LinkSource = LinkSource.DEFAULT,
        record: ClientRecordWriter = RecordingRecord(),
        role: Role = Role.HOST,
    ): PoolViewModel {
        val app = AppViewModel(
            { _, _, _ -> api },
            UiPrefs(createTempDirectory("clientlink").resolve("ui.conf")),
            Prefs(),
            "http://x",
            "corral-ui",
            urlSource,
            backgroundScope,
            clock = { testScheduler.currentTime },
            record = record,
        )
        app.onIntent(AppIntent.SetRole(role, RoleSource.DAEMON_CAPABILITY))
        return PoolViewModel(
            { api }, app, backgroundScope,
            clientLinkSource = clientLinkSource,
            daemonLinkProbe = daemonLinkProbe,
            recordFact = recordFact,
            clock = { testScheduler.currentTime },
        )
    }

    private val doctorOk = ClientLinkSource { Result.success("adb server: ok (127.0.0.1:15037, version 41)") }

    /**
     * Commit 6116329 put the local gather behind a mutex. Two Re-checks in flight must not run
     * `corral doctor` or the daemon probe twice; once the first gather finishes, Re-check works.
     */
    @Test fun aSecondGatherWhileOneRunsDoesNotProbeOrReadTwice() = runTest {
        val api = RecordingApi()
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        var probes = 0
        val source = ClientLinkSource { reads++; Result.success("adb server: ok (127.0.0.1:15037, version 41)") }
        val probe: suspend (CorralApi) -> ProbeOutcome = {
            probes++
            it.status()
            gate.await()
            ProbeOutcome.DaemonOk("0.1.9")
        }
        val pool = newPool(
            api,
            clientLinkSource = source,
            daemonLinkProbe = probe,
            recordFact = { RecordFact.Usable("lab:8798") },
            urlSource = LinkSource.RECORD,
        )

        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent() // holds the lock, parked at the gate
        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent() // the second gather finds it taken

        assertEquals(1, reads, "the running gather's corral doctor run is not repeated")
        assertEquals(1, probes, "the running gather's daemon probe is not repeated")
        assertEquals(1, api.statusCalls, "the bounded probe reaches the daemon exactly once")

        gate.complete(Unit); runCurrent()
        assertNotNull(pool.state.value.clientLink)
        assertEquals(1, reads, "the second gather was skipped, not queued behind the first")
        assertEquals(1, probes, "a queued repeat would have probed the daemon again")

        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent()
        assertEquals(2, reads, "after the first gather settles, Re-check gathers again")
        assertEquals(2, probes)
    }

    /**
     * The `~1 s` bound comes from `CorralModules`' `probeTimeoutMs` (default `PROBE_TIMEOUT_MS`) and
     * must reach `probeDaemon`: the wait expires at 1000 ms of probe time, not sooner.
     */
    @Test fun theOneSecondBoundFromCorralModulesReachesTheDaemonProbe() = runTest {
        assertEquals(1_000L, PROBE_TIMEOUT_MS, "the shipped working default stays ~1 s")

        val modules = Path.of("src/main/kotlin/dev/corral/ui/di/CorralModules.kt").toFile().readText()
        assertTrue(
            modules.contains("probeTimeoutMs: Long = PROBE_TIMEOUT_MS"),
            "the module's config default is the shipped ~1 s, not a second literal",
        )
        assertTrue(
            modules.contains("probeDaemon(it, probeTimeoutMs)"),
            "the pool's daemon-link probe is handed the configured bound",
        )

        val api = RecordingApi(statusHangs = true)
        val pool = newPool(
            api,
            clientLinkSource = doctorOk,
            daemonLinkProbe = { probeDaemon(it, PROBE_TIMEOUT_MS) },
            recordFact = { RecordFact.Usable("lab:8798") },
            urlSource = LinkSource.RECORD,
        )

        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent()
        advanceTimeBy(999); runCurrent()
        assertTrue(pool.state.value.clientLinkChecking, "the gather is still inside the bounded wait")
        assertNull(pool.state.value.clientLink, "the probe has not given up before the configured 1 s")

        advanceTimeBy(1); runCurrent()
        val snapshot = assertNotNull(pool.state.value.clientLink, "the configured bound expired")
        assertTrue(
            snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_TIMEOUT },
            "the daemon line is the timeout verdict, produced by the 1 s bound",
        )
        assertFalse(pool.state.value.clientLinkChecking)
        assertEquals(1, api.statusCalls)
    }

    /** Re-check is read-only by construction: one bounded status read, the doctor GET, nothing else. */
    @Test fun reCheckMakesNoMutatingCall() = runTest {
        val api = RecordingApi()
        val record = RecordingRecord()
        val pool = newPool(
            api,
            clientLinkSource = doctorOk,
            daemonLinkProbe = { probeDaemon(it) },
            recordFact = { RecordFact.Usable("lab:8798") },
            urlSource = LinkSource.RECORD,
            record = record,
        )

        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent()

        assertEquals(
            setOf("status", "doctor"),
            api.calls.toSet(),
            "Re-check reads the daemon link and the doctor only",
        )
        assertEquals(
            listOf("status", "doctor"),
            api.calls,
            "each read happens once and no second call of any kind is made",
        )
        assertTrue(record.writes.isEmpty(), "Re-check never writes the link record")
    }

    /** A recordless link on a non-default source is an agent machine, not a plain host install. */
    @Test fun aRecordlessNonDefaultSourceTurnsTheClientLinkSurfaceOn() = runTest {
        val off = newPool(
            RecordingApi(),
            clientLinkSource = doctorOk,
            recordFact = { RecordFact.Absent },
            urlSource = LinkSource.DEFAULT,
        )
        off.onIntent(PoolIntent.RefreshDoctor); runCurrent()
        assertNull(off.state.value.clientLink, "no record and the default URL is a plain host install")

        for (source in listOf(LinkSource.ENV, LinkSource.ARG, LinkSource.PREFS)) {
            val on = newPool(
                RecordingApi(),
                clientLinkSource = doctorOk,
                recordFact = { RecordFact.Absent },
                urlSource = source,
            )
            on.onIntent(PoolIntent.RefreshDoctor); runCurrent()
            val snapshot = assertNotNull(on.state.value.clientLink, "a recordless $source link is an agent machine")
            assertTrue(snapshot.available)
            assertTrue(
                snapshot.lines.none { it.key == ClientLinkKey.RECORD },
                "no record file means no record fact to report",
            )
            assertTrue(
                snapshot.lines.any { it.key == ClientLinkKey.SOCKET_REACH },
                "the shipped doctor's socket verdict still renders",
            )
        }
    }
}
