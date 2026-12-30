package dev.corral.ui.config

import dev.corral.Device
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.ApplyResult
import dev.corral.UpdateInfo
import dev.corral.UpdateReason
import dev.corral.UpdateState
import dev.corral.ui.AvdStatus
import dev.corral.ui.Capabilities
import dev.corral.ui.ConfigApiException
import dev.corral.ui.CorralApi
import dev.corral.ui.DaemonRefusedException
import dev.corral.ui.app.AppIntent
import dev.corral.ui.app.AppViewModel
import dev.corral.ui.app.Role
import dev.corral.ui.app.RoleSource
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.ConfigSetting
import dev.corral.ui.data.DoctorResponse
import dev.corral.ui.data.EnrollmentInfo
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.MachineInfo
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.PutConfigResponse
import dev.corral.ui.data.UiPrefs
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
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

@OptIn(ExperimentalCoroutinesApi::class)
class ConfigViewModelTest {

    private class FakeApi(
        var configResponse: ConfigResponse = response(),
        var configError: Exception? = null,
        var putResult: Result<PutConfigResponse> = Result.success(PutConfigResponse(restartRequired = false)),
        var updateResponse: UpdateInfo = UpdateInfo(currentVersion = "1.0.0", state = UpdateState.DISABLED),
        var updateError: Exception? = null,
        var machinesResponse: List<MachineInfo> = emptyList(),
        var machinesError: Exception? = null,
        var enrollmentResponse: List<EnrollmentInfo> = emptyList(),
        var enrollmentError: Exception? = null,
    ) : CorralApi {
        val putCalls = mutableListOf<Pair<Map<String, String>, ConfigRules?>>()
        val updateForces = mutableListOf<Boolean>()
        val updateQueue = ArrayDeque<UpdateInfo>()
        val machineCalls = mutableListOf<String>()
        var machinesCalls = 0
        var addResult: Result<MachineInfo>? = null
        var setResult: Result<MachineInfo>? = null
        var removeResult: Result<Unit>? = null
        var putGate: CompletableDeferred<Unit>? = null
        val enrollmentCalls = mutableListOf<String>()
        var enrollmentListCalls = 0
        var approveResult: Result<Unit>? = null
        var rejectResult: Result<Unit>? = null
        var approveError: Exception? = null
        var rejectError: Exception? = null

        override suspend fun config(): ConfigResponse = configError?.let { throw it } ?: configResponse
        override suspend fun update(force: Boolean): UpdateInfo {
            updateForces += force
            updateQueue.removeFirstOrNull()?.let { return it }
            return updateError?.let { throw it } ?: updateResponse
        }
        override suspend fun putConfig(settings: Map<String, String>, rules: ConfigRules?): Result<PutConfigResponse> {
            putCalls += settings to rules
            putGate?.await()
            return putResult
        }

        override suspend fun machines(): List<MachineInfo> {
            machinesCalls++
            machinesError?.let { throw it }
            return machinesResponse
        }
        override suspend fun addMachine(name: String, ip: String, role: String, note: String): Result<MachineInfo> {
            machineCalls += "add:$name:$ip:$role:$note"
            return addResult ?: Result.success(MachineInfo(name = name, ip = ip, role = role, note = note))
        }
        override suspend fun setMachine(name: String, enabled: Boolean?, role: String?, note: String?): Result<MachineInfo> {
            machineCalls += "set:$name:enabled=$enabled:role=$role:note=$note"
            return setResult ?: Result.success(
                MachineInfo(name = name, enabled = enabled ?: true, role = role ?: "monitor", note = note.orEmpty()),
            )
        }
        override suspend fun removeMachine(name: String): Result<Unit> {
            machineCalls += "remove:$name"
            return removeResult ?: Result.success(Unit)
        }
        override suspend fun enrollmentRequests(): List<EnrollmentInfo> {
            enrollmentListCalls++
            enrollmentCalls += "list"
            enrollmentError?.let { throw it }
            return enrollmentResponse
        }
        override suspend fun approveEnrollment(requestId: String, role: String): Result<Unit> {
            enrollmentCalls += "approve:$requestId:$role"
            approveError?.let { throw it }
            return approveResult ?: Result.success(Unit)
        }
        override suspend fun rejectEnrollment(requestId: String): Result<Unit> {
            enrollmentCalls += "reject:$requestId"
            rejectError?.let { throw it }
            return rejectResult ?: Result.success(Unit)
        }

        override suspend fun status(): StatusResponse = error("unused")
        override suspend fun devices(): List<Device> = error("unused")
        override suspend fun queue(): List<QueueEntry> = error("unused")
        override suspend fun screenshot(serial: String): ByteArray = error("unused")
        override suspend fun forceFree(serial: String) = error("unused")
        override suspend fun doctor(): DoctorResponse = error("unused")
        override suspend fun emulators(): List<AvdStatus> = error("unused")
        override suspend fun emulatorStart(avd: String) = error("unused")
        override suspend fun emulatorStop(avd: String, force: Boolean) = error("unused")
        override fun events(): Flow<String> = flow { error("unused") }
        override fun capabilities(): Capabilities = Capabilities(true)
    }

    private fun TestScope.newApp(api: FakeApi, role: Role = Role.HOST): AppViewModel =
        AppViewModel(
            { _, _, _ -> api },
            UiPrefs(createTempDirectory("cfgvm").resolve("ui.conf")),
            Prefs(), "http://x", "corral-ui", LinkSource.DEFAULT, backgroundScope,
            clock = { testScheduler.currentTime },
        )
            .also { it.onIntent(AppIntent.SetRole(role, RoleSource.DAEMON_CAPABILITY)) }

    private fun TestScope.newVm(api: FakeApi, role: Role = Role.HOST) =
        ConfigViewModel({ api }, newApp(api, role), backgroundScope)

    @Test fun loadPopulatesAndIsNotDirty() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        val loaded = vm.state.value.loaded
        assertNotNull(loaded)
        assertEquals(loaded.rules, vm.state.value.editing)
        assertEquals(mapOf("CORRAL_PORT" to "8798"), vm.state.value.settings)
        assertFalse(vm.state.value.dirty)
    }

    @Test fun failedLoadMarksLoadFailedAndLeavesLoadedNull() = runTest {
        val api = FakeApi(configError = RuntimeException("unreachable"))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertTrue(vm.state.value.loadFailed)
        assertNull(vm.state.value.loaded)
    }

    @Test fun editRulesSetsDirty() = runTest {
        val vm = newVm(FakeApi())
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditRules(ConfigRules(readonly = listOf("devices"), valueflags = listOf("-P"))))
        assertTrue(vm.state.value.dirty)
        assertEquals(listOf("-P"), vm.state.value.editing?.valueflags)
    }

    @Test fun editSettingSetsDirty() = runTest {
        val vm = newVm(FakeApi())
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        assertTrue(vm.state.value.dirty)
        assertEquals("9000", vm.state.value.settings["CORRAL_PORT"])
    }

    @Test fun theUpdateCheckSwitchLoadsTheStoredOffValue() = runTest {
        val api = FakeApi(configResponse = response(settings = listOf(
            ConfigSetting("CORRAL_UPDATE_CHECK", "off", "on", false),
        )))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()

        assertFalse(updateCheckEnabled(vm.state.value.settings.getValue("CORRAL_UPDATE_CHECK")))
    }

    @Test fun togglingTheUpdateCheckSwitchSavesTheOffLiteral() = runTest {
        val api = FakeApi(configResponse = response(settings = listOf(
            ConfigSetting("CORRAL_UPDATE_CHECK", "on", "on", false),
        )))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertTrue(updateCheckEnabled(vm.state.value.settings.getValue("CORRAL_UPDATE_CHECK")))

        vm.onIntent(ConfigIntent.EditSetting("CORRAL_UPDATE_CHECK", updateCheckValue(enabled = false)))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        assertEquals(mapOf("CORRAL_UPDATE_CHECK" to "off"), api.putCalls.single().first)
        assertEquals("off", vm.state.value.loaded?.settings?.single()?.value)
        assertFalse(vm.state.value.dirty)
    }

    @Test fun aGarbageStoredUpdateCheckReadsOnAndNormalizesOnTheNextSave() = runTest {
        val api = FakeApi(configResponse = response(settings = listOf(
            ConfigSetting("CORRAL_UPDATE_CHECK", "maybe", "on", false),
        )))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertTrue(
            updateCheckEnabled(vm.state.value.settings.getValue("CORRAL_UPDATE_CHECK")),
            "a value the daemon rejects reads ON, which is how it runs",
        )

        vm.onIntent(ConfigIntent.EditSetting("CORRAL_UPDATE_CHECK", updateCheckValue(enabled = false)))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        assertEquals("off", api.putCalls.single().first["CORRAL_UPDATE_CHECK"])
    }

    @Test fun savePutsTheDiffAndSurfacesWarningsAndRestart() = runTest {
        val api = FakeApi(putResult = Result.success(PutConfigResponse(restartRequired = true, warnings = listOf("CORRAL_ADB 'adb' is not on PATH"))))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        val editedRules = vm.state.value.loaded!!.rules.copy(valueflags = listOf("-L"))
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        vm.onIntent(ConfigIntent.EditRules(editedRules))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        val (settings, rules) = api.putCalls.single()
        assertEquals(mapOf("CORRAL_PORT" to "9000"), settings)
        assertEquals(editedRules, rules)
        assertEquals(listOf("CORRAL_ADB 'adb' is not on PATH"), vm.state.value.warnings)
        assertTrue(vm.state.value.restartRequired)
        assertFalse(vm.state.value.dirty)
        assertEquals(ConfigEffect.Saved(true), vm.effect.first())
    }

    @Test fun badRequestLandsInErrorsAndKeepsEditing() = runTest {
        val errors = listOf("CORRAL_PORT must be 1024 - 65535")
        val api = FakeApi(putResult = Result.failure(ConfigApiException(errors)))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "99200"))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        assertEquals(errors, vm.state.value.errors)
        assertEquals("99200", vm.state.value.settings["CORRAL_PORT"])
        assertTrue(vm.state.value.dirty)
        assertFalse(vm.state.value.saving)
        assertEquals(ConfigEffect.SaveFailed(errors), vm.effect.first())
    }

    @Test fun discardReturnsToLoaded() = runTest {
        val vm = newVm(FakeApi())
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        vm.onIntent(ConfigIntent.Discard)
        val loaded = vm.state.value.loaded!!
        assertEquals(loaded.rules, vm.state.value.editing)
        assertEquals(mapOf("CORRAL_PORT" to "8798"), vm.state.value.settings)
        assertFalse(vm.state.value.dirty)
    }

    @Test fun resetToDefaultsSetsSettingsMapWithoutSaving() = runTest {
        val api = FakeApi(
            configResponse = response(
                settings = listOf(
                    ConfigSetting("CORRAL_PORT", "9000", "8798", false),
                    ConfigSetting("CORRAL_DB", "/tmp/x.db", "~/.corral/corral.db", false),
                ),
            ),
        )
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.ResetToDefaults)
        assertEquals("8798", vm.state.value.settings["CORRAL_PORT"])
        assertEquals("~/.corral/corral.db", vm.state.value.settings["CORRAL_DB"])
        assertTrue(vm.state.value.dirty)
        assertTrue(api.putCalls.isEmpty())
    }

    @Test fun resetToDefaultsPreservesPendingRules() = runTest {
        val vm = newVm(FakeApi())
        vm.onIntent(ConfigIntent.Load); runCurrent()
        val edited = vm.state.value.loaded!!.rules.copy(valueflags = listOf("-L"))
        vm.onIntent(ConfigIntent.EditRules(edited))
        vm.onIntent(ConfigIntent.ResetToDefaults)
        assertEquals(edited, vm.state.value.editing)
        assertTrue(vm.state.value.dirty)
    }

    @Test fun loadPreservesUnsavedEditsWhenDirty() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        val original = vm.state.value.loaded
        val editedRules = original!!.rules.copy(valueflags = listOf("-L"))
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        vm.onIntent(ConfigIntent.EditRules(editedRules))

        api.configResponse = response(
            settings = listOf(ConfigSetting("CORRAL_PORT", "1234", "8798", false)),
            rules = ConfigRules(readonly = listOf("devices")),
        )
        vm.onIntent(ConfigIntent.Load); runCurrent()

        assertEquals("9000", vm.state.value.settings["CORRAL_PORT"])
        assertEquals(editedRules, vm.state.value.editing)
        assertTrue(vm.state.value.dirty)
        assertEquals(original, vm.state.value.loaded)
    }

    @Test fun reloadAfterCleanLoadRefreshesTheForm() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        api.configResponse = response(
            settings = listOf(ConfigSetting("CORRAL_PORT", "1234", "8798", false)),
            rules = ConfigRules(readonly = listOf("devices")),
        )
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertEquals("1234", vm.state.value.settings["CORRAL_PORT"])
        assertFalse(vm.state.value.dirty)
    }

    @Test fun genericSaveFailureReportsAnEmptyErrorList() = runTest {
        val api = FakeApi(putResult = Result.failure(RuntimeException("connection reset")))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        assertTrue(vm.state.value.errors.isEmpty())
        assertTrue(vm.state.value.dirty)
        assertEquals("9000", vm.state.value.settings["CORRAL_PORT"])
        assertEquals(ConfigEffect.SaveFailed(emptyList()), vm.effect.first())
    }

    @Test fun emptyReadonlySaveIsRefusedAndEditsKept() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertTrue(vm.state.value.loaded!!.rules.readonly.isNotEmpty())
        vm.onIntent(ConfigIntent.EditRules(vm.state.value.loaded!!.rules.copy(readonly = emptyList())))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        assertTrue(api.putCalls.isEmpty())
        assertTrue(vm.state.value.clearBlocked)
        assertTrue(vm.state.value.editing!!.readonly.isEmpty())
        assertTrue(vm.state.value.dirty)
    }

    @Test fun emptyValueflagsSaveIsRefused() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertTrue(vm.state.value.loaded!!.rules.valueflags.isNotEmpty())
        vm.onIntent(ConfigIntent.EditRules(vm.state.value.loaded!!.rules.copy(valueflags = emptyList())))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        assertTrue(api.putCalls.isEmpty())
        assertTrue(vm.state.value.clearBlocked)
        assertTrue(vm.state.value.dirty)
    }

    @Test fun inFlightEditSurvivesSaveSuccess() = runTest {
        val api = FakeApi()
        val gate = CompletableDeferred<Unit>()
        api.putGate = gate
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        vm.onIntent(ConfigIntent.Save); runCurrent()
        assertEquals(1, api.putCalls.size)

        vm.onIntent(ConfigIntent.EditRules(ConfigRules(valueflags = listOf("-L"))))
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_DB", "/tmp/x.db"))
        gate.complete(Unit); runCurrent()

        assertEquals(listOf("-L"), vm.state.value.editing?.valueflags)
        assertEquals("/tmp/x.db", vm.state.value.settings["CORRAL_DB"])
        assertTrue(vm.state.value.dirty)
        assertEquals(1, api.putCalls.size)
    }

    @Test fun resetRulesRestoresEditingFromLoaded() = runTest {
        val vm = newVm(FakeApi())
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditRules(ConfigRules(readonly = listOf("devices", "version"))))
        vm.onIntent(ConfigIntent.ResetRules)
        assertEquals(vm.state.value.loaded?.rules, vm.state.value.editing)
    }

    @Test fun identityListsRoundTripUntouchedOnSave() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        val loadedRules = vm.state.value.loaded!!.rules
        assertTrue(loadedRules.shell_skip.isNotEmpty())
        vm.onIntent(ConfigIntent.EditRules(loadedRules.copy(valueflags = listOf("-L"))))
        vm.onIntent(ConfigIntent.Save); runCurrent()
        assertEquals(loadedRules.shell_skip, api.putCalls.single().second?.shell_skip)
        assertEquals(loadedRules.init_floor, api.putCalls.single().second?.init_floor)
        assertEquals(ConfigEffect.Saved(false), vm.effect.first())
    }

    @Test fun saveWithoutChangesIsANoOp() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.Save); runCurrent()
        assertTrue(api.putCalls.isEmpty())
        assertTrue(vm.state.value.errors.isEmpty())
        assertEquals(ConfigEffect.Saved(false), vm.effect.first())
    }

    @Test fun checkUpdateFillsState() = runTest {
        val api = FakeApi(updateResponse = available("9.9.9"))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()

        assertEquals(UpdateState.UPDATE_AVAILABLE, vm.state.value.update?.state)
        assertEquals("9.9.9", vm.state.value.update?.latestVersion)
        assertFalse(vm.state.value.updateChecking)
        assertFalse(vm.state.value.updateCheckFailed)
        assertEquals(listOf(true), api.updateForces)   // "Check now" forces a fresh check
    }

    @Test fun installSpawnsTheCliDetachedAndWaitsForTheNewVersion() = runTest {
        val api = FakeApi(updateResponse = available("v9.9.9"))
        val spawned = mutableListOf<Pair<String, String?>>()
        val vm = ConfigViewModel({ api }, newApp(api), backgroundScope) { tag, repo ->
            spawned += tag to repo
            api.updateResponse = UpdateInfo(currentVersion = "9.9.9", state = UpdateState.CURRENT,
                latestVersion = "9.9.9")
            ApplyResult.Completed(emptyList())
        }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.AskInstall)
        assertTrue(vm.state.value.confirmInstall)

        vm.onIntent(ConfigIntent.ConfirmInstall)

        // The spawn is synchronous: it happened before any coroutine turn.
        assertEquals(listOf<Pair<String, String?>>("v9.9.9" to "ciszkin/corral"), spawned)
        assertTrue(vm.state.value.installing)
        advanceTimeBy(1_501); runCurrent()

        assertTrue(vm.state.value.installed)
        assertFalse(vm.state.value.installing)
        assertNull(vm.state.value.installError)
        assertEquals("9.9.9", vm.state.value.update?.currentVersion)
    }

    @Test fun relaunchesTheConsoleWhenTheDaemonAndTheDiskJarBothReportTheTarget() = runTest {
        val api = FakeApi(updateResponse = available("v9.9.9"))
        var relaunches = 0
        val vm = ConfigViewModel(
            { api }, newApp(api), backgroundScope,
            runningVersion = "1.0.0",
            onDiskVersion = { "9.9.9" },
            relaunchConsole = { relaunches++; true },
        ) { _, _ ->
            api.updateResponse = UpdateInfo(currentVersion = "9.9.9", state = UpdateState.CURRENT,
                latestVersion = "9.9.9")
            ApplyResult.Completed(emptyList())
        }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmInstall)
        advanceTimeBy(1_501); runCurrent()

        assertEquals(1, relaunches)
        assertTrue(vm.state.value.relaunching)
        assertTrue(vm.state.value.installed)
    }

    @Test fun doesNotRelaunchWhenTheDiskJarIsNotTheTarget() = runTest {
        val api = FakeApi(updateResponse = available("v9.9.9"))
        var relaunches = 0
        val vm = ConfigViewModel(
            { api }, newApp(api), backgroundScope,
            runningVersion = "1.0.0",
            onDiskVersion = { "1.0.0" },
            relaunchConsole = { relaunches++; true },
        ) { _, _ ->
            api.updateResponse = UpdateInfo(currentVersion = "9.9.9", state = UpdateState.CURRENT,
                latestVersion = "9.9.9")
            ApplyResult.Completed(emptyList())
        }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmInstall)
        advanceTimeBy(1_501); runCurrent()

        assertEquals(0, relaunches)
        assertFalse(vm.state.value.relaunching)
        assertTrue(vm.state.value.installed, "the mismatch hint still has a job to do")
    }

    @Test fun doesNotExitWhenTheConsoleArgvCannotBeDerived() = runTest {
        val api = FakeApi(updateResponse = available("v9.9.9"))
        var relaunches = 0
        val vm = ConfigViewModel(
            { api }, newApp(api), backgroundScope,
            runningVersion = "1.0.0",
            onDiskVersion = { "9.9.9" },
            relaunchConsole = { relaunches++; false },
        ) { _, _ ->
            api.updateResponse = UpdateInfo(currentVersion = "9.9.9", state = UpdateState.CURRENT,
                latestVersion = "9.9.9")
            ApplyResult.Completed(emptyList())
        }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmInstall)
        advanceTimeBy(1_501); runCurrent()

        assertEquals(1, relaunches, "it tried, and the failure is not a reason to close")
        assertFalse(vm.state.value.relaunching)
        assertTrue(vm.state.value.installed)
    }

    @Test fun installUpdateSurfacesAFailureHonestly() = runTest {
        val api = FakeApi(updateResponse = available("9.9.9"))
        val vm = ConfigViewModel({ api }, newApp(api), backgroundScope) { _, _ ->
            ApplyResult.Failed("could not find the corral CLI — expected /home/u/bin/corral")
        }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmInstall); runCurrent()

        assertFalse(vm.state.value.installed)
        assertFalse(vm.state.value.installing)
        assertTrue(vm.state.value.installError!!.contains("could not find the corral CLI"))
    }

    @Test fun installReleasesInstallingAndShowsErrorWhenTheApplierThrows() = runTest {
        val api = FakeApi(updateResponse = available("9.9.9"))
        val vm = ConfigViewModel({ api }, newApp(api), backgroundScope) { _, _ ->
            throw IOException("could not start the update: Permission denied")
        }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmInstall); runCurrent()

        assertFalse(vm.state.value.installing, "a throw must never latch installing")
        assertFalse(vm.state.value.installed)
        assertTrue(vm.state.value.installError!!.contains("Permission denied"), vm.state.value.installError!!)
    }

    @Test fun installTimeoutSaysTheUpdateIsStillRunningInTheBackground() = runTest {
        val api = FakeApi(updateResponse = available("9.9.9"))
        val vm = ConfigViewModel({ api }, newApp(api), backgroundScope) { _, _ -> ApplyResult.Completed(emptyList()) }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmInstall)
        advanceTimeBy(300_001); runCurrent()

        assertFalse(vm.state.value.installing)
        assertFalse(vm.state.value.installed)
        assertTrue(vm.state.value.installError!!.contains("background"), vm.state.value.installError!!)
    }

    @Test fun updateNotCheckedIsRetriedWithoutForce() = runTest {
        val api = FakeApi()
        api.updateQueue.addLast(
            UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UNKNOWN, reason = UpdateReason.NOT_CHECKED),
        )
        api.updateResponse = UpdateInfo(currentVersion = "1.0.0", state = UpdateState.CURRENT,
            latestVersion = "1.0.0")
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertEquals(listOf(false), api.updateForces)

        advanceTimeBy(1_501); runCurrent()

        assertEquals(listOf(false, false), api.updateForces)
        assertEquals(UpdateState.CURRENT, vm.state.value.update?.state)
        assertFalse(vm.state.value.updateCheckFailed)
    }

    @Test fun aTerminalUnknownIsAnAnswerAndIsNotRetried() = runTest {
        val api = FakeApi(
            updateResponse = UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UNKNOWN,
                reason = UpdateReason.UNREACHABLE),
        )
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()

        assertEquals(listOf(false), api.updateForces)
        assertEquals(UpdateReason.UNREACHABLE, vm.state.value.update?.reason)
    }

    @Test fun aThrowingDaemonIsRetried() = runTest {
        val api = FakeApi()
        api.updateError = IOException("connection refused")
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertEquals(listOf(false), api.updateForces)

        api.updateError = null
        advanceTimeBy(1_501); runCurrent()

        assertEquals(listOf(false, false), api.updateForces)
        assertEquals(UpdateState.DISABLED, vm.state.value.update?.state)
        assertFalse(vm.state.value.updateCheckFailed)
    }

    @Test fun aFreshCheckClearsTheInstalledCaption() = runTest {
        val api = FakeApi(updateResponse = available("9.9.9"))
        val vm = ConfigViewModel({ api }, newApp(api), backgroundScope) { _, _ ->
            api.updateResponse = UpdateInfo(currentVersion = "9.9.9", state = UpdateState.CURRENT,
                latestVersion = "9.9.9")
            ApplyResult.Completed(emptyList())
        }
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmInstall)
        advanceTimeBy(1_501); runCurrent()
        assertTrue(vm.state.value.installed)

        api.updateResponse = available("9.9.9")
        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()

        assertFalse(vm.state.value.installed, "a fresh state must not sit next to the stale caption")
        assertEquals(UpdateState.UPDATE_AVAILABLE, vm.state.value.update?.state)
    }

    @Test fun monitorRefusesEveryMutatingIntent() = runTest {
        val api = FakeApi(updateResponse = available("9.9.9"))
        val spawned = mutableListOf<String>()
        val vm = ConfigViewModel({ api }, newApp(api, Role.MONITOR), backgroundScope) { tag, _ ->
            spawned += tag
            ApplyResult.Completed(emptyList())
        }
        val effects = mutableListOf<ConfigEffect>()
        val collector = launch { vm.effect.collect { effects += it } }
        runCurrent()
        vm.onIntent(ConfigIntent.Load); runCurrent()
        val loaded = vm.state.value.loaded
        assertNotNull(loaded)

        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        vm.onIntent(ConfigIntent.EditRules(loaded.rules.copy(valueflags = listOf("-L"))))
        vm.onIntent(ConfigIntent.Save)
        vm.onIntent(ConfigIntent.AskInstall)
        vm.onIntent(ConfigIntent.ConfirmInstall); runCurrent()

        assertTrue(api.putCalls.isEmpty(), "a MONITOR never reaches PUT /api/config")
        assertTrue(spawned.isEmpty(), "a MONITOR never starts the update applier")
        assertFalse(vm.state.value.confirmInstall, "the Install dialog is unreachable")
        assertTrue(effects.none { it is ConfigEffect.Saved }, "Save must be refused, not a no-op success")
        assertFalse(vm.state.value.dirty)
        assertEquals(mapOf("CORRAL_PORT" to "8798"), vm.state.value.settings)
        assertEquals(loaded.rules, vm.state.value.editing)
        assertEquals(
            Capabilities(false, false, false, false), vm.state.value.capabilities,
            "the state carries the role-intersected capabilities the composables hide by",
        )
        collector.cancel()
    }

    /**
     * R1: the update-check switch is a mutating daemon setting, so the role gate reaches it too.
     * A MONITOR sees the current On/Off word but the intent is refused before any HTTP call, while
     * a HOST flips it into a pending edit — the gate is the role, not the setting.
     */
    @Test fun monitorCannotFlipTheUpdateCheckSwitch() = runTest {
        val api = FakeApi(response(settings = listOf(
            ConfigSetting("CORRAL_UPDATE_CHECK", "on", "on", false),
        )))
        val monitor = newVm(api, role = Role.MONITOR)
        monitor.onIntent(ConfigIntent.Load); runCurrent()

        monitor.onIntent(ConfigIntent.EditSetting("CORRAL_UPDATE_CHECK", "off")); runCurrent()

        assertEquals("on", monitor.state.value.settings["CORRAL_UPDATE_CHECK"], "the switch is inert for a MONITOR")
        assertFalse(monitor.state.value.dirty, "a refused flip never becomes a pending edit")
        assertTrue(api.putCalls.isEmpty(), "a MONITOR never reaches PUT /api/config")

        val host = newVm(api, role = Role.HOST)
        host.onIntent(ConfigIntent.Load); runCurrent()
        host.onIntent(ConfigIntent.EditSetting("CORRAL_UPDATE_CHECK", "off")); runCurrent()

        assertEquals("off", host.state.value.settings["CORRAL_UPDATE_CHECK"], "a HOST flips the same switch")
        assertTrue(host.state.value.dirty, "a HOST flip is a pending edit")
    }

    @Test fun daemon403RefusesWithoutSavingOrDemoting() = runTest {
        val api = FakeApi(putResult = Result.failure(DaemonRefusedException(403, "corral: local only")))
        val app = newApp(api, Role.HOST)
        val vm = ConfigViewModel({ api }, app, backgroundScope)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.EditSetting("CORRAL_PORT", "9000"))
        vm.onIntent(ConfigIntent.Save); runCurrent()

        assertTrue(app.state.value.refused)
        assertEquals(403, app.state.value.refusedStatus)
        assertEquals("corral: local only", app.state.value.refusedReason)
        assertEquals(Role.HOST, app.state.value.role, "a refusal never demotes the session")
        assertTrue(vm.state.value.errors.isEmpty(), "a refusal is not a field-validation error")
        assertFalse(vm.state.value.saving)
        assertTrue(vm.state.value.dirty, "the edit stays pending after a refusal")
    }

    @Test fun monitorKeepsReadIntents() = runTest {
        val api = FakeApi(updateResponse = available("9.9.9"))
        val vm = newVm(api, role = Role.MONITOR)

        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertNotNull(vm.state.value.loaded, "Load stays readable in MONITOR")
        assertFalse(vm.state.value.capabilities.canSaveConfig)

        vm.onIntent(ConfigIntent.CheckUpdate); runCurrent()
        assertEquals(UpdateState.UPDATE_AVAILABLE, vm.state.value.update?.state)
        assertEquals(listOf(false, true), api.updateForces, "the automatic Load check is followed by the forced one")

        vm.onIntent(ConfigIntent.CancelInstall)
        assertFalse(vm.state.value.confirmInstall)
    }

    @Test fun loadFetchesMachinesForRuleConsoleAndSkipsThemForMonitor() = runTest {
        val machines = listOf(MachineInfo("lab", "10.0.0.5", "monitor", note = "desk"))
        val hostApi = FakeApi(machinesResponse = machines)
        val host = newVm(hostApi)
        host.onIntent(ConfigIntent.Load); runCurrent()
        assertEquals(machines, host.state.value.machines)
        assertEquals(1, hostApi.machinesCalls)
        assertNull(host.state.value.machinesError)

        val monitorApi = FakeApi(machinesResponse = machines)
        val monitor = newVm(monitorApi, role = Role.MONITOR)
        monitor.onIntent(ConfigIntent.Load); runCurrent()
        assertTrue(monitor.state.value.machines.isEmpty())
        assertEquals(0, monitorApi.machinesCalls, "a MONITOR never calls /api/machines")
        assertNotNull(monitor.state.value.loaded)
    }

    @Test fun addMachineWithMonitorRoleCallsApiImmediatelyAndRefreshes() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        val added = MachineInfo("lab", "10.0.0.5", "monitor", note = "desk")
        api.machinesResponse = listOf(added)
        vm.onIntent(ConfigIntent.AddMachine("lab", "10.0.0.5", "monitor", "desk")); runCurrent()
        assertEquals(listOf("add:lab:10.0.0.5:monitor:desk"), api.machineCalls)
        assertEquals(2, api.machinesCalls, "add refreshes the machine list")
        assertEquals(listOf(added), vm.state.value.machines)
        assertNull(vm.state.value.machineRuleConfirm)
        assertNull(vm.state.value.machinesError)
    }

    @Test fun addMachineWithRuleRoleWaitsForConfirmation() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.AddMachine("rule-box", "10.0.0.9", "rule", "ops")); runCurrent()
        val pending = vm.state.value.machineRuleConfirm
        assertNotNull(pending)
        assertEquals("rule-box", pending.name)
        assertEquals("10.0.0.9", pending.ip)
        assertEquals("rule", pending.role)
        assertEquals("ops", pending.note)
        assertTrue(api.machineCalls.isEmpty(), "no add until ConfirmRuleChange")
        assertEquals(1, api.machinesCalls, "no refresh until ConfirmRuleChange")

        val added = MachineInfo("rule-box", "10.0.0.9", "rule", note = "ops")
        api.machinesResponse = listOf(added)
        vm.onIntent(ConfigIntent.ConfirmRuleChange); runCurrent()
        assertEquals(listOf("add:rule-box:10.0.0.9:rule:ops"), api.machineCalls)
        assertNull(vm.state.value.machineRuleConfirm)
        assertEquals(2, api.machinesCalls)
        assertEquals(listOf(added), vm.state.value.machines)
    }

    @Test fun assigningRuleRoleWaitsForConfirmationAndMonitorRoleCallsImmediately() = runTest {
        val api = FakeApi(machinesResponse = listOf(MachineInfo("lab", "10.0.0.5", "monitor", note = "desk")))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.SetMachineRole("lab", "rule")); runCurrent()
        val pending = vm.state.value.machineRuleConfirm
        assertNotNull(pending)
        assertEquals("lab", pending.name)
        assertEquals("10.0.0.5", pending.ip)
        assertEquals("rule", pending.role)
        assertEquals("desk", pending.note)
        assertTrue(api.machineCalls.isEmpty(), "no role update until ConfirmRuleChange")
        assertEquals(1, api.machinesCalls)

        api.machinesResponse = listOf(MachineInfo("lab", "10.0.0.5", "rule", note = "desk"))
        vm.onIntent(ConfigIntent.ConfirmRuleChange); runCurrent()
        assertEquals(listOf("set:lab:enabled=null:role=rule:note=null"), api.machineCalls)
        assertNull(vm.state.value.machineRuleConfirm)
        assertEquals(2, api.machinesCalls)

        vm.onIntent(ConfigIntent.SetMachineRole("lab", "monitor")); runCurrent()
        assertEquals("set:lab:enabled=null:role=monitor:note=null", api.machineCalls.last())
        assertEquals(3, api.machinesCalls)
        assertNull(vm.state.value.machineRuleConfirm)
    }

    @Test fun dismissRuleChangeClearsWithoutCallingTheApi() = runTest {
        val api = FakeApi(machinesResponse = listOf(MachineInfo("lab", "10.0.0.5", "monitor")))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.AddMachine("rule-box", "10.0.0.9", "rule", "")); runCurrent()
        assertNotNull(vm.state.value.machineRuleConfirm)
        vm.onIntent(ConfigIntent.DismissRuleChange); runCurrent()
        assertNull(vm.state.value.machineRuleConfirm)
        assertTrue(api.machineCalls.isEmpty())
        assertEquals(1, api.machinesCalls)

        vm.onIntent(ConfigIntent.SetMachineRole("lab", "rule")); runCurrent()
        assertNotNull(vm.state.value.machineRuleConfirm)
        vm.onIntent(ConfigIntent.DismissRuleChange); runCurrent()
        assertNull(vm.state.value.machineRuleConfirm)
        assertTrue(api.machineCalls.isEmpty())
        assertEquals(1, api.machinesCalls)
    }

    @Test fun enableDisableAndRemoveCallThroughAndRefresh() = runTest {
        val api = FakeApi(machinesResponse = listOf(MachineInfo("lab", "10.0.0.5", "monitor")))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.SetMachineEnabled("lab", false)); runCurrent()
        vm.onIntent(ConfigIntent.SetMachineEnabled("lab", true)); runCurrent()
        vm.onIntent(ConfigIntent.RemoveMachine("lab")); runCurrent()
        assertEquals(
            listOf(
                "set:lab:enabled=false:role=null:note=null",
                "set:lab:enabled=true:role=null:note=null",
                "remove:lab",
            ),
            api.machineCalls,
        )
        assertEquals(4, api.machinesCalls, "each mutation refreshes the machine list")
        assertNull(vm.state.value.machinesError)
    }

    @Test fun machinesLoadErrorLandsInMachinesErrorWithoutFailingConfigLoad() = runTest {
        val api = FakeApi(machinesError = RuntimeException("machines unavailable"))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertNotNull(vm.state.value.loaded)
        assertFalse(vm.state.value.loadFailed)
        assertEquals("machines unavailable", vm.state.value.machinesError)

        api.machinesError = null
        api.machinesResponse = listOf(MachineInfo("lab", "10.0.0.5", "monitor"))
        vm.onIntent(ConfigIntent.RefreshMachines); runCurrent()
        assertNull(vm.state.value.machinesError)
        assertEquals(api.machinesResponse, vm.state.value.machines)
        assertEquals(2, api.machinesCalls)
    }

    @Test fun machineMutationErrorLandsInMachinesError() = runTest {
        val api = FakeApi()
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        api.addResult = Result.failure(RuntimeException("machine 'lab' already exists"))
        vm.onIntent(ConfigIntent.AddMachine("lab", "10.0.0.5", "monitor", "")); runCurrent()
        assertEquals("machine 'lab' already exists", vm.state.value.machinesError)
        assertEquals(1, api.machinesCalls, "a failed mutation does not refresh")
    }

    @Test fun monitorCannotManageMachines() = runTest {
        val api = FakeApi(machinesResponse = listOf(MachineInfo("lab", "10.0.0.5", "monitor")))
        val vm = newVm(api, role = Role.MONITOR)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.RefreshMachines); runCurrent()
        vm.onIntent(ConfigIntent.AddMachine("lab", "10.0.0.5", "monitor", "")); runCurrent()
        vm.onIntent(ConfigIntent.SetMachineEnabled("lab", false)); runCurrent()
        vm.onIntent(ConfigIntent.SetMachineRole("lab", "rule")); runCurrent()
        vm.onIntent(ConfigIntent.RemoveMachine("lab")); runCurrent()
        vm.onIntent(ConfigIntent.ConfirmRuleChange); runCurrent()
        assertTrue(api.machineCalls.isEmpty())
        assertEquals(0, api.machinesCalls)
        assertNull(vm.state.value.machineRuleConfirm)
    }

    @Test fun loadFetchesEnrollmentRequestsForRuleConsoleAndNeverForMonitor() = runTest {
        val cards = listOf(card("r1", role = "rule"))
        val hostApi = FakeApi(enrollmentResponse = cards)
        val host = newVm(hostApi)
        host.onIntent(ConfigIntent.Load); runCurrent()
        assertEquals(cards, host.state.value.enrollmentRequests)
        assertEquals(1, hostApi.enrollmentListCalls)
        assertNull(host.state.value.enrollmentError)

        val monitorApi = FakeApi(enrollmentResponse = cards)
        val monitor = newVm(monitorApi, role = Role.MONITOR)
        monitor.onIntent(ConfigIntent.Load); runCurrent()
        assertTrue(monitor.state.value.enrollmentRequests.isEmpty())
        assertEquals(0, monitorApi.enrollmentListCalls, "a MONITOR never calls /api/enroll/requests")
        assertTrue(monitorApi.enrollmentCalls.isEmpty())
        assertNotNull(monitor.state.value.loaded)
    }

    @Test fun refreshEnrollmentRequestsUpdatesMetadataAndClearsError() = runTest {
        val first = card("r1", role = "rule", ageSeconds = 5)
        val api = FakeApi(enrollmentResponse = listOf(first))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        assertEquals(5, vm.state.value.enrollmentRequests.single().ageSeconds)

        val updated = first.copy(ageSeconds = 25, note = "updated")
        api.enrollmentResponse = listOf(updated, card("r2"))
        vm.onIntent(ConfigIntent.RefreshEnrollmentRequests); runCurrent()
        assertEquals(listOf(updated, card("r2")), vm.state.value.enrollmentRequests)
        assertNull(vm.state.value.enrollmentError)
        assertEquals(2, api.enrollmentListCalls)

        api.enrollmentError = RuntimeException("cards unavailable")
        vm.onIntent(ConfigIntent.RefreshEnrollmentRequests); runCurrent()
        assertEquals("cards unavailable", vm.state.value.enrollmentError)
        api.enrollmentError = null
        vm.onIntent(ConfigIntent.RefreshEnrollmentRequests); runCurrent()
        assertNull(vm.state.value.enrollmentError)
        assertEquals(listOf(updated, card("r2")), vm.state.value.enrollmentRequests)
    }

    @Test fun monitorEnrollmentIntentsAreInert() = runTest {
        val api = FakeApi(enrollmentResponse = listOf(card("r1", role = "rule")))
        val vm = newVm(api, role = Role.MONITOR)
        vm.onIntent(ConfigIntent.Load); runCurrent()

        vm.onIntent(ConfigIntent.RefreshEnrollmentRequests)
        vm.onIntent(ConfigIntent.ApproveEnrollment("r1", "monitor"))
        vm.onIntent(ConfigIntent.ApproveEnrollment("r1", "rule"))
        vm.onIntent(ConfigIntent.RejectEnrollment("r1"))
        vm.onIntent(ConfigIntent.ConfirmRuleChange)
        runCurrent()

        assertTrue(api.enrollmentCalls.isEmpty(), "a MONITOR reaches no enrollment route: ${api.enrollmentCalls}")
        assertEquals(0, api.machinesCalls)
        assertTrue(api.machineCalls.isEmpty())
        assertNull(vm.state.value.machineRuleConfirm)
    }

    @Test fun monitorApprovalOfRuleRequestedEnrollmentCallsImmediatelyThenRefreshesBothLists() = runTest {
        val machine = MachineInfo("lab", "10.0.0.5", "monitor")
        val api = FakeApi(
            machinesResponse = listOf(machine),
            enrollmentResponse = listOf(card("r1", role = "rule")),
        )
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        api.enrollmentCalls.clear()
        val afterApprove = listOf(card("r2"))
        val afterMachines = listOf(machine, MachineInfo("laptop", "100.64.0.9", "monitor"))
        api.enrollmentResponse = afterApprove
        api.machinesResponse = afterMachines

        vm.onIntent(ConfigIntent.ApproveEnrollment("r1", "monitor")); runCurrent()

        assertEquals(listOf("approve:r1:monitor", "list"), api.enrollmentCalls,
            "monitor approval calls approve first and then refreshes cards")
        assertEquals(2, api.machinesCalls, "successful approval also refreshes the machine list")
        assertEquals(afterApprove, vm.state.value.enrollmentRequests)
        assertEquals(afterMachines, vm.state.value.machines)
        assertNull(vm.state.value.machineRuleConfirm)
        assertNull(vm.state.value.enrollmentError)
    }

    @Test fun ruleApprovalWaitsForConfirmationThenApprovesRuleAndRefreshesBothLists() = runTest {
        val request = card("r1", role = "rule", ageSeconds = 9)
        val api = FakeApi(enrollmentResponse = listOf(request))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        api.enrollmentCalls.clear()

        vm.onIntent(ConfigIntent.ApproveEnrollment("r1", "rule")); runCurrent()

        assertTrue(api.enrollmentCalls.isEmpty(), "no approve or refresh before confirmation: ${api.enrollmentCalls}")
        assertEquals(1, api.machinesCalls)
        val pending = vm.state.value.machineRuleConfirm
        assertNotNull(pending, "rule grant surfaces the existing confirmation dialog state")
        assertEquals(request.name, pending.name)
        assertEquals(request.sourceIp, pending.ip)
        assertEquals("rule", pending.role)
        assertEquals(request.note, pending.note)

        api.enrollmentResponse = emptyList()
        vm.onIntent(ConfigIntent.ConfirmRuleChange); runCurrent()

        assertEquals(listOf("approve:r1:rule", "list"), api.enrollmentCalls)
        assertEquals(2, api.machinesCalls, "confirmed rule approval refreshes machines too")
        assertNull(vm.state.value.machineRuleConfirm)
        assertTrue(vm.state.value.enrollmentRequests.isEmpty())
    }

    @Test fun dismissRuleChangeForEnrollmentMakesNoApiCall() = runTest {
        val api = FakeApi(enrollmentResponse = listOf(card("r1", role = "rule")))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        vm.onIntent(ConfigIntent.ApproveEnrollment("r1", "rule")); runCurrent()
        assertNotNull(vm.state.value.machineRuleConfirm)
        api.enrollmentCalls.clear()

        vm.onIntent(ConfigIntent.DismissRuleChange); runCurrent()

        assertNull(vm.state.value.machineRuleConfirm)
        assertTrue(api.enrollmentCalls.isEmpty())
        assertEquals(1, api.machinesCalls)

        // A later ConfirmRuleChange with nothing pending must still be a no-op.
        vm.onIntent(ConfigIntent.ConfirmRuleChange); runCurrent()
        assertTrue(api.enrollmentCalls.isEmpty())
    }

    @Test fun rejectionCallsApiAndRefreshesCardsAndMachines() = runTest {
        val first = card("r1")
        val second = card("r2")
        val api = FakeApi(enrollmentResponse = listOf(first, second))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        api.enrollmentCalls.clear()
        api.enrollmentResponse = listOf(second)
        api.machinesResponse = listOf(MachineInfo("other", "10.0.0.6", "monitor"))

        vm.onIntent(ConfigIntent.RejectEnrollment("r1")); runCurrent()

        assertEquals(listOf("reject:r1", "list"), api.enrollmentCalls)
        assertEquals(2, api.machinesCalls)
        assertEquals(listOf(second), vm.state.value.enrollmentRequests)
        assertNull(vm.state.value.enrollmentError)
    }

    @Test fun enrollmentRefreshFailureKeepsLastCardsAndSetsOnlyEnrollmentError() = runTest {
        val cards = listOf(card("r1"), card("r2"))
        val api = FakeApi(enrollmentResponse = cards, machinesResponse = listOf(MachineInfo("lab", "10.0.0.5")))
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()

        api.enrollmentError = RuntimeException("enrollment list offline")
        vm.onIntent(ConfigIntent.RefreshEnrollmentRequests); runCurrent()

        assertEquals(cards, vm.state.value.enrollmentRequests, "a failed cards refresh keeps the last cards visible")
        assertEquals("enrollment list offline", vm.state.value.enrollmentError)
        assertNull(vm.state.value.machinesError, "a cards refresh failure sets only enrollmentError")
        assertFalse(vm.state.value.loadFailed)

        // Same guarantee when the failing cards refresh follows a successful approve.
        api.enrollmentError = null
        vm.onIntent(ConfigIntent.ApproveEnrollment("r1", "monitor")); runCurrent()
        assertNull(vm.state.value.enrollmentError)
        api.enrollmentError = RuntimeException("still offline")
        vm.onIntent(ConfigIntent.RejectEnrollment("r2")); runCurrent()
        assertEquals(cards, vm.state.value.enrollmentRequests)
        assertEquals("still offline", vm.state.value.enrollmentError)
        assertNull(vm.state.value.machinesError)
    }

    @Test fun enrollmentMutationFailureSurfacesErrorWithoutWipingCards() = runTest {
        val cards = listOf(card("r1"))
        val api = FakeApi(enrollmentResponse = cards)
        val vm = newVm(api)
        vm.onIntent(ConfigIntent.Load); runCurrent()
        api.enrollmentCalls.clear()

        api.approveResult = Result.failure(RuntimeException("enrollment request not found or not pending"))
        vm.onIntent(ConfigIntent.ApproveEnrollment("r1", "monitor")); runCurrent()
        assertEquals("enrollment request not found or not pending", vm.state.value.enrollmentError)
        assertEquals(cards, vm.state.value.enrollmentRequests)
        assertEquals(listOf("approve:r1:monitor"), api.enrollmentCalls, "a failed approve does not refresh")
    }

    @Test fun enrollmentRoleRefusalsReachAppDaemonRefusedWithoutDemotingSession() = runTest {
        val cards = listOf(card("r1"))
        val refreshApi = FakeApi(enrollmentResponse = cards)
        val refreshApp = newApp(refreshApi, Role.HOST)
        val refreshVm = ConfigViewModel({ refreshApi }, refreshApp, backgroundScope)
        refreshVm.onIntent(ConfigIntent.Load); runCurrent()
        refreshApi.enrollmentError = DaemonRefusedException(403, "corral: machine management is rule-only")
        refreshVm.onIntent(ConfigIntent.RefreshEnrollmentRequests); runCurrent()
        assertTrue(refreshApp.state.value.refused)
        assertEquals(403, refreshApp.state.value.refusedStatus)
        assertEquals("corral: machine management is rule-only", refreshApp.state.value.refusedReason)
        assertEquals(Role.HOST, refreshApp.state.value.role)
        assertEquals(cards, refreshVm.state.value.enrollmentRequests)

        val approveApi = FakeApi(enrollmentResponse = cards)
        val approveApp = newApp(approveApi, Role.HOST)
        val approveVm = ConfigViewModel({ approveApi }, approveApp, backgroundScope)
        approveVm.onIntent(ConfigIntent.Load); runCurrent()
        approveApi.approveError = DaemonRefusedException(403, "corral: machine management is rule-only")
        approveVm.onIntent(ConfigIntent.ApproveEnrollment("r1", "monitor")); runCurrent()
        assertTrue(approveApp.state.value.refused)
        assertEquals(403, approveApp.state.value.refusedStatus)
        assertEquals("corral: machine management is rule-only", approveApp.state.value.refusedReason)
        assertEquals(Role.HOST, approveApp.state.value.role)

        val rejectApi = FakeApi(enrollmentResponse = cards)
        val rejectApp = newApp(rejectApi, Role.HOST)
        val rejectVm = ConfigViewModel({ rejectApi }, rejectApp, backgroundScope)
        rejectVm.onIntent(ConfigIntent.Load); runCurrent()
        rejectApi.rejectError = DaemonRefusedException(401, "corral: authentication required")
        rejectVm.onIntent(ConfigIntent.RejectEnrollment("r1")); runCurrent()
        assertTrue(rejectApp.state.value.refused)
        assertEquals(401, rejectApp.state.value.refusedStatus)
        assertEquals("corral: authentication required", rejectApp.state.value.refusedReason)
        assertEquals(Role.HOST, rejectApp.state.value.role)

        // ConfirmRuleChange for a rule approval routes a thrown refusal through the same path.
        val confirmApi = FakeApi(enrollmentResponse = cards)
        val confirmApp = newApp(confirmApi, Role.HOST)
        val confirmVm = ConfigViewModel({ confirmApi }, confirmApp, backgroundScope)
        confirmVm.onIntent(ConfigIntent.Load); runCurrent()
        confirmVm.onIntent(ConfigIntent.ApproveEnrollment("r1", "rule")); runCurrent()
        assertNotNull(confirmVm.state.value.machineRuleConfirm)
        confirmApi.approveError = DaemonRefusedException(403, "corral: machine management is rule-only")
        confirmVm.onIntent(ConfigIntent.ConfirmRuleChange); runCurrent()
        assertTrue(confirmApp.state.value.refused)
        assertEquals(403, confirmApp.state.value.refusedStatus)
        assertEquals(Role.HOST, confirmApp.state.value.role)
        assertNull(confirmVm.state.value.machineRuleConfirm)
    }

    private fun card(
        requestId: String,
        role: String = "monitor",
        ageSeconds: Long = 5,
    ) = EnrollmentInfo(
        requestId = requestId,
        name = "laptop-$requestId",
        hostname = "desk-self",
        role = role,
        note = "from $requestId",
        sourceIp = "100.64.0.9",
        ageSeconds = ageSeconds,
        pendingExpiresAt = "2026-12-30T16:00:00Z",
    )

    private fun available(tag: String) =
        UpdateInfo(currentVersion = "1.0.0", state = UpdateState.UPDATE_AVAILABLE, latestVersion = tag,
            releaseUrl = "https://github.com/ciszkin/corral/releases/tag/$tag")

    private companion object {
        fun response(
            settings: List<ConfigSetting> = listOf(ConfigSetting("CORRAL_PORT", "8798", "8798", false)),
            rules: ConfigRules = ConfigRules(
                readonly = listOf("devices", "version"),
                valueflags = listOf("-P"),
                shell_skip = listOf("bash", "node"),
                init_floor = listOf("systemd"),
            ),
        ) = ConfigResponse(
            settings = settings,
            rules = rules,
            rulesPath = "/home/u/.config/corral/rules",
            envPath = "/home/u/.config/corral/env",
        )
    }
}
