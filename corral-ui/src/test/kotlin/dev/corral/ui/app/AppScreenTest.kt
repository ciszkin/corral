package dev.corral.ui.app

import dev.corral.Device
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.UpdateInfo
import dev.corral.UpdateReason
import dev.corral.UpdateState
import dev.corral.ui.AvdStatus
import dev.corral.ui.Capabilities
import dev.corral.ui.CorralApi
import dev.corral.ui.CorralClient
import dev.corral.ui.UiVersionSource
import dev.corral.ui.config.ConfigIntent
import dev.corral.ui.config.ConfigViewModel
import dev.corral.ui.config.versionText
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.ConfigSetting
import dev.corral.ui.data.DoctorResponse
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.PutConfigResponse
import dev.corral.ui.data.UiPrefs
import dev.corral.ui.di.CorralModules
import dev.corral.ui.pool.PoolViewModel
import dev.corral.ui.resources.Res
import dev.corral.ui.resources.link_source_arg
import dev.corral.ui.resources.link_source_default
import dev.corral.ui.resources.link_source_env
import dev.corral.ui.resources.link_source_prefs
import dev.corral.ui.resources.link_source_record
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppScreenTest {

    @Test fun railHasTheSixSectionsInOrder() {
        assertEquals(
            listOf(
                AppSection.Devices, AppSection.Emulators, AppSection.Queue,
                AppSection.Doctor, AppSection.Rules, AppSection.Settings,
            ),
            AppSections,
        )
        AppSections.forEach {
            assertNotNull(it.icon)
            assertNotNull(it.label)
        }
    }

    // The real English banner: it already carries a dash clause, so the reason must go on its own line.
    private val deniedBanner = "screenshots denied — is this client named in the daemon's CORRAL_SCREENSHOT_OBSERVERS?"

    // The role test pins the exact phrase and the source tail independently of the bundle formatting.
    private val monitorBase = "MONITOR — mutating controls are hidden. This session is " +
        "read-only by convention, not enforced — a hidden button is not a security boundary."
    private val refusalBase =
        "The daemon refused a mutating request (HTTP %1\$d). Nothing was changed, and this session's " +
            "role did not change."

    @Test fun monitorBannerNamesItsInputsAndSaysItIsNotEnforced() {
        val text = monitorBannerText(monitorBase, roleSourceText(RoleSource.DEFAULT_NO_CAPABILITY))
        assertTrue(text.contains("read-only by convention, not enforced"), text)
        assertTrue(text.contains("no daemon capability"), text)
        assertTrue(
            monitorBannerText(monitorBase, roleSourceText(RoleSource.DAEMON_CAPABILITY)).contains("daemon capability"),
        )
    }

    /** Row 86: when the daemon answered, the banner must stop claiming the limit is merely conventional. */
    @Test fun aDaemonSourcedMonitorBannerSaysTheDaemonEnforcesIt() {
        val enforced = "MONITOR — this console reads the daemon but does not change it. " +
            "This session is read-only, enforced by the daemon."
        val text = monitorBannerText(enforced, roleSourceText(RoleSource.DAEMON_CAPABILITY))
        assertTrue(text.contains("enforced by the daemon"), text)
        assertTrue(text.contains("daemon capability"), text)
        assertFalse(text.contains("not enforced"), text)
    }

    @Test fun daemonRefusalBannerNamesStatusAndDoesNotSayRoleChanged() {
        val text = daemonRefusedBannerText(refusalBase, 403, "corral: local only")
        assertTrue(text.contains("403"), text)
        assertTrue(text.contains("corral: local only"), text)
        assertTrue(text.contains("role did not change"), text)
        assertFalse(text.contains("role changed"), "a refusal never claims the role moved: $text")
    }

    /**
     * The banner is a permanent fact of a MONITOR session: no dismiss state and no dependence on the
     * connection. This suite is headless, so the slot order is pinned against the screen's source —
     * the same idiom as [theUpdateBlockIsTheLastBodyBlockOfSettings].
     */
    @Test fun monitorBannerIsRenderedUnconditionallyAboveTheDenialBanners() {
        val file = Path.of("src/main/kotlin/dev/corral/ui/app/AppScreen.kt").toFile().readText()
        val monitor = file.indexOf("if (state.role == Role.MONITOR)")
        val denied = file.indexOf("if (poolState.denied)")
        assertTrue(monitor >= 0, "AppScreen.kt no longer renders the MONITOR banner from its role predicate")
        assertTrue(denied > monitor, "the MONITOR banner must sit above the screenshot denial: $monitor vs $denied")
        assertFalse(file.contains("dismissMonitor"), "the banner carries no dismiss state")
    }

    @Test fun deniedBannerPutsTheDaemonReasonOnItsOwnLine() {
        val reason = "corral: strict screenshots: dev1 is not leased by wrong-operator — " +
            "if wrong-operator is an observer, add it to CORRAL_SCREENSHOT_OBSERVERS; if it is a usable " +
            "device, corral claim dev1 first, or set CORRAL_SCREENSHOTS=open"
        assertEquals(
            "$deniedBanner\n$reason",
            deniedBannerText(deniedBanner, reason),
        )
    }

    @Test fun deniedBannerFallsBackToTheLocalizedStringAlone() {
        assertEquals(deniedBanner, deniedBannerText(deniedBanner, null))
        assertEquals(deniedBanner, deniedBannerText(deniedBanner, "  "))
    }

    @Test fun statusBarShowsTheDaemonVersionWhenKnown() {
        assertEquals(
            "connected (seq 0) — http://127.0.0.1:8798 [default] · v1.2.3",
            statusBarText("connected (seq 0)", "http://127.0.0.1:8798", "1.2.3", "default"),
        )
    }

    @Test fun statusBarOmitsTheVersionWhenUnknown() {
        assertEquals(
            "connected (seq 0) — http://127.0.0.1:8798 [default]",
            statusBarText("connected (seq 0)", "http://127.0.0.1:8798", "", "default"),
        )
        assertEquals(
            "disconnected — view is stale — http://127.0.0.1:8798 [default]",
            statusBarText("disconnected — view is stale", "http://127.0.0.1:8798", "   ", "default"),
        )
    }

    @Test fun statusBarShowsTheUntaggedBuildPlaceholder() {
        assertEquals(
            "connected (seq 0) — http://127.0.0.1:8798 [default] · v0.0.0-dev",
            statusBarText("connected (seq 0)", "http://127.0.0.1:8798", "0.0.0-dev", "default"),
        )
    }

    @Test fun statusBarNamesTheWinningSource() = assertEquals(
        "connected (seq 0) — http://127.0.0.1:8798 [record] · v1.2.3",
        statusBarText("connected (seq 0)", "http://127.0.0.1:8798", "1.2.3", "record"),
    )

    @Test fun eachSourceMapsToItsOwnLabelResource() {
        assertEquals(Res.string.link_source_arg, sourceLabelRes(LinkSource.ARG))
        assertEquals(Res.string.link_source_env, sourceLabelRes(LinkSource.ENV))
        assertEquals(Res.string.link_source_record, sourceLabelRes(LinkSource.RECORD))
        assertEquals(Res.string.link_source_prefs, sourceLabelRes(LinkSource.PREFS))
        assertEquals(Res.string.link_source_default, sourceLabelRes(LinkSource.DEFAULT))
    }

    @Test fun settingsRowsReadTheirOwnVersionSources() {
        val unknown = "unknown"
        assertEquals("1.2.3", versionText(AppState(daemonVersion = "1.2.3").daemonVersion, unknown))
        assertEquals(unknown, versionText(AppState().daemonVersion, unknown))
        assertEquals(UiVersionSource.version, versionText(UiVersionSource.version, unknown))
    }

    // The pill is the update entry point: tapping it must land on the update block, not on the
    // Settings header, because the block is what carries "Check now" and "Install".
    @Test fun updatePillNavigatesToTheUpdateBlockInSettings() {
        val target = updatePillScroll(
            UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UPDATE_AVAILABLE,
                latestVersion = "v9.9.9", releaseUrl = "https://example/9.9.9"),
        )
        assertNotNull(target)
        assertEquals(AppSection.Settings, AppSections[target.sectionIndex],
            "the update block lives in Settings")
        assertEquals(SCROLL_TO_SECTION_END, target.offsetPx)
        assertTrue(target.offsetPx > 0, "a zero offset would stop at the Settings header")
    }

    @Test fun updatePillDoesNothingWhenNoUpdateIsAvailable() {
        assertNull(updatePillScroll(null))
        assertNull(updatePillScroll(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.DISABLED)))
        assertNull(updatePillScroll(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UNKNOWN,
            reason = UpdateReason.NOT_CHECKED)))
        assertNull(updatePillScroll(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.CURRENT,
            latestVersion = "1.0.0")))
        // An available state with no usable version renders no pill either, so it must not navigate.
        assertNull(updatePillScroll(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UPDATE_AVAILABLE,
            latestVersion = "v", releaseUrl = "https://example/v")))
    }

    /**
     * The pill's scroll reaches the update block by running the Settings section along to its end, so
     * that block has to stay the section's last body block, just above the footer. A Compose scroll
     * would need a window to prove that for real, and this suite is headless (see AGENTS.md), so the
     * invariant is pinned against the section's own source: reorder SettingsSection and this row
     * fails instead of the pill silently landing on the daemon settings.
     */
    @Test fun theUpdateBlockIsTheLastBodyBlockOfSettings() {
        val file = Path.of("src/main/kotlin/dev/corral/ui/config/SettingsSection.kt").toFile().readText()
        val start = file.indexOf("fun SettingsSection(")
        val next = file.indexOf("@Composable", start + 1)
        assertTrue(start >= 0, "SettingsSection.kt no longer declares fun SettingsSection(")
        val body = file.substring(start, if (next > start) next else file.length)
        val groups = body.indexOf("DaemonGroup(")
        val update = body.indexOf("UpdateGroup(")
        val footer = body.indexOf("SettingsFooter(")
        assertTrue(groups in 0 until update, "the update block must follow the daemon group: $update")
        assertTrue(footer > update, "the update block must precede the footer: $update vs $footer")
    }

    /**
     * The other half of the acceptance: every mutating control is absent for a MONITOR — not
     * greyed — and each one sits behind the effective capability that the ViewModel also refuses
     * against. Headless suite, so the wiring is pinned against each section's source.
     */
    @Test fun mutatingControlsAreHiddenForMonitor() {
        fun source(path: String) = Path.of("src/main/kotlin/dev/corral/ui/$path").toFile().readText()

        val devices = source("pool/DevicesSection.kt")
        assertTrue(devices.contains("canForceFree = state.capabilities.canForceFree"), "force-free is role-gated")

        val emulators = source("pool/EmulatorsSection.kt")
        val emulatorGate = emulators.indexOf("if (canControl)")
        val startButton = emulators.indexOf("Button(onClick = onStart")
        assertTrue(emulatorGate >= 0, "EmulatorsSection lost its canControlEmulators gate")
        assertTrue(startButton > emulatorGate, "the Start/Stop row must sit inside the gate")

        val rules = source("config/RulesSection.kt")
        assertTrue(
            rules.contains("if (loaded != null && state.capabilities.canSaveConfig) RulesFooter"),
            "the Rules footer is the daemon-mutating surface",
        )
        val addRow = rules.indexOf("if (editable) {")
        val addButton = rules.indexOf("TextButton(onClick = {")
        assertTrue(addRow >= 0 && addButton > addRow, "the add-flag row leaves with the footer")

        val settings = source("config/SettingsSection.kt")
        assertTrue(
            settings.contains("if (state.capabilities.canSaveConfig) {"),
            "the Settings footer is the daemon-mutating surface",
        )
        val installGate = settings.indexOf("if (state.capabilities.canInstallUpdate) {")
        val installButton = settings.indexOf("ConfigIntent.AskInstall")
        assertTrue(installGate >= 0 && installButton > installGate, "the Install button is role-gated")
        assertTrue(settings.contains("enabled = canSaveConfig"), "client fields take the role gate")
        assertTrue(settings.contains("readOnly = !enabled"), "a read-only field stays legible, not disabled")
    }

    /**
     * Row 103's connection editor is a mutating surface (record + ui.conf + reconnect), so row 104's
     * MONITOR gate reaches it in both places it renders, while the ViewModel refuses the same intent
     * (see `AppViewModelTest.aMonitorCannotApplyTheConnection`). Headless suite: pin the wiring
     * against the sources, as [mutatingControlsAreHiddenForMonitor] does.
     */
    @Test fun connectionEditorIsRoleGatedForMonitor() {
        fun source(path: String) = Path.of("src/main/kotlin/dev/corral/ui/$path").toFile().readText()

        val dialog = source("app/ConnectionDialog.kt")
        val canMutate = dialog.indexOf("val canMutate = state.role == Role.HOST")
        assertTrue(canMutate >= 0, "the connection dialog lost its HOST-positive role gate")
        val toggleGate = dialog.indexOf("if (canMutate) {", canMutate)
        val toggle = dialog.indexOf("ConnectionApplyToggle(", canMutate)
        assertTrue(toggleGate > canMutate && toggle > toggleGate, "the record consent must sit inside the gate")
        val confirm = dialog.indexOf("confirmButton = {")
        val applyGate = dialog.indexOf("if (canMutate) {", confirm)
        val apply = dialog.indexOf("AppIntent.Connect(", confirm)
        assertTrue(confirm >= 0 && applyGate > confirm, "Apply has its own role gate")
        assertTrue(apply > applyGate, "the Apply/Save button must sit inside the gate, absent for a MONITOR")

        val settings = source("config/SettingsSection.kt")
        val settingsGate = settings.indexOf("if (canSaveConfig) {")
        val settingsToggle = settings.indexOf("ConnectionApplyToggle(", settingsGate)
        assertTrue(settingsGate >= 0 && settingsToggle > settingsGate,
            "the Settings copy of the record consent is role-gated too")
    }

    /**
     * Phase-2 enrollment refresh loop: one LaunchedEffect, keyed by connected + effective
     * canManageMachines, delaying 2 s between RefreshEnrollmentRequests intents so ConfigIntent.Load
     * remains the first fetch and a MONITOR or disconnected session runs no loop at all.
     */
    @Test fun enrollmentRefreshLoopIsKeyedByConnectedAndEffectiveMachineAdminCapability() {
        val file = Path.of("src/main/kotlin/dev/corral/ui/app/AppScreen.kt").toFile().readText()
        val intentIdx = file.indexOf("ConfigIntent.RefreshEnrollmentRequests")
        assertTrue(intentIdx >= 0, "AppScreen must send ConfigIntent.RefreshEnrollmentRequests")
        assertEquals(intentIdx, file.lastIndexOf("ConfigIntent.RefreshEnrollmentRequests"),
            "exactly one enrollment refresh loop in AppScreen")

        val effectStart = file.lastIndexOf("LaunchedEffect(", intentIdx)
        assertTrue(effectStart >= 0, "RefreshEnrollmentRequests must be driven from a LaunchedEffect")
        val headerEnd = file.indexOf(") {", effectStart)
        assertTrue(headerEnd in (effectStart + 1) until intentIdx, "effect header precedes its body")
        val effectEnd = file.indexOf("\n    }", intentIdx)
        assertTrue(effectEnd > intentIdx)
        val header = file.substring(effectStart, headerEnd)
        val body = file.substring(headerEnd, effectEnd)

        assertTrue(header.contains("Connection.Connected"), "effect keyed by connected state: $header")
        assertTrue(header.contains("configState.capabilities.canManageMachines"),
            "effect keyed by effective canManageMachines: $header")
        assertTrue(body.contains("Connection.Connected") && body.contains("configState.capabilities.canManageMachines"),
            "loop body guards on connected and effective canManageMachines: $body")

        val delayIdx = body.indexOf("delay(2000)")
        val sendIdx = body.indexOf("config.onIntent(ConfigIntent.RefreshEnrollmentRequests)")
        assertTrue(delayIdx >= 0, "loop delays 2000 ms: $body")
        assertTrue(sendIdx > delayIdx, "the loop delays 2 s before refreshing; Load does the first fetch: $body")
    }

    @Test fun updatePillOnlyRendersWhenAnUpdateIsAvailable() {
        assertNull(updatePillVersion(null))
        assertNull(updatePillVersion(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.DISABLED)))
        assertNull(updatePillVersion(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UNKNOWN,
            reason = UpdateReason.NOT_CHECKED)))
        assertNull(updatePillVersion(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.CURRENT, latestVersion = "1.0.0")))
        assertEquals(
            "9.9.9",
            updatePillVersion(UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UPDATE_AVAILABLE,
                latestVersion = "v9.9.9", releaseUrl = "https://example/9.9.9")),
        )
    }

    @Test fun koinWiresTheViewModel() {
        val prefsStore = UiPrefs(createTempDirectory("koin").resolve("ui.conf"))
        val koin = startKoin {
            modules(
                CorralModules.dataModule(CoroutineScope(SupervisorJob()), Prefs(), prefsStore),
                CorralModules.vmModule(
                    { url, owner, _ -> CorralClient(url, owner) }, "http://127.0.0.1:8798", "corral-ui",
                    LinkSource.DEFAULT,
                ),
            )
        }.koin
        try {
            assertNotNull(koin.get<AppViewModel>())
            assertNotNull(koin.get<PoolViewModel>())
            assertNotNull(koin.get<ConfigViewModel>())
        } finally {
            stopKoin()
        }
    }

    /** Minimal real-API fake for the Koin-wired update-check switch test. */
    private class SwitchApi(private val daemonHost: Boolean) : CorralApi {
        val putCalls = mutableListOf<Pair<Map<String, String>, ConfigRules?>>()

        override suspend fun config(): ConfigResponse = ConfigResponse(
            settings = listOf(ConfigSetting("CORRAL_UPDATE_CHECK", "on", "on", false)),
            rules = ConfigRules(),
            rulesPath = "/fake/rules",
            envPath = "/fake/env",
        )

        override suspend fun putConfig(
            settings: Map<String, String>,
            rules: ConfigRules?,
        ): Result<PutConfigResponse> {
            putCalls += settings to rules
            return Result.success(PutConfigResponse(restartRequired = false))
        }

        override suspend fun status(): StatusResponse = StatusResponse(emptyList(), "/fake/adb", version = "0.1.9")
        override suspend fun devices(): List<Device> = emptyList()
        override suspend fun queue(): List<QueueEntry> = emptyList()
        override suspend fun screenshot(serial: String): ByteArray = error("unused")
        override suspend fun forceFree(serial: String) = error("unused")
        override suspend fun doctor(): DoctorResponse = DoctorResponse("/fake/adb", emptyList())
        override suspend fun emulators(): List<AvdStatus> = emptyList()
        override suspend fun emulatorStart(avd: String) = error("unused")
        override suspend fun emulatorStop(avd: String, force: Boolean) = error("unused")
        override fun events(): Flow<String> = flow { }
        override fun capabilities(): Capabilities = Capabilities(true, daemonHost = daemonHost)
    }

    /**
     * F5: the update-check switch's role wiring is proved through the real Koin modules instead of
     * a source-text grep. A daemon-advertised HOST holds a Koin-resolved ConfigViewModel that loads
     * the setting and saves the flipped `off` literal; a MONITOR's resolved view model refuses the
     * same intent before any PUT.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun koinWiredUpdateCheckSwitchHonoursTheRoleGateEndToEnd() = runTest {
        val hostApi = SwitchApi(daemonHost = true)
        val hostKoin = startKoin {
            modules(
                CorralModules.dataModule(backgroundScope, Prefs(), UiPrefs(createTempDirectory("koin-host").resolve("ui.conf"))),
                CorralModules.vmModule({ _, _, _ -> hostApi }, "http://127.0.0.1:8798", "corral-ui", LinkSource.DEFAULT),
            )
        }.koin
        try {
            val app = hostKoin.get<AppViewModel>()
            val config = hostKoin.get<ConfigViewModel>()
            app.start(); runCurrent()
            assertEquals(Role.HOST, app.state.value.role, "the daemon host bit promotes the session")
            config.onIntent(ConfigIntent.Load); runCurrent()
            assertEquals("on", config.state.value.settings["CORRAL_UPDATE_CHECK"])
            config.onIntent(ConfigIntent.EditSetting("CORRAL_UPDATE_CHECK", "off")); runCurrent()
            config.onIntent(ConfigIntent.Save); runCurrent()
            assertEquals(
                mapOf("CORRAL_UPDATE_CHECK" to "off"),
                hostApi.putCalls.single().first,
                "a HOST's Koin-wired config view model saves the flipped update-check value",
            )
        } finally {
            stopKoin()
        }

        val monitorApi = SwitchApi(daemonHost = false)
        val monitorKoin = startKoin {
            modules(
                CorralModules.dataModule(backgroundScope, Prefs(), UiPrefs(createTempDirectory("koin-monitor").resolve("ui.conf"))),
                CorralModules.vmModule({ _, _, _ -> monitorApi }, "http://127.0.0.1:8798", "corral-ui", LinkSource.DEFAULT),
            )
        }.koin
        try {
            val app = monitorKoin.get<AppViewModel>()
            val config = monitorKoin.get<ConfigViewModel>()
            app.start(); runCurrent()
            assertEquals(Role.MONITOR, app.state.value.role)
            config.onIntent(ConfigIntent.Load); runCurrent()
            config.onIntent(ConfigIntent.EditSetting("CORRAL_UPDATE_CHECK", "off")); runCurrent()
            config.onIntent(ConfigIntent.Save); runCurrent()
            assertEquals("on", config.state.value.settings["CORRAL_UPDATE_CHECK"], "a MONITOR's switch intent is refused")
            assertTrue(monitorApi.putCalls.isEmpty(), "a MONITOR never reaches PUT /api/config")
        } finally {
            stopKoin()
        }
    }
}
