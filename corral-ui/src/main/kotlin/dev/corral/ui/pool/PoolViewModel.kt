package dev.corral.ui.pool

import dev.corral.EventFrame
import dev.corral.ui.Capabilities
import dev.corral.ui.CorralApi
import dev.corral.ui.DaemonRefusedException
import dev.corral.ui.ScreenshotDeniedException
import dev.corral.ui.UiVersionSource
import dev.corral.ui.app.AppIntent
import dev.corral.ui.app.AppViewModel
import dev.corral.ui.app.effectiveCapabilities
import dev.corral.ui.architecture.BaseMviViewModel
import dev.corral.ui.config.versionMismatchHint
import dev.corral.ui.data.ClientLinkSource
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.ProbeOutcome
import dev.corral.ui.data.RecordFact
import dev.corral.ui.data.clientLinkLines
import dev.corral.ui.data.probeDaemon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PoolViewModel(
    private val api: () -> CorralApi?,
    private val app: AppViewModel,
    vmScope: CoroutineScope,
    /** Null disables the local client-link surface (the shipped daemon-side Doctor is unchanged). */
    private val clientLinkSource: ClientLinkSource? = null,
    /** Row 103's bounded `/api/status` probe; production wires [probeDaemon]. */
    private val daemonLinkProbe: (suspend (CorralApi) -> ProbeOutcome)? = null,
    /** Row 102's record parser, read independently of which input won the URL precedence. */
    private val recordFact: () -> RecordFact = { RecordFact.Absent },
    private val clock: () -> Long = { System.currentTimeMillis() },
) : BaseMviViewModel<PoolIntent, PoolState, PoolEffect>(vmScope) {

    private val thumbAttempted = mutableSetOf<String>()
    private val thumbLock = Mutex()
    private val clientLinkLock = Mutex()

    init {
        reduceState {
            copy(now = clock(), capabilities = capabilitiesNow())
        }
        vmScope.launch {
            app.frames.collect { frame ->
                try {
                    onFrame(frame)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun initialState() = PoolState()

    override fun onIntent(intent: PoolIntent) {
        when (intent) {
            PoolIntent.RefreshDevices -> fetch { refetchDevices() }
            PoolIntent.RefreshQueue -> fetch { refetchQueue() }
            PoolIntent.RefreshDoctor -> refreshDoctorAndClientLink()
            PoolIntent.RefreshEmulators -> fetch { refetchEmulators() }
            is PoolIntent.StartEmulator ->
                if (capabilitiesNow().canControlEmulators) startEmulator(intent.avd)
            is PoolIntent.StopEmulator ->
                if (capabilitiesNow().canControlEmulators) emulatorAction { it.emulatorStop(intent.avd, intent.force) }
            is PoolIntent.FetchThumbnail -> vmScope.launch { ensureThumbnail(intent.serial) }
            is PoolIntent.CheckBuild -> checkBuild(intent.serial)
            is PoolIntent.AskForceFree ->
                if (capabilitiesNow().canForceFree) reduceState { copy(confirmFree = intent.serial) }
            PoolIntent.ConfirmForceFree ->
                if (capabilitiesNow().canForceFree) confirmForceFree()
            PoolIntent.CancelForceFree -> reduceState { copy(confirmFree = null) }
            is PoolIntent.Tick -> reduceState { copy(now = intent.nowMs) }
        }
    }

    /**
     * The role-intersected capabilities, read at the moment of the intent: the UI hides what this
     * forbids, and the guard above refuses the same intents when they are invoked directly, before
     * any HTTP call is made.
     */
    private fun capabilitiesNow(): Capabilities =
        effectiveCapabilities(app.state.value.role, api()?.capabilities() ?: Capabilities(false))

    fun scrcpyFailed(serial: String, reason: String) {
        sendEffect(PoolEffect.ScrcpyFailed(serial, reason))
    }

    private fun fetch(block: suspend () -> Unit) {
        vmScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private fun startEmulator(avd: String) {
        if (avd in state.value.startingEmulators) return
        reduceState { copy(startingEmulators = startingEmulators + avd) }
        vmScope.launch {
            val client = api() ?: run {
                reduceState { copy(startingEmulators = startingEmulators - avd) }
                return@launch
            }
            try {
                client.emulatorStart(avd)
                refetchDevices()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DaemonRefusedException) {
                app.onIntent(AppIntent.DaemonRefused(e.status, e.reason))
                reduceState { copy(startingEmulators = startingEmulators - avd) }
            } catch (e: Exception) {
                sendEffect(PoolEffect.EmulatorActionFailed(e.message.orEmpty()))
                reduceState { copy(startingEmulators = startingEmulators - avd) }
            }
        }
    }

    private fun emulatorAction(call: suspend (CorralApi) -> Unit) {
        vmScope.launch {
            val client = api() ?: return@launch
            try {
                call(client)
                refetchDevices()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DaemonRefusedException) {
                app.onIntent(AppIntent.DaemonRefused(e.status, e.reason))
            } catch (e: Exception) {
                sendEffect(PoolEffect.EmulatorActionFailed(e.message.orEmpty()))
            }
        }
    }

    private suspend fun onFrame(f: EventFrame) {
        when (f.type) {
            "hello" -> refetchAll()
            "state.changed" -> when {
                f.resources.isEmpty() -> refetchAll()
                f.resources.any { it != "devices" && it != "queue" } -> refetchAll()
                else -> {
                    if ("devices" in f.resources) refetchDevices()
                    if ("queue" in f.resources) refetchQueue()
                }
            }
        }
    }

    private suspend fun refetchAll() {
        refetchDevices()
        refetchQueue()
    }

    private suspend fun refetchDevices() {
        val client = api() ?: return
        val status = client.status()
        app.onDaemonStatus(status.version, status.demo)
        val leases = status.devices.associate { it.serial to it.lease }
        val devices = client.devices()
        reduceState {
            copy(
                devices = devices.map { DeviceView(it, leases[it.serial]) },
                capabilities = capabilitiesNow(),
                demo = status.demo,
            )
        }
        devices.forEach { ensureThumbnail(it.serial) }
        // The client-link facts are local and independent of the daemon; gather them once the link
        // is known to answer, then only on Re-check (a CLI run must not fire on every state frame).
        vmScope.launch {
            try {
                refreshClientLink(force = false, daemon = ProbeOutcome.DaemonOk(status.version))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        refetchEmulators()
        refetchDoctor()
    }

    private suspend fun refetchEmulators() {
        val client = api() ?: return
        runCatching { client.emulators() }.getOrNull()?.let { list ->
            reduceState {
                val running = list.filter { it.runningSerials.isNotEmpty() }.map { it.avd }.toSet()
                copy(emulators = list, startingEmulators = startingEmulators - running)
            }
        }
    }

    private suspend fun refetchQueue() {
        val client = api() ?: return
        val queue = client.queue()
        reduceState { copy(queue = queue) }
    }

    private suspend fun refetchDoctor() {
        val client = api() ?: return
        runCatching { client.doctor() }.getOrNull()?.let { d -> reduceState { copy(doctor = d) } }
    }

    /**
     * Re-check: the local client-link facts are gathered first (they need no daemon), then the
     * daemon-side layers refresh as shipped, so a real local diagnosis is never held up by a dead
     * tunnel.
     */
    private fun refreshDoctorAndClientLink() {
        vmScope.launch {
            try {
                refreshClientLink(force = true, probe = true)
                refetchDoctor()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /**
     * One snapshot, three independent facts. [daemon] lets a status poll that already reached the
     * daemon supply the version without a second request; [probe] runs row 103's bounded probe for
     * the Host-guard classification a plain status call cannot give.
     */
    private suspend fun refreshClientLink(
        force: Boolean,
        daemon: ProbeOutcome? = null,
        probe: Boolean = false,
    ) {
        val source = clientLinkSource ?: return
        if (!force && state.value.clientLink != null) return
        if (!clientLinkLock.tryLock()) return
        try {
            val record = recordFact()
            if (!clientLinkApplies(record)) {
                if (force) reduceState { copy(clientLink = null) }
                return
            }
            reduceState { copy(clientLinkChecking = true) }
            val doctor = source.read()
            val link = if (probe) api()?.let { daemonLinkProbe?.invoke(it) } else daemon
            val version = (link as? ProbeOutcome.DaemonOk)?.version?.takeIf { it.isNotBlank() }
                ?: app.state.value.daemonVersion
            val hint = versionMismatchHint(UiVersionSource.version, version, app.state.value.role)
            reduceState { copy(clientLink = clientLinkLines(record, doctor, link, hint)) }
        } finally {
            reduceState { copy(clientLinkChecking = false) }
            clientLinkLock.unlock()
        }
    }

    /**
     * A plain host install (no record, loopback default) has no client link to diagnose and must
     * render byte-identically. Any record, or any non-default link source, is an agent machine.
     */
    private fun clientLinkApplies(record: RecordFact): Boolean =
        record != RecordFact.Absent || app.state.value.urlSource != LinkSource.DEFAULT

    private fun confirmForceFree() {
        val serial = state.value.confirmFree ?: return
        if (!state.value.capabilities.canForceFree) {
            reduceState { copy(confirmFree = null) }
            return
        }
        vmScope.launch {
            val client = api() ?: return@launch
            try {
                client.forceFree(serial)
                reduceState { copy(confirmFree = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DaemonRefusedException) {
                app.onIntent(AppIntent.DaemonRefused(e.status, e.reason))
            } catch (e: Exception) {
                sendEffect(PoolEffect.ForceFreeFailed(e.message.orEmpty()))
            }
        }
    }

    /**
     * Explicit per-device build check (DN-3): only ever runs on this intent, never on pool
     * refreshes, and is not gated on canForceFree: an ungranted monitor gets a 403 into [buildError].
     */
    private fun checkBuild(serial: String) {
        vmScope.launch {
            val client = api() ?: return@launch
            try {
                val info = client.buildProvenance(serial)
                reduceState {
                    copy(buildInfo = buildInfo + (serial to info), buildError = buildError - serial)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = when (e) {
                    is DaemonRefusedException -> e.reason?.takeIf { it.isNotBlank() }
                    else -> e.message?.takeIf { it.isNotBlank() }
                } ?: "build check failed"
                reduceState {
                    copy(buildInfo = buildInfo - serial, buildError = buildError + (serial to reason))
                }
            }
        }
    }

    private suspend fun ensureThumbnail(serial: String) {
        if (!thumbLock.withLock { thumbAttempted.add(serial) }) return
        vmScope.launch {
            try {
                val png = api()?.screenshot(serial) ?: return@launch
                reduceState { copy(thumbnails = thumbnails + (serial to png)) }
                if (state.value.devices.all { it.d.serial in state.value.thumbnails }) {
                    reduceState { copy(denied = false, deniedReason = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ScreenshotDeniedException) {
                thumbLock.withLock { thumbAttempted.remove(serial) }
                reduceState { copy(denied = true, deniedReason = e.reason ?: deniedReason) }
            } catch (_: Exception) {
                thumbLock.withLock { thumbAttempted.remove(serial) }
            }
        }
    }
}
