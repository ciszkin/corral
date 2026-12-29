package dev.corral.ui.app

import dev.corral.Device
import dev.corral.EventFrame
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.corralJson
import dev.corral.ui.AvdStatus
import dev.corral.ui.Capabilities
import dev.corral.ui.CorralApi
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.ClientRecordWriter
import dev.corral.ui.data.DoctorResponse
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.ProbeOutcome
import dev.corral.ui.data.PutConfigResponse
import dev.corral.ui.data.UiPrefs
import dev.corral.ui.theme.ThemeMode
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {

    private class FakeApi : CorralApi {
        var failEvents = false
        var frameThenDrop: String? = null
        var attempts = 0
        var closed = false
        private val frames = MutableSharedFlow<String>(replay = 64, extraBufferCapacity = 64)
        var caps: Capabilities = Capabilities(true)
        var statusResult: (suspend () -> StatusResponse)? = null

        fun send(frame: String) { frames.tryEmit(frame) }

        override suspend fun status(): StatusResponse = statusResult?.invoke() ?: error("unused")
        override suspend fun devices(): List<Device> = error("unused")
        override suspend fun queue(): List<QueueEntry> = error("unused")
        override suspend fun screenshot(serial: String): ByteArray = error("unused")
        override suspend fun forceFree(serial: String) = error("unused")
        override suspend fun config(): ConfigResponse = error("unused")
        override suspend fun putConfig(settings: Map<String, String>, rules: ConfigRules?): Result<PutConfigResponse> =
            error("unused")
        override suspend fun doctor(): DoctorResponse = error("unused")
        override suspend fun emulators(): List<AvdStatus> = error("unused")
        override suspend fun emulatorStart(avd: String) = error("unused")
        override suspend fun emulatorStop(avd: String, force: Boolean) = error("unused")
        override fun events(): Flow<String> {
            val drop = frameThenDrop
            return when {
                failEvents -> flow<String> { error("disconnected") }
                drop != null -> flow {
                    attempts++
                    emit(drop)
                    throw RuntimeException("dropped")
                }
                else -> frames
            }
        }
        override fun capabilities(): Capabilities = caps
        override fun close() { closed = true }
    }

    private val hello = EventFrame("hello", listOf("devices", "queue"), 0)

    private fun TestScope.newVm(
        factory: (String, String, String) -> CorralApi = { _, _, _ -> FakeApi() },
        prefs: Prefs = Prefs(),
        store: UiPrefs = tmpPrefs(),
        url: String = prefs.url,
        owner: String = prefs.owner,
        source: LinkSource = LinkSource.DEFAULT,
        role: Role = Role.HOST,
        roleOverride: Role? = null,
        record: ClientRecordWriter = RecordingRecord(),
        env: Map<String, String> = emptyMap(),
        probeTimeoutMs: Long = 1_000L,
        socketConnect: (String, Int, Int) -> Boolean = { _, _, _ -> false },
        initialToken: String = "",
    ) = AppViewModel(
        apiFactory = factory,
        prefsStore = store,
        initial = prefs,
        initialUrl = url,
        initialOwner = owner,
        initialSource = source,
        vmScope = backgroundScope,
        clock = { testScheduler.currentTime },
        roleOverride = roleOverride,
        record = record,
        env = env,
        probeTimeoutMs = probeTimeoutMs,
        socketConnect = socketConnect,
        initialToken = initialToken,
    ).also {
        // The pre-row-104 suites describe a fully capable local console; state that role explicitly
        // now that a fresh session is MONITOR until a daemon advertises authority (as PoolViewModelTest
        // does). Role-resolution tests still call start(), which recomputes it.
        it.onIntent(AppIntent.SetRole(role, RoleSource.DAEMON_CAPABILITY))
    }

    private fun tmpPrefs() = UiPrefs(createTempDirectory("appvm").resolve("ui.conf"))

    private class RecordingRecord(
        private val trace: MutableList<String>? = null,
    ) : ClientRecordWriter {
        val calls = mutableListOf<Pair<String, String>>()
        var failure: String? = null

        override fun write(url: String, socket: String): Result<Unit> {
            calls += url to socket
            trace?.add("record")
            return failure?.let { Result.failure(IllegalStateException(it)) } ?: Result.success(Unit)
        }
    }

    private class TracingPrefs(
        path: Path,
        private val trace: MutableList<String>,
        private val fail: Boolean = false,
    ) : UiPrefs(path) {
        override fun save(p: Prefs) {
            trace += "ui.conf"
            if (fail) error("disk full")
            super.save(p)
        }
    }

    @Test fun initialStateReflectsStoredPrefs() = runTest {
        val vm = newVm(prefs = Prefs(themeMode = ThemeMode.DARK, url = "http://host:1"))
        assertTrue(vm.state.value.useDark)
        assertEquals("http://host:1", vm.state.value.prefs.url)
        assertEquals("http://host:1", vm.state.value.url)
    }

    @Test fun helloMarksConnectedAndRecordsSeq() = runTest {
        val vm = newVm()
        vm.onIntent(AppIntent.Frame(hello.copy(seq = 3)))
        assertEquals(Connection.Connected(3), vm.state.value.connection)
        assertEquals(3L, vm.state.value.seq)
    }

    @Test fun unknownFrameTypeIsIgnored() = runTest {
        val vm = newVm()
        vm.onIntent(AppIntent.Frame(hello))
        vm.onIntent(AppIntent.Frame(EventFrame("lease.acquired", seq = 1)))
        assertEquals(Connection.Connected(0), vm.state.value.connection)
        assertEquals(0L, vm.state.value.seq)
    }

    @Test fun lastUpdatedMsTracksFrames() = runTest {
        val vm = newVm()
        advanceTimeBy(5_000)
        vm.onIntent(AppIntent.Frame(hello.copy(seq = 3)))
        assertEquals(5_000L, vm.state.value.lastUpdatedMs)
    }

    @Test fun seqGapEmitsSyntheticRefetchBeforeTheFrame() = runTest {
        val vm = newVm()
        val first = hello.copy(seq = 3)
        val changed = EventFrame("state.changed", listOf("devices"), 9)
        vm.onIntent(AppIntent.Frame(first))
        vm.onIntent(AppIntent.Frame(changed))
        assertEquals(
            listOf(first, EventFrame("state.changed", emptyList(), 9), changed),
            vm.frames.take(3).toList(),
        )
    }

    @Test fun sameSeqReplayIsNotAGap() = runTest {
        val vm = newVm()
        val changed = EventFrame("state.changed", listOf("queue"), 3)
        vm.onIntent(AppIntent.Frame(hello.copy(seq = 3)))
        vm.onIntent(AppIntent.Frame(changed))
        assertEquals(listOf(hello.copy(seq = 3), changed), vm.frames.take(2).toList())
    }

    @Test fun droppedEventsReconnectAfterBackoff() = runTest {
        val api = FakeApi().apply { failEvents = true }
        val vm = newVm(factory = { _, _, _ -> api })
        vm.start(); runCurrent()
        assertTrue(vm.state.value.connection is Connection.Disconnected)
        api.failEvents = false
        api.send(corralJson.encodeToString(hello))
        advanceTimeBy(1000); runCurrent()
        assertTrue(vm.state.value.connection is Connection.Connected)
    }

    @Test fun frameThenDropResetsBackoffOnEveryFrame() = runTest {
        val api = FakeApi().apply { frameThenDrop = corralJson.encodeToString(hello) }
        val vm = newVm(factory = { _, _, _ -> api })
        vm.start(); runCurrent()
        assertEquals(1, api.attempts)
        advanceTimeBy(1000); runCurrent()
        assertEquals(2, api.attempts)
        advanceTimeBy(1000); runCurrent()
        assertEquals(3, api.attempts)
    }

    @Test fun connectRebuildsTheClientAndReconnects() = runTest {
        val first = FakeApi().apply { caps = Capabilities(true, daemonHost = true) }
        val second = FakeApi().apply { caps = Capabilities(true, daemonHost = true) }
        val requested = mutableListOf<Pair<String, String>>()
        val factory: (String, String, String) -> CorralApi = { url, owner, _ ->
            requested += url to owner
            if (url == "http://new") second else first
        }
        val vm = newVm(factory, url = "http://old", owner = "owner1")
        vm.start(); runCurrent()
        first.send(corralJson.encodeToString(hello))
        runCurrent()
        assertEquals(Connection.Connected(0), vm.state.value.connection)

        vm.onIntent(AppIntent.Connect("http://new", "owner2")); runCurrent()
        assertEquals("http://new", vm.state.value.url)
        assertEquals("owner2", vm.state.value.prefs.owner)
        assertEquals(listOf("http://old", "http://new"), requested.map { it.first })
        assertEquals(Connection.Connecting, vm.state.value.connection)
        assertTrue(first.closed)
        assertFalse(second.closed)

        first.send(corralJson.encodeToString(hello.copy(seq = 99)))
        runCurrent()
        assertEquals(Connection.Connecting, vm.state.value.connection)

        second.send(corralJson.encodeToString(hello.copy(seq = 5)))
        runCurrent()
        assertEquals(Connection.Connected(5), vm.state.value.connection)
        assertEquals(5L, vm.state.value.seq)
    }

    @Test fun connectResetsSeqSoTheNewStreamIsNotAGap() = runTest {
        val first = FakeApi().apply { caps = Capabilities(true, daemonHost = true) }
        val second = FakeApi().apply { caps = Capabilities(true, daemonHost = true) }
        val factory: (String, String, String) -> CorralApi = { url, _, _ ->
            if (url == "http://new") second else first
        }
        val vm = newVm(factory, url = "http://old", owner = "owner1")
        vm.start(); runCurrent()
        first.send(corralJson.encodeToString(hello))
        runCurrent()

        vm.onIntent(AppIntent.Connect("http://new", "owner2")); runCurrent()
        second.send(corralJson.encodeToString(EventFrame("state.changed", listOf("devices"), 5)))
        runCurrent()
        assertEquals(Connection.Connected(5), vm.state.value.connection)
        assertEquals(
            listOf(hello, EventFrame("state.changed", listOf("devices"), 5)),
            vm.frames.take(2).toList(),
        )
    }

    @Test fun theDemoLabelArrivesOnTheHelloFrameAndLeavesWithTheSocket() = runTest {
        val vm = newVm()
        assertFalse(vm.state.value.demo, "a console starts assuming a real pool")
        vm.onIntent(AppIntent.Frame(hello.copy(demo = true)))
        assertTrue(vm.state.value.demo, "the hello frame is the first thing the console reads (D9)")
        vm.onIntent(AppIntent.SocketClosed)
        assertFalse(vm.state.value.demo, "a stale DEMO banner would be a worse lie than none")
    }

    @Test fun theStatusPollAlsoCarriesTheDemoFlagForAClientThatOnlyPolls() = runTest {
        val vm = newVm()
        vm.onDaemonStatus("1.2.3", demo = true)
        assertEquals("1.2.3", vm.state.value.daemonVersion)
        assertTrue(vm.state.value.demo)
        vm.onDaemonStatus("1.2.3", demo = false)
        assertFalse(vm.state.value.demo)
    }

    @Test fun daemonVersionStartsEmptyAndIsSetFromTheStatusPoll() = runTest {
        val vm = newVm()
        assertEquals("", vm.state.value.daemonVersion)
        vm.onDaemonStatus("1.2.3", demo = false)
        assertEquals("1.2.3", vm.state.value.daemonVersion)
    }

    @Test fun daemonVersionIsClearedWhenTheSocketDrops() = runTest {
        val vm = newVm()
        vm.onDaemonStatus("1.2.3", demo = false)
        vm.onIntent(AppIntent.SocketClosed)
        assertEquals("", vm.state.value.daemonVersion)
    }

    @Test fun theAccessTokenIsSessionOnlyAndNeverWrittenToUiConf() = runTest {
        val path = createTempDirectory("token").resolve("ui.conf")
        val store = UiPrefs(path)
        val vm = newVm(store = store)
        vm.onIntent(AppIntent.Connect("http://127.0.0.1:8798", "ui-owner", token = "super-secret-token"))
        testScheduler.advanceUntilIdle()
        val text = java.nio.file.Files.readString(path)
        assertFalse(text.contains("super-secret-token"), "the bearer must never be persisted: $text")
    }

    @Test fun reconnectingClearsTheDaemonVersion() = runTest {
        val vm = newVm()
        vm.onDaemonStatus("1.2.3", demo = false)
        vm.onIntent(AppIntent.Connect("http://new", "owner2"))
        assertEquals("", vm.state.value.daemonVersion)
    }

    @Test fun openingTheSocketClearsTheDaemonVersion() = runTest {
        val vm = newVm()
        vm.onDaemonStatus("1.2.3", demo = false)
        vm.onIntent(AppIntent.SocketOpened)
        assertEquals("", vm.state.value.daemonVersion)
    }

    @Test fun setThemePersistsAndUpdatesUseDark() = runTest {
        val store = tmpPrefs()
        val vm = newVm(store = store)
        vm.onIntent(AppIntent.SetTheme(ThemeMode.DARK))
        assertTrue(vm.state.value.useDark)
        assertEquals(ThemeMode.DARK, store.load().themeMode)
        vm.onIntent(AppIntent.SetTheme(ThemeMode.LIGHT))
        assertFalse(vm.state.value.useDark)
        assertEquals(ThemeMode.LIGHT, store.load().themeMode)
    }

    @Test fun setScrcpyPersists() = runTest {
        val store = tmpPrefs()
        val vm = newVm(store = store)
        vm.onIntent(AppIntent.SetScrcpy("/opt/scrcpy"))
        assertEquals("/opt/scrcpy", vm.state.value.prefs.scrcpyPath)
        assertEquals("/opt/scrcpy", store.load().scrcpyPath)
    }

    @Test fun initialSourceIsExposedInState() = runTest {
        val vm = newVm(source = LinkSource.RECORD)
        assertEquals(LinkSource.RECORD, vm.state.value.urlSource)
    }

    @Test fun connectRelabelsSourceAsPrefs() = runTest {
        val vm = newVm(source = LinkSource.ARG, url = "http://old")
        vm.onIntent(AppIntent.Connect("http://new", "owner2"))
        assertEquals(LinkSource.PREFS, vm.state.value.urlSource)
    }

    @Test fun startResolvesRoleFromDaemonCapabilityAndDefaultsToMonitor() = runTest {
        val hostApi = FakeApi().apply { caps = Capabilities(true, daemonHost = true) }
        val host = newVm(factory = { _, _, _ -> hostApi })
        host.start(); runCurrent()
        assertEquals(Role.HOST, host.state.value.role)
        assertEquals(RoleSource.DAEMON_CAPABILITY, host.state.value.roleSource)

        val silent = newVm()
        silent.start(); runCurrent()
        assertEquals(Role.MONITOR, silent.state.value.role)
        assertEquals(RoleSource.DEFAULT_NO_CAPABILITY, silent.state.value.roleSource)

        val overridden = newVm(roleOverride = Role.HOST)
        overridden.start(); runCurrent()
        assertEquals(Role.HOST, overridden.state.value.role)
        assertEquals(RoleSource.ENV_OVERRIDE, overridden.state.value.roleSource)

        val demoted = FakeApi().apply { caps = Capabilities(true, daemonHost = false) }
        val daemonWins = newVm(factory = { _, _, _ -> demoted }, roleOverride = Role.HOST)
        daemonWins.start(); runCurrent()
        assertEquals(Role.MONITOR, daemonWins.state.value.role, "an explicit daemon MONITOR is never overridden")
        assertEquals(RoleSource.DAEMON_CAPABILITY, daemonWins.state.value.roleSource)
    }

    @Test fun daemonRefusalIsRecordedWithoutChangingRole() = runTest {
        val vm = newVm()
        vm.onIntent(AppIntent.SetRole(Role.HOST, RoleSource.DAEMON_CAPABILITY))
        vm.onIntent(AppIntent.DaemonRefused(403, "corral: local only"))
        assertTrue(vm.state.value.refused)
        assertEquals(403, vm.state.value.refusedStatus)
        assertEquals("corral: local only", vm.state.value.refusedReason)
        assertEquals(Role.HOST, vm.state.value.role, "a denial never demotes the session")
    }

    @Test fun connectAndSetRoleClearARefusal() = runTest {
        val vm = newVm()
        vm.onIntent(AppIntent.SetRole(Role.MONITOR, RoleSource.DEFAULT_NO_CAPABILITY))
        vm.onIntent(AppIntent.DaemonRefused(401, null))
        assertTrue(vm.state.value.refused)

        vm.onIntent(AppIntent.SetRole(Role.MONITOR, RoleSource.DEFAULT_NO_CAPABILITY))
        assertFalse(vm.state.value.refused)
        assertNull(vm.state.value.refusedStatus)

        vm.onIntent(AppIntent.SetRole(Role.HOST, RoleSource.DAEMON_CAPABILITY))
        vm.onIntent(AppIntent.DaemonRefused(403, "corral: local only"))
        vm.onIntent(AppIntent.Connect("http://new", "owner2"))
        assertFalse(vm.state.value.refused, "the reconnect loop is the recovery path")
        assertNull(vm.state.value.refusedReason)
    }

    @Test fun applyWritesRecordThenPrefsThenReconnects() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace)
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace)
        val requested = mutableListOf<String>()
        val factory: (String, String, String) -> CorralApi = { url, _, _ ->
            trace += "reconnect"
            requested += url
            FakeApi()
        }
        val vm = newVm(factory, store = store, record = record, url = "http://old", owner = "owner1")

        vm.onIntent(AppIntent.Connect("http://new", "owner2", "tcp:new:5037", applyToGates = true))

        assertEquals(listOf("record", "ui.conf", "reconnect"), trace, "record → ui.conf → reconnect")
        assertEquals(listOf("http://new" to "tcp:new:5037"), record.calls)
        assertEquals("http://new", vm.state.value.url)
        assertEquals("tcp:new:5037", vm.state.value.adbSocket)
        assertEquals("http://new", store.load().url)
        assertEquals("tcp:new:5037", store.load().adbSocket)
        assertEquals(listOf("http://new"), requested)
        assertNull(vm.state.value.applyError)
        assertFalse(vm.state.value.applyToGates, "a completed apply resets the consent toggle")
    }

    @Test fun plainConnectNeverTouchesTheRecord() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace)
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace)
        val factory: (String, String, String) -> CorralApi = { _, _, _ -> trace += "reconnect"; FakeApi() }
        val vm = newVm(factory, store = store, record = record, url = "http://old")

        vm.onIntent(AppIntent.Connect("http://new", "owner2", "tcp:new:5037", applyToGates = false))

        assertTrue(record.calls.isEmpty(), "the record is written only behind the explicit toggle")
        assertEquals(listOf("ui.conf", "reconnect"), trace)
        assertEquals("tcp:new:5037", store.load().adbSocket)
        assertEquals("http://new", vm.state.value.url)
    }

    @Test fun recordFailureNamesStepAndKeepsOldLink() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace).apply { failure = "record: disk full" }
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace)
        val requested = mutableListOf<String>()
        val factory: (String, String, String) -> CorralApi = { url, _, _ -> trace += "reconnect"; requested += url; FakeApi() }
        val vm = newVm(factory, store = store, record = record, url = "http://old", owner = "owner1")

        vm.onIntent(AppIntent.Connect("http://new", "owner2", "tcp:new:5037", applyToGates = true))

        assertEquals("http://old", vm.state.value.url)
        assertTrue(vm.state.value.applyError.orEmpty().startsWith("record:"), vm.state.value.applyError)
        assertEquals(listOf("record"), trace, "a failed record write must not reach ui.conf or reconnect")
        assertTrue(requested.isEmpty())

        vm.onIntent(AppIntent.DismissConnectionError)
        assertNull(vm.state.value.applyError)
    }

    @Test fun prefsFailureNamesStepAfterRecordAndKeepsOldLink() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace)
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace, fail = true)
        val requested = mutableListOf<String>()
        val factory: (String, String, String) -> CorralApi = { url, _, _ -> trace += "reconnect"; requested += url; FakeApi() }
        val vm = newVm(factory, store = store, record = record, url = "http://old")

        vm.onIntent(AppIntent.Connect("http://new", "owner2", "tcp:new:5037", applyToGates = true))

        assertEquals(listOf("record", "ui.conf"), trace, "the record was written before the prefs failure")
        assertTrue(vm.state.value.applyError.orEmpty().startsWith("ui.conf:"), vm.state.value.applyError)
        assertTrue(vm.state.value.applyError.orEmpty().contains("record was updated"), vm.state.value.applyError)
        assertEquals("http://old", vm.state.value.url)
        assertTrue(requested.isEmpty(), "no reconnect after a ui.conf failure")
    }

    @Test fun blankOrUrlShapedSocketWithApplyIsRefusedBeforeAnyWrite() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace)
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace)
        val vm = newVm(store = store, record = record, url = "http://127.0.0.1:8798")

        vm.onIntent(AppIntent.Connect("http://127.0.0.1:8798", "owner", "", applyToGates = true))
        assertTrue(vm.state.value.applyError.orEmpty().startsWith("record:"), vm.state.value.applyError)

        vm.onIntent(AppIntent.Connect("http://127.0.0.1:8798", "owner", "tcp://host:5037", applyToGates = true))
        assertTrue(vm.state.value.applyError.orEmpty().contains("invalid adb socket"), vm.state.value.applyError)

        assertTrue(record.calls.isEmpty())
        assertTrue(trace.isEmpty())
    }

    @Test fun envShadowIsVisibleAndDoesNotBlockApply() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace)
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace)
        val vm = newVm(
            store = store,
            record = record,
            url = "http://old",
            env = mapOf("CORRAL_URL" to "http://env:1", "ADB_SERVER_SOCKET" to "tcp:env:5037"),
        )
        assertEquals(listOf("CORRAL_URL", "ADB_SERVER_SOCKET"), vm.state.value.envShadow)

        vm.onIntent(AppIntent.Connect("http://new", "owner", "tcp:new:5037", applyToGates = true))

        assertEquals(listOf("CORRAL_URL", "ADB_SERVER_SOCKET"), vm.state.value.envShadow, "the warning persists")
        assertEquals(1, record.calls.size, "the warning is not a blocker")
        assertEquals("http://new", store.load().url)
    }

    @Test fun setApplyToGatesOnlyReducesState() = runTest {
        val record = RecordingRecord()
        val vm = newVm(record = record)
        vm.onIntent(AppIntent.SetApplyToGates(true))
        assertTrue(vm.state.value.applyToGates)
        vm.onIntent(AppIntent.SetApplyToGates(false))
        assertFalse(vm.state.value.applyToGates)
        assertTrue(record.calls.isEmpty())
    }

    @Test fun testConnectionFillsDaemonAndSocketSeparately() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace)
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace)
        val vm = newVm(store = store, record = record, socketConnect = { _, _, _ -> false })

        vm.onIntent(AppIntent.TestConnection("http://draft:8798", "tcp:draft:5037"))
        assertTrue(vm.state.value.probe.testing, "both rows show Checking… while the test runs")
        val probe = vm.state.first { !it.probe.testing && it.probe.daemon != null && it.probe.socket != null }.probe

        assertIs<ProbeOutcome.DaemonFailed>(probe.daemon)
        assertIs<ProbeOutcome.SocketFailed>(probe.socket)
        assertTrue(record.calls.isEmpty(), "a test writes nothing")
        assertTrue(trace.isEmpty(), "a test does not save ui.conf or reconnect")
        assertEquals(Prefs(), store.load())

        vm.onIntent(AppIntent.TestConnection("http://draft:8798", ""))
        val blank = vm.state.first { !it.probe.testing && it.probe.socket != null }.probe
        val blankSocket = assertIs<ProbeOutcome.SocketFailed>(blank.socket)
        assertTrue(blankSocket.reason.contains("invalid adb socket"), blankSocket.reason)
    }

    /**
     * The remote-monitor bootstrap bug: with the live URL already in the editor (the dialog's
     * default), Test connection reused the live tokenless client and returned 401 even after the
     * monitor token had been typed into the field. A field token that differs from the session's
     * bearer must build its own temporary probe client, which carries the bearer.
     */
    @Test fun testConnectionUsesTheTypedFieldTokenEvenOnTheLiveUrl() = runTest {
        val requests = mutableListOf<Triple<String, String, String>>()
        val probedTokens = mutableListOf<String>()
        val factory: (String, String, String) -> CorralApi = { url, owner, token ->
            requests += Triple(url, owner, token)
            FakeApi().apply {
                statusResult = {
                    probedTokens += token
                    StatusResponse(emptyList(), "/fake/adb", version = "1.2.3")
                }
            }
        }
        val vm = newVm(
            factory,
            prefs = Prefs(owner = "remote-owner"),
            role = Role.MONITOR,
            url = "http://same:8798",
            owner = "remote-owner",
            socketConnect = { _, _, _ -> false },
        )
        vm.start()
        assertEquals(listOf(Triple("http://same:8798", "remote-owner", "")), requests, "the live loop is tokenless")

        vm.onIntent(AppIntent.TestConnection("http://same:8798", "tcp:same:5037", token = "monitor-token"))
        val probe = vm.state.first { !it.probe.testing && it.probe.daemon != null && it.probe.socket != null }.probe

        val ok = assertIs<ProbeOutcome.DaemonOk>(probe.daemon)
        assertEquals("1.2.3", ok.version)
        assertEquals(listOf("monitor-token"), probedTokens, "the probe request carried the field token")
        assertEquals(
            Triple("http://same:8798", "remote-owner", "monitor-token"),
            requests.last(),
            "the temporary probe client was built with the field token",
        )
        assertEquals("", vm.state.value.sessionToken, "a test does not apply the token to the session")
    }

    @Test fun testConnectionMissingFieldTokenKeepsTheSessionBearerAndBlankIsTokenless() = runTest {
        val requests = mutableListOf<Triple<String, String, String>>()
        val factory: (String, String, String) -> CorralApi = { url, owner, token ->
            requests += Triple(url, owner, token)
            FakeApi().apply {
                statusResult = { StatusResponse(emptyList(), "/fake/adb", version = "1.2.3") }
            }
        }
        val vm = newVm(
            factory,
            prefs = Prefs(owner = "local-owner"),
            url = "http://old:8798",
            owner = "local-owner",
            initialToken = "rule-token",
            socketConnect = { _, _, _ -> false },
        )

        vm.onIntent(AppIntent.TestConnection("http://draft:8798", "tcp:draft:5037"))
        vm.state.first { !it.probe.testing && it.probe.daemon != null && it.probe.socket != null }

        vm.onIntent(AppIntent.TestConnection("http://draft:8798", "tcp:draft:5037", token = ""))
        vm.state.first { !it.probe.testing && it.probe.daemon != null && it.probe.socket != null }

        assertEquals(
            listOf("http://draft:8798" to "rule-token", "http://draft:8798" to ""),
            requests.map { it.first to it.third },
            "an omitted field falls back to the session bearer; an empty field probes tokenless",
        )
        assertEquals("rule-token", vm.state.value.sessionToken, "the session bearer did not change")
    }

    /**
     * Row 104's gate reaches the connection editor (row 103): a MONITOR cannot Apply. The intent is
     * refused before any write — no record, no ui.conf, no reconnect — and the refusal names the
     * role; the same call succeeds once the session is HOST.
     */
    @Test fun aMonitorCannotApplyTheConnection() = runTest {
        val trace = mutableListOf<String>()
        val record = RecordingRecord(trace)
        val store = TracingPrefs(createTempDirectory("appvm").resolve("ui.conf"), trace)
        val requested = mutableListOf<String>()
        val factory: (String, String, String) -> CorralApi = { url, _, _ -> trace += "reconnect"; requested += url; FakeApi() }
        val vm = newVm(factory, store = store, record = record, role = Role.MONITOR,
            url = "http://old", owner = "owner1")
        vm.onIntent(AppIntent.SetApplyToGates(true))

        vm.onIntent(AppIntent.Connect("http://new", "owner2", "tcp:new:5037", applyToGates = true))

        assertTrue(vm.state.value.applyError.orEmpty().startsWith("role:"), vm.state.value.applyError)
        assertEquals("http://old", vm.state.value.url, "the live link did not move")
        assertTrue(record.calls.isEmpty(), "a MONITOR never writes the two-key record")
        assertTrue(trace.isEmpty(), "a MONITOR never writes ui.conf or reconnects")
        assertTrue(requested.isEmpty())
        assertEquals(Prefs(), store.load(), "nothing was stored")
        assertTrue(vm.state.value.applyToGates, "the refused consent is not silently cleared")

        vm.onIntent(AppIntent.SetRole(Role.HOST, RoleSource.DAEMON_CAPABILITY))
        vm.onIntent(AppIntent.Connect("http://new", "owner2", "tcp:new:5037", applyToGates = true))

        assertEquals(listOf("record", "ui.conf", "reconnect"), trace, "a HOST may then apply")
        assertEquals(listOf("http://new"), requested)
        assertNull(vm.state.value.applyError)
    }
}
