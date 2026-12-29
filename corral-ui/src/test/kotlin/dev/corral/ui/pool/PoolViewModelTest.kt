package dev.corral.ui.pool

import dev.corral.Device
import dev.corral.DeviceStatus
import dev.corral.EventFrame
import dev.corral.Lease
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.ui.AvdStatus
import dev.corral.ui.Capabilities
import dev.corral.ui.CorralApi
import dev.corral.ui.DaemonRefusedException
import dev.corral.ui.ScreenshotDeniedException
import dev.corral.ui.app.AppIntent
import dev.corral.ui.app.AppViewModel
import dev.corral.ui.app.Role
import dev.corral.ui.app.RoleSource
import dev.corral.ui.components.SelectorPart
import dev.corral.ui.components.selectorParts
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.BuildProvenanceInfo
import dev.corral.ui.data.ClientLinkCopy
import dev.corral.ui.data.ClientLinkKey
import dev.corral.ui.data.ClientLinkSource
import dev.corral.ui.data.ClientLinkStatus
import dev.corral.ui.data.DoctorLayer
import dev.corral.ui.data.DoctorResponse
import dev.corral.ui.data.ExpectedInstallInfo
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.PackageProvenanceInfo
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.ProbeOutcome
import dev.corral.ui.data.PutConfigResponse
import dev.corral.ui.data.RecordFact
import dev.corral.ui.data.UiPrefs
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PoolViewModelTest {

    private class FakeApi(
        var devicesResponse: List<Device> = emptyList(),
        var statusResponse: StatusResponse = StatusResponse(emptyList(), "/adb"),
        var queueResponse: List<QueueEntry> = emptyList(),
        var doctorResponse: DoctorResponse = DoctorResponse("/adb", emptyList()),
        var caps: Capabilities = Capabilities(true),
        var emulatorsResponse: List<AvdStatus> = emptyList(),
        var doctorFail: Boolean = false,
        var buildResponse: BuildProvenanceInfo = BuildProvenanceInfo(serial = "dev1"),
    ) : CorralApi {
        var devicesCalls = 0
        var statusCalls = 0
        var queueCalls = 0
        var doctorCalls = 0
        var emulatorsCalls = 0
        val buildCalls = mutableListOf<String>()
        var buildFail: Exception? = null
        val screenshots = mutableListOf<String>()
        val forced = mutableListOf<String>()
        val denied = mutableSetOf<String>()
        val failing = mutableSetOf<String>()
        val started = mutableListOf<String>()
        val stopped = mutableListOf<Pair<String, Boolean>>()
        var forceFail = false
        var startFail = false
        var stopFail = false
        var forceDenied: DaemonRefusedException? = null
        var startDenied: DaemonRefusedException? = null
        var stopDenied: DaemonRefusedException? = null
        var denialReason: String? = null

        override suspend fun devices(): List<Device> { devicesCalls++; return devicesResponse }
        override suspend fun status(): StatusResponse { statusCalls++; return statusResponse }
        override suspend fun queue(): List<QueueEntry> { queueCalls++; return queueResponse }
        override suspend fun doctor(): DoctorResponse {
            doctorCalls++
            if (doctorFail) error("daemon down")
            return doctorResponse
        }
        override suspend fun buildProvenance(serial: String): BuildProvenanceInfo {
            buildCalls += serial
            buildFail?.let { throw it }
            return buildResponse
        }
        override suspend fun screenshot(serial: String): ByteArray {
            screenshots += serial
            if (serial in failing) throw RuntimeException("connection reset")
            if (serial in denied) throw ScreenshotDeniedException(denialReason)
            return byteArrayOf(1, 2)
        }
        override suspend fun forceFree(serial: String) {
            forceDenied?.let { throw it }
            if (forceFail) throw RuntimeException("corral: refused")
            forced += serial
        }
        override suspend fun emulators(): List<AvdStatus> { emulatorsCalls++; return emulatorsResponse }
        override suspend fun emulatorStart(avd: String) {
            startDenied?.let { throw it }
            if (startFail) throw RuntimeException("corral: emulator for $avd exited immediately: boom")
            started += avd
        }
        override suspend fun emulatorStop(avd: String, force: Boolean) {
            stopDenied?.let { throw it }
            if (stopFail) throw RuntimeException("corral: $avd is leased by mcp:claude — free it first, or POST {\"force\":true}")
            stopped += avd to force
        }
        override suspend fun config(): ConfigResponse = error("unused")
        override suspend fun putConfig(settings: Map<String, String>, rules: ConfigRules?): Result<PutConfigResponse> =
            error("unused")
        override fun events(): Flow<String> = flow { error("unused") }
        override fun capabilities(): Capabilities = caps
    }

    private fun TestScope.newPool(
        api: FakeApi,
        role: Role = Role.HOST,
        clientLinkSource: ClientLinkSource? = null,
        daemonLinkProbe: (suspend (CorralApi) -> ProbeOutcome)? = null,
        recordFact: () -> RecordFact = { RecordFact.Absent },
        urlSource: LinkSource = LinkSource.DEFAULT,
    ): Pair<PoolViewModel, AppViewModel> {
        val app = AppViewModel(
            { _, _, _ -> api }, tmpPrefs(), Prefs(), "http://x", "corral-ui", urlSource, backgroundScope,
            clock = { testScheduler.currentTime },
        )
        // The pre-row-104 suites describe a fully capable local console; state that role explicitly
        // now that a fresh session is MONITOR until a daemon advertises authority.
        app.onIntent(AppIntent.SetRole(role, RoleSource.DAEMON_CAPABILITY))
        return PoolViewModel(
            { api }, app, backgroundScope,
            clientLinkSource = clientLinkSource,
            daemonLinkProbe = daemonLinkProbe,
            recordFact = recordFact,
            clock = { testScheduler.currentTime },
        ) to app
    }

    private fun tmpPrefs() = UiPrefs(createTempDirectory("poolvm").resolve("ui.conf"))

    private val hello = EventFrame("hello", listOf("devices", "queue"), 0)

    private fun devicesOf(vararg serials: String) = serials.map { Device(it, "device") }

    @Test fun helloRefetchesEverything() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
            queueResponse = listOf(QueueEntry(1, "w", "[any]", 0, 600)),
        )
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertEquals(listOf("dev1"), pool.state.value.devices.map { it.d.serial })
        assertEquals(1, pool.state.value.queue.size)
        assertEquals(1, api.devicesCalls)
        assertEquals(1, api.statusCalls)
        assertEquals(1, api.queueCalls)
        assertEquals(1, api.doctorCalls)
    }

    @Test fun daemonVersionFlowsFromTheStatusPollIntoAppState() = runTest {
        val api = FakeApi(statusResponse = StatusResponse(emptyList(), "/adb", version = "1.2.3"))
        val (_, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertEquals("1.2.3", app.state.value.daemonVersion)
    }

    @Test fun aDaemonWithoutAVersionLeavesAppStateEmpty() = runTest {
        val api = FakeApi(statusResponse = StatusResponse(emptyList(), "/adb"))
        val (_, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertEquals("", app.state.value.daemonVersion)
    }

    @Test fun devicesNudgeFetchesStatusDevicesAndDoctorNotQueue() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        val devices = api.devicesCalls
        val status = api.statusCalls
        val queue = api.queueCalls
        val doctor = api.doctorCalls
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 1))); runCurrent()
        assertEquals(devices + 1, api.devicesCalls)
        assertEquals(status + 1, api.statusCalls)
        assertEquals(doctor + 1, api.doctorCalls)
        assertEquals(queue, api.queueCalls)
    }

    @Test fun queueNudgeFetchesQueueOnly() = runTest {
        val api = FakeApi(queueResponse = listOf(QueueEntry(1, "w", "[any]", 0, 600)))
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        val devices = api.devicesCalls
        val status = api.statusCalls
        val queue = api.queueCalls
        val doctor = api.doctorCalls
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("queue"), 1))); runCurrent()
        assertEquals(devices, api.devicesCalls)
        assertEquals(status, api.statusCalls)
        assertEquals(doctor, api.doctorCalls)
        assertEquals(queue + 1, api.queueCalls)
        assertEquals(1, pool.state.value.queue.size)
    }

    @Test fun unknownResourceRefetchesEverything() = runTest {
        val api = FakeApi()
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        val devices = api.devicesCalls
        val queue = api.queueCalls
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("screenshots-v2"), 1))); runCurrent()
        assertEquals(devices + 1, api.devicesCalls)
        assertEquals(queue + 1, api.queueCalls)
    }

    @Test fun emptyResourcesRefetchEverything() = runTest {
        val api = FakeApi()
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        val devices = api.devicesCalls
        val queue = api.queueCalls
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", emptyList(), 1))); runCurrent()
        assertEquals(devices + 1, api.devicesCalls)
        assertEquals(queue + 1, api.queueCalls)
    }

    @Test fun unknownFrameTypeIsIgnoredNoFetch() = runTest {
        val api = FakeApi()
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        val devices = api.devicesCalls
        val queue = api.queueCalls
        app.onIntent(AppIntent.Frame(EventFrame("lease.acquired", seq = 1))); runCurrent()
        assertEquals(devices, api.devicesCalls)
        assertEquals(queue, api.queueCalls)
    }

    @Test fun devicesMergeInventoryWithLeases() = runTest {
        val lease = Lease("dev1", "mcp:claude:7f3a", expiresAt = 1_700_000_300)
        val api = FakeApi(
            devicesResponse = listOf(Device("dev1", "device", model = "Pixel 6", osVersion = "13")),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", lease)), "/adb"),
        )
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        val view = pool.state.value.devices.single()
        assertEquals("Pixel 6", view.d.model)
        assertEquals("mcp:claude:7f3a", view.lease?.owner)
    }

    @Test fun freeDeviceHasNoLease() = runTest {
        val api = FakeApi(devicesResponse = devicesOf("dev1"))
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertNull(pool.state.value.devices.single().lease)
    }

    @Test fun thumbnailsFetchedOncePerSerial() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1", "dev2"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null), DeviceStatus("dev2", null)), "/adb"),
        )
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertEquals(setOf("dev1", "dev2"), api.screenshots.toSet())
        assertEquals(setOf("dev1", "dev2"), pool.state.value.thumbnails.keys)
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 1))); runCurrent()
        assertEquals(2, api.screenshots.size)
    }

    @Test fun screenshotDenialRaisesTheTeachingFlag() = runTest {
        for (devices in listOf(
            listOf(DeviceStatus("denied", null), DeviceStatus("ok", null)),
            listOf(DeviceStatus("ok", null), DeviceStatus("denied", null)),
        )) {
            val api = FakeApi(
                devicesResponse = devices.map { Device(it.serial, "device") },
                statusResponse = StatusResponse(devices, "/adb"),
            )
            api.denied += "denied"
            val (pool, app) = newPool(api)
            runCurrent()
            app.onIntent(AppIntent.Frame(hello)); runCurrent()
            assertTrue(pool.state.value.denied)
            assertEquals(setOf("denied", "ok"), api.screenshots.toSet())
            assertEquals(setOf("ok"), pool.state.value.thumbnails.keys)
        }
    }

    @Test fun screenshotDenialCarriesTheDaemonReasonIntoState() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        api.denied += "dev1"
        api.denialReason = "corral: strict screenshots: dev1 is not leased by corral-ui — if corral-ui is an " +
            "observer, add it to CORRAL_SCREENSHOT_OBSERVERS; if it is a usable device, corral claim dev1 first, " +
            "or set CORRAL_SCREENSHOTS=open"
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertTrue(pool.state.value.denied)
        assertEquals(api.denialReason, pool.state.value.deniedReason)
    }

    @Test fun clearingTheDenialClearsTheReason() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        api.denied += "dev1"
        api.denialReason = "corral: strict screenshots: dev1 is not leased by corral-ui"
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertTrue(pool.state.value.deniedReason != null)

        api.denied -= "dev1"
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 1))); runCurrent()
        assertFalse(pool.state.value.denied)
        assertNull(pool.state.value.deniedReason)
    }

    @Test fun transientScreenshotFailureDoesNotRaiseTheBanner() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        api.failing += "dev1"
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertFalse(pool.state.value.denied)
        assertTrue(pool.state.value.thumbnails.isEmpty())

        api.failing -= "dev1"
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 1))); runCurrent()
        assertEquals(listOf("dev1", "dev1"), api.screenshots)
        assertEquals(setOf("dev1"), pool.state.value.thumbnails.keys)
    }

    @Test fun failedThumbnailIsRetriedOnNextNudge() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        api.denied += "dev1"
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertTrue(pool.state.value.denied)
        assertTrue(pool.state.value.thumbnails.isEmpty())
        assertEquals(listOf("dev1"), api.screenshots)

        api.denied -= "dev1"
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 1))); runCurrent()
        assertEquals(listOf("dev1", "dev1"), api.screenshots)
        assertEquals(setOf("dev1"), pool.state.value.thumbnails.keys)
    }

    @Test fun successfulScreenshotClearsTheDenialBanner() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        api.denied += "dev1"
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertTrue(pool.state.value.denied)

        api.denied -= "dev1"
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 1))); runCurrent()
        assertTrue(pool.state.value.thumbnails.containsKey("dev1"))
        assertFalse(pool.state.value.denied)
    }

    @Test fun forceFreeIsGuardedByCapabilities() = runTest {
        val denied = FakeApi(caps = Capabilities(false))
        val (pool1, _) = newPool(denied)
        runCurrent()
        pool1.onIntent(PoolIntent.AskForceFree("dev1"))
        pool1.onIntent(PoolIntent.ConfirmForceFree); runCurrent()
        assertTrue(denied.forced.isEmpty())
        assertNull(pool1.state.value.confirmFree)

        val allowed = FakeApi(caps = Capabilities(true))
        val (pool2, _) = newPool(allowed)
        runCurrent()
        pool2.onIntent(PoolIntent.AskForceFree("dev1"))
        assertEquals("dev1", pool2.state.value.confirmFree)
        pool2.onIntent(PoolIntent.ConfirmForceFree); runCurrent()
        assertEquals(listOf("dev1"), allowed.forced)
        assertNull(pool2.state.value.confirmFree)
    }

    @Test fun cancelForceFreeClearsTheConfirmation() = runTest {
        val (pool, _) = newPool(FakeApi())
        pool.onIntent(PoolIntent.AskForceFree("dev1"))
        pool.onIntent(PoolIntent.CancelForceFree)
        assertNull(pool.state.value.confirmFree)
    }

    @Test fun monitorRefusesForceFreeAndEmulators() = runTest {
        val api = FakeApi(caps = Capabilities(true, true, true, true))
        val (pool, _) = newPool(api, role = Role.MONITOR)
        runCurrent()

        pool.onIntent(PoolIntent.AskForceFree("dev1"))
        assertNull(pool.state.value.confirmFree, "a MONITOR never even opens the force-free dialog")
        pool.onIntent(PoolIntent.ConfirmForceFree)
        pool.onIntent(PoolIntent.StartEmulator("Pixel6AVD"))
        pool.onIntent(PoolIntent.StopEmulator("Pixel6AVD", force = true)); runCurrent()

        assertTrue(api.forced.isEmpty(), "no force-free request left the console")
        assertTrue(api.started.isEmpty(), "no emulator start request left the console")
        assertTrue(api.stopped.isEmpty(), "no emulator stop request left the console")
        assertTrue(pool.state.value.startingEmulators.isEmpty())
        assertEquals(
            Capabilities(false, false, false, false),
            pool.state.value.capabilities,
            "the state carries the role-intersected capabilities the composables hide by",
        )
    }

    @Test fun hostWithFalseDaemonCapabilityStillRefusesThatControl() = runTest {
        val api = FakeApi(
            caps = Capabilities(
                canForceFree = false, canSaveConfig = true, canControlEmulators = true, canInstallUpdate = true,
            ),
            emulatorsResponse = listOf(AvdStatus("Pixel6AVD", emptyList())),
        )
        val (pool, app) = newPool(api, role = Role.HOST)
        runCurrent()

        pool.onIntent(PoolIntent.AskForceFree("dev1"))
        assertNull(pool.state.value.confirmFree, "HOST does not add a capability the daemon withheld")
        pool.onIntent(PoolIntent.StartEmulator("Pixel6AVD")); runCurrent()
        assertEquals(listOf("Pixel6AVD"), api.started, "a flag the daemon grants stays granted")
        assertTrue(api.forced.isEmpty())
        assertEquals(Role.HOST, app.state.value.role)
    }

    @Test fun screenshotDenialNeverDemotesOrRefuses() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        api.denied += "dev1"
        api.denialReason = "corral: strict screenshots: dev1 is not leased by corral-ui"
        val (pool, app) = newPool(api, role = Role.MONITOR)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()

        assertTrue(pool.state.value.denied, "the policy denial keeps its own state")
        assertEquals(api.denialReason, pool.state.value.deniedReason)
        assertEquals(Role.MONITOR, app.state.value.role)
        assertFalse(app.state.value.refused, "a screenshot 403 is not a role refusal")
    }

    @Test fun forceFree403ForwardsDaemonRefusalWithoutDemoting() = runTest {
        val api = FakeApi().apply { forceDenied = DaemonRefusedException(403, "corral: local only") }
        val (pool, app) = newPool(api, role = Role.HOST)
        runCurrent()
        pool.onIntent(PoolIntent.AskForceFree("dev1"))
        pool.onIntent(PoolIntent.ConfirmForceFree); runCurrent()

        assertTrue(app.state.value.refused)
        assertEquals(403, app.state.value.refusedStatus)
        assertEquals("corral: local only", app.state.value.refusedReason)
        assertEquals(Role.HOST, app.state.value.role, "the daemon's denial does not demote the console")
        assertTrue(api.forced.isEmpty())
    }

    @Test fun scrcpyFailureEmitsTheEffect() = runTest {
        val (pool, _) = newPool(FakeApi())
        pool.scrcpyFailed("dev1", "scrcpy not found (scrcpy)")
        assertEquals(PoolEffect.ScrcpyFailed("dev1", "scrcpy not found (scrcpy)"), pool.effect.first())
    }

    @Test fun failedForceFreeKeepsTheDialogOpenAndEmitsTheEffect() = runTest {
        val api = FakeApi().apply { forceFail = true }
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.AskForceFree("dev1"))
        pool.onIntent(PoolIntent.ConfirmForceFree); runCurrent()
        assertEquals("dev1", pool.state.value.confirmFree)
        assertEquals(PoolEffect.ForceFreeFailed("corral: refused"), pool.effect.first())
        assertTrue(api.forced.isEmpty())
    }

    @Test fun forceFreeRetrySucceedsAndClosesTheDialog() = runTest {
        val api = FakeApi().apply { forceFail = true }
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.AskForceFree("dev1"))
        pool.onIntent(PoolIntent.ConfirmForceFree); runCurrent()
        pool.effect.first()
        api.forceFail = false
        pool.onIntent(PoolIntent.ConfirmForceFree); runCurrent()
        assertNull(pool.state.value.confirmFree)
        assertEquals(listOf("dev1"), api.forced)
    }

    @Test fun emulatorsListedOnDevicesRefresh() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
            emulatorsResponse = listOf(AvdStatus("Pixel6AVD", listOf("emulator-5554"))),
        )
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertEquals(listOf(AvdStatus("Pixel6AVD", listOf("emulator-5554"))), pool.state.value.emulators)
        assertTrue(api.emulatorsCalls >= 1)
    }

    @Test fun startStopIntentsCallTheApiAndRefresh() = runTest {
        val api = FakeApi(emulatorsResponse = listOf(AvdStatus("Pixel6AVD", emptyList())))
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.RefreshEmulators); runCurrent()
        val emulatorFetches = api.emulatorsCalls
        val deviceFetches = api.devicesCalls

        pool.onIntent(PoolIntent.StartEmulator("Pixel6AVD")); runCurrent()
        assertEquals(listOf("Pixel6AVD"), api.started)
        assertTrue(api.emulatorsCalls > emulatorFetches)
        assertTrue(api.devicesCalls > deviceFetches)

        val afterStart = api.emulatorsCalls
        pool.onIntent(PoolIntent.StopEmulator("Pixel6AVD", force = true)); runCurrent()
        assertEquals(listOf("Pixel6AVD" to true), api.stopped)
        assertTrue(api.emulatorsCalls > afterStart)
    }

    @Test fun stopRefusalSurfacesTheEffect() = runTest {
        val api = FakeApi().apply { stopFail = true }
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.StopEmulator("Pixel6AVD", force = false)); runCurrent()
        val effect = pool.effect.first() as PoolEffect.EmulatorActionFailed
        assertTrue(effect.reason.contains("mcp:claude"), effect.reason)
        assertTrue(api.stopped.isEmpty())
    }

    @Test fun startingAnAvdMarksItAndGuardsRepeats() = runTest {
        val api = FakeApi(emulatorsResponse = listOf(AvdStatus("Pixel6AVD", emptyList())))
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.StartEmulator("Pixel6AVD"))
        assertEquals(setOf("Pixel6AVD"), pool.state.value.startingEmulators)
        pool.onIntent(PoolIntent.StartEmulator("Pixel6AVD")); runCurrent()
        assertEquals(listOf("Pixel6AVD"), api.started)
        assertEquals(setOf("Pixel6AVD"), pool.state.value.startingEmulators)
    }

    @Test fun aRefreshShowingARunningSerialClearsStarting() = runTest {
        val api = FakeApi(emulatorsResponse = listOf(AvdStatus("Pixel6AVD", emptyList())))
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.StartEmulator("Pixel6AVD")); runCurrent()
        assertEquals(setOf("Pixel6AVD"), pool.state.value.startingEmulators)
        api.emulatorsResponse = listOf(AvdStatus("Pixel6AVD", listOf("emulator-5554")))
        pool.onIntent(PoolIntent.RefreshEmulators); runCurrent()
        assertTrue(pool.state.value.startingEmulators.isEmpty())
    }

    @Test fun aFailingStartClearsStartingAndEmitsTheEffect() = runTest {
        val api = FakeApi(emulatorsResponse = listOf(AvdStatus("Pixel6AVD", emptyList()))).apply { startFail = true }
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.StartEmulator("Pixel6AVD")); runCurrent()
        assertTrue(pool.state.value.startingEmulators.isEmpty())
        val effect = pool.effect.first() as PoolEffect.EmulatorActionFailed
        assertTrue(effect.reason.contains("exited immediately"), effect.reason)
    }

    @Test fun bootingChipState() = runTest {
        assertTrue(DeviceView(Device("emulator-5554", "device", avd = "Pixel6AVD"), null).booting)
        assertFalse(DeviceView(Device("dev1", "device"), null).booting)
        assertFalse(DeviceView(Device("emulator-5554", "offline"), null).booting)
    }

    @Test fun tickDrivesNow() = runTest {
        val (pool, _) = newPool(FakeApi())
        pool.onIntent(PoolIntent.Tick(3000))
        assertEquals(3000L, pool.state.value.now)
    }

    @Test fun seqGapRefetchesEverything() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        val (_, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(EventFrame("hello", listOf("devices", "queue"), 3))); runCurrent()
        val devices = api.devicesCalls
        val queue = api.queueCalls
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 9))); runCurrent()
        assertTrue(api.devicesCalls > devices)
        assertTrue(api.queueCalls > queue)
    }

    @Test fun sameSeqReplayRefetchesOnlyTheNamedResource() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
            queueResponse = listOf(QueueEntry(1, "w", "[any]", 0, 600)),
        )
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(EventFrame("hello", listOf("devices", "queue"), 3))); runCurrent()
        val devices = api.devicesCalls
        val queue = api.queueCalls
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("queue"), 3))); runCurrent()
        assertEquals(devices, api.devicesCalls)
        assertEquals(queue + 1, api.queueCalls)
        assertEquals(1, pool.state.value.queue.size)
    }

    @Test fun refreshDoctorIntentFetchesDoctor() = runTest {
        val api = FakeApi(doctorResponse = DoctorResponse("/adb", listOf(DoctorLayer("daemon", "ok", "x"))))
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent()
        assertEquals(1, api.doctorCalls)
        assertEquals("/adb", pool.state.value.doctor?.adb)
    }

    @Test fun doctorFailureIsExposedForTheRailBadge() = runTest {
        val api = FakeApi(doctorResponse = DoctorResponse("/adb", listOf(DoctorLayer("sdk-shim", "fail", "nope"))))
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertTrue(pool.state.value.doctor?.layers?.any { it.status == "fail" } == true)
    }

    @Test fun refreshDoctorFillsClientLinkEvenWhenTheDaemonDoctorIsDown() = runTest {
        val api = FakeApi(doctorFail = true)
        val source = ClientLinkSource {
            Result.success(
                "daemon: FAIL - unreachable at http://lab:8798 (the daemon runs on the daemon host)\n" +
                    "adb server: FAIL - unreachable at tcp:127.0.0.1:15037 (Connection refused)",
            )
        }
        val (pool, _) = newPool(
            api,
            clientLinkSource = source,
            daemonLinkProbe = { ProbeOutcome.DaemonFailed("no answer within 1000 ms", timeout = true) },
            recordFact = { RecordFact.Unusable },
            urlSource = LinkSource.ENV,
        )
        runCurrent()
        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent()
        val snapshot = pool.state.value.clientLink
        assertNotNull(snapshot)
        assertTrue(snapshot.available)
        assertTrue(snapshot.lines.any { it.key == ClientLinkKey.RECORD && it.status == ClientLinkStatus.WARN })
        assertTrue(snapshot.lines.any { it.key == ClientLinkKey.SOCKET_REACH && it.status == ClientLinkStatus.FAIL })
        assertEquals(1, snapshot.lines.count { it.key == ClientLinkKey.DAEMON })
        assertTrue(snapshot.lines.any { it.copy == ClientLinkCopy.DAEMON_TIMEOUT })
        assertNull(pool.state.value.doctor, "the daemon-side fetch stays failed without touching the local facts")
    }

    @Test fun hostInstallLeavesTheClientLinkSurfaceOff() = runTest {
        val api = FakeApi()
        val (pool, _) = newPool(api, clientLinkSource = ClientLinkSource { Result.success("daemon: ok") })
        runCurrent()
        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent()
        assertNull(pool.state.value.clientLink, "no record and the default URL is a host install")
    }

    @Test fun aConnectedAgentMachineFillsClientLinkFromTheStatusPollWithoutASecondProbe() = runTest {
        val api = FakeApi(statusResponse = StatusResponse(emptyList(), "/adb", version = "0.1.9"))
        val source = ClientLinkSource { Result.success("adb server: ok (127.0.0.1:15037, version 41)") }
        val (pool, app) = newPool(
            api,
            clientLinkSource = source,
            recordFact = { RecordFact.Usable("lab:8798") },
            urlSource = LinkSource.RECORD,
        )
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        val snapshot = pool.state.value.clientLink
        assertNotNull(snapshot)
        assertTrue(snapshot.lines.any { it.key == ClientLinkKey.DAEMON && it.copy == ClientLinkCopy.DAEMON_REACHABLE })
        assertEquals(1, api.statusCalls, "the auto path reuses the status poll instead of probing again")
    }

    @Test fun theStatusPollCarriesTheDemoFlagIntoBothViewModels() = runTest {
        val api = FakeApi(statusResponse = StatusResponse(emptyList(), "/adb", demo = true))
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertTrue(app.state.value.demo, "the DEMO banner and the status-bar pill read this")
        assertTrue(pool.state.value.demo, "the pool suppresses live view from the same flag")
    }

    @Test fun aRealDaemonLeavesTheDemoFlagOff() = runTest {
        val (pool, app) = newPool(FakeApi())
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        assertFalse(app.state.value.demo)
        assertFalse(pool.state.value.demo)
    }

    @Test fun checkBuildStoresTheResponseAndFlagsStale() = runTest {
        val api = FakeApi(
            buildResponse = BuildProvenanceInfo(
                serial = "dev1",
                checkedAt = 100,
                stale = true,
                trackedPackages = 1,
                packages = listOf(
                    PackageProvenanceInfo(
                        packageName = "com.example.app",
                        expected = ExpectedInstallInfo("com.example.app", "1.0", "10", 1, "rule"),
                        installedVersionName = "1.1",
                        installedVersionCode = "11",
                        status = "stale",
                        detail = "versionCode 10 -> 11",
                    ),
                ),
            ),
        )
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.CheckBuild("dev1")); runCurrent()

        assertEquals(listOf("dev1"), api.buildCalls)
        val info = pool.state.value.buildInfo["dev1"]
        assertNotNull(info)
        assertTrue(info.stale)
        assertEquals("com.example.app", info.packages.single().packageName)
        assertNull(pool.state.value.buildError["dev1"])
    }

    @Test fun checkBuildLeavesStaleClearForMatchAndUntracked() = runTest {
        val api = FakeApi(
            buildResponse = BuildProvenanceInfo(
                serial = "dev1",
                checkedAt = 100,
                stale = false,
                trackedPackages = 1,
                packages = listOf(
                    PackageProvenanceInfo(
                        packageName = "com.example.app",
                        expected = ExpectedInstallInfo("com.example.app", "1.0", "10", 1, "rule"),
                        installedVersionName = "1.0",
                        installedVersionCode = "10",
                        status = "match",
                    ),
                ),
            ),
        )
        val (pool, _) = newPool(api)
        runCurrent()
        pool.onIntent(PoolIntent.CheckBuild("dev1")); runCurrent()
        assertFalse(pool.state.value.buildInfo.getValue("dev1").stale)

        api.buildResponse = BuildProvenanceInfo("dev2", 101, stale = false, trackedPackages = 0, packages = emptyList())
        pool.onIntent(PoolIntent.CheckBuild("dev2")); runCurrent()
        val untracked = pool.state.value.buildInfo.getValue("dev2")
        assertFalse(untracked.stale)
        assertEquals(0, untracked.trackedPackages)
        assertTrue(untracked.packages.isEmpty())
    }

    @Test fun checkBuild403RecordsErrorWithoutInventingAStaleBadge() = runTest {
        val api = FakeApi(
            caps = Capabilities(false),
            buildResponse = BuildProvenanceInfo(
                serial = "dev1",
                checkedAt = 100,
                stale = true,
                trackedPackages = 1,
                packages = listOf(PackageProvenanceInfo("com.example.app", status = "stale")),
            ),
        )
        val (pool, _) = newPool(api, role = Role.MONITOR)
        runCurrent()
        pool.onIntent(PoolIntent.CheckBuild("dev1")); runCurrent()
        assertTrue(pool.state.value.buildInfo.containsKey("dev1"), "the action is not gated on canForceFree")

        api.buildFail = DaemonRefusedException(403, "corral: monitor cannot screenshot:read dev1")
        pool.onIntent(PoolIntent.CheckBuild("dev1")); runCurrent()
        assertEquals(listOf("dev1", "dev1"), api.buildCalls)
        assertNull(pool.state.value.buildInfo["dev1"], "a failed check never leaves a stale badge behind")
        assertEquals(
            "corral: monitor cannot screenshot:read dev1",
            pool.state.value.buildError["dev1"],
        )
    }

    @Test fun ordinaryRefreshesNeverCallBuildProvenance() = runTest {
        val api = FakeApi(
            devicesResponse = devicesOf("dev1"),
            statusResponse = StatusResponse(listOf(DeviceStatus("dev1", null)), "/adb"),
        )
        val (pool, app) = newPool(api)
        runCurrent()
        app.onIntent(AppIntent.Frame(hello)); runCurrent()
        pool.onIntent(PoolIntent.RefreshDevices); runCurrent()
        pool.onIntent(PoolIntent.RefreshQueue); runCurrent()
        pool.onIntent(PoolIntent.RefreshDoctor); runCurrent()
        pool.onIntent(PoolIntent.RefreshEmulators); runCurrent()
        pool.onIntent(PoolIntent.Tick(5000)); runCurrent()
        app.onIntent(AppIntent.Frame(EventFrame("state.changed", listOf("devices"), 2))); runCurrent()

        assertTrue(api.buildCalls.isEmpty(), "ordinary pool refreshes never trigger build checks")
        assertTrue(pool.state.value.buildInfo.isEmpty())
        assertTrue(pool.state.value.buildError.isEmpty())
    }

    @Test fun selectorPartsParseTheDaemonShape() {
        assertEquals(listOf(SelectorPart.Any), selectorParts("[any]"))
        assertEquals(listOf(SelectorPart.Field("serial", "dev1")), selectorParts("[serial=dev1]"))
        assertEquals(listOf(SelectorPart.Field("model", "Pixel_6")), selectorParts("[model=Pixel_6]"))
        assertEquals(listOf(SelectorPart.Field("os", "13")), selectorParts("[os>=13]"))
        assertEquals(
            listOf(SelectorPart.Field("serial", "dev1"), SelectorPart.Field("model", "Pixel_6")),
            selectorParts("[serial=dev1 model=Pixel_6]"),
        )
    }
}
