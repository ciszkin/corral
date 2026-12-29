package dev.corral.ui.pool

import dev.corral.Device
import dev.corral.Lease
import dev.corral.QueueEntry
import dev.corral.ui.AvdStatus
import dev.corral.ui.Capabilities
import dev.corral.ui.architecture.MviEffect
import dev.corral.ui.architecture.MviIntent
import dev.corral.ui.architecture.MviState
import dev.corral.ui.data.BuildProvenanceInfo
import dev.corral.ui.data.ClientLinkSnapshot
import dev.corral.ui.data.DoctorResponse

data class DeviceView(val d: Device, val lease: Lease?) {
    val booting get() = d.state == "device" && !d.booted
    val usable: Boolean get() = d.state == "device" && d.booted
}

data class PoolState(
    val devices: List<DeviceView> = emptyList(),
    val queue: List<QueueEntry> = emptyList(),
    val emulators: List<AvdStatus> = emptyList(),
    val startingEmulators: Set<String> = emptySet(),
    val doctor: DoctorResponse? = null,
    /** Local client-link facts, gathered from the shipped doctor decision on this machine. */
    val clientLink: ClientLinkSnapshot? = null,
    /** A Re-check is gathering the local facts; the header shows the spinner. */
    val clientLinkChecking: Boolean = false,
    val thumbnails: Map<String, ByteArray?> = emptyMap(),
    /** Last on-demand build provenance check per serial (DN-3: last fetch only, no polling). */
    val buildInfo: Map<String, BuildProvenanceInfo> = emptyMap(),
    val buildError: Map<String, String> = emptyMap(),
    val denied: Boolean = false,
    val deniedReason: String? = null,
    val confirmFree: String? = null,
    /** Effective capabilities: the daemon's flags ANDed with the session role (MONITOR -> all false). */
    val capabilities: Capabilities = Capabilities(false),
    /** The daemon serves a simulated pool: live view is disabled and the pool is labelled (I7). */
    val demo: Boolean = false,
    val now: Long = 0,
) : MviState

sealed interface PoolIntent : MviIntent {
    data object RefreshDevices : PoolIntent
    data object RefreshQueue : PoolIntent
    data object RefreshDoctor : PoolIntent
    data object RefreshEmulators : PoolIntent
    data class StartEmulator(val avd: String) : PoolIntent
    data class StopEmulator(val avd: String, val force: Boolean) : PoolIntent
    data class FetchThumbnail(val serial: String) : PoolIntent
    data class CheckBuild(val serial: String) : PoolIntent
    data class AskForceFree(val serial: String) : PoolIntent
    data object ConfirmForceFree : PoolIntent
    data object CancelForceFree : PoolIntent
    data class Tick(val nowMs: Long) : PoolIntent
}

sealed interface PoolEffect : MviEffect {
    data class ScrcpyFailed(val serial: String, val reason: String) : PoolEffect
    data class ForceFreeFailed(val reason: String) : PoolEffect
    data class EmulatorActionFailed(val reason: String) : PoolEffect
}
