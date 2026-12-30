package dev.corral.ui

import dev.corral.Device
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.UpdateInfo
import dev.corral.UpdateState
import dev.corral.ui.data.BuildProvenanceInfo
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.DoctorResponse
import dev.corral.ui.data.EnrollmentInfo
import dev.corral.ui.data.MachineInfo
import dev.corral.ui.data.PutConfigResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/** Client mirror of the daemon's `/api/emulators` row. `error` is the last log line, set only when the AVD is stopped. */
@Serializable
data class AvdStatus(val avd: String, val runningSerials: List<String>, val error: String? = null)

/** The daemon's last error line, or null when absent or blank. */
val AvdStatus.lastError: String? get() = error?.takeIf { it.isNotBlank() }

/**
 * What the UI may do — v1 is the single-operator world; the future swaps the provider for /api/whoami.
 * Every mutating flag defaults to [canForceFree] so the original one-argument construction keeps its
 * meaning; `daemonHost` is the daemon's own statement of authority and stays `null` until a daemon
 * advertises one, which the role resolver reads as MONITOR (fail-closed).
 */
data class Capabilities(
    val canForceFree: Boolean,
    val canSaveConfig: Boolean = canForceFree,
    val canControlEmulators: Boolean = canForceFree,
    val canInstallUpdate: Boolean = canForceFree,
    val daemonHost: Boolean? = null,
    val canManageMachines: Boolean = canSaveConfig,
)

/**
 * The daemon's 403 on screenshots: this owner is not in CORRAL_SCREENSHOT_OBSERVERS. Everything else is
 * transient. [reason] is the daemon's own denial text (naming the identity it saw), when the body was readable.
 */
class ScreenshotDeniedException(val reason: String? = null, cause: Throwable? = null) :
    Exception("screenshots denied by daemon policy", cause)

/** The daemon's 400 on a config PUT, carrying the per-key validation messages. */
class ConfigApiException(val errors: List<String>, cause: Throwable? = null) :
    Exception(errors.joinToString("; "), cause)

/** The daemon's 4xx on a machine route, carrying its own error message. */
class MachineApiException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * The daemon's 401/403 on a mutating route: the request was refused and nothing was written. This is
 * a role signal, not a connectivity failure — the session must not be demoted because of it, and the
 * screenshot policy denial keeps its own [ScreenshotDeniedException] type.
 */
class DaemonRefusedException(val status: Int, val reason: String?, cause: Throwable? = null) :
    Exception("daemon refused the mutating request (HTTP $status)", cause)

/** The daemon surface the UI consumes. Fake it in tests; `CorralClient` is the only real impl. */
interface CorralApi {
    suspend fun status(): StatusResponse
    suspend fun devices(): List<Device>
    suspend fun queue(): List<QueueEntry>
    suspend fun screenshot(serial: String): ByteArray
    suspend fun forceFree(serial: String)
    suspend fun config(): ConfigResponse
    suspend fun putConfig(settings: Map<String, String>, rules: ConfigRules?): Result<PutConfigResponse>
    /** The daemon's cached update check; [force] runs a fresh check instead of the cached one. */
    suspend fun update(force: Boolean = false): UpdateInfo =
        UpdateInfo(currentVersion = "", state = UpdateState.DISABLED)
    suspend fun doctor(): DoctorResponse
    suspend fun emulators(): List<AvdStatus>
    /** On-demand check of the device's installed packages against the daemon's install records. */
    suspend fun buildProvenance(serial: String): BuildProvenanceInfo = BuildProvenanceInfo(serial = serial)
    suspend fun emulatorStart(avd: String)
    suspend fun emulatorStop(avd: String, force: Boolean)
    /** The whitelisted machines; defaults keep fakes that predate machine management compiling. */
    suspend fun machines(): List<MachineInfo> = emptyList()
    suspend fun addMachine(name: String, ip: String, role: String, note: String): Result<MachineInfo> =
        Result.failure(UnsupportedOperationException("machine management is not supported"))
    suspend fun setMachine(
        name: String,
        enabled: Boolean? = null,
        role: String? = null,
        note: String? = null,
    ): Result<MachineInfo> =
        Result.failure(UnsupportedOperationException("machine management is not supported"))
    suspend fun removeMachine(name: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("machine management is not supported"))
    /** Pending credential-free enrollment cards; defaults keep older fakes compiling. */
    suspend fun enrollmentRequests(): List<EnrollmentInfo> = emptyList()
    suspend fun approveEnrollment(requestId: String, role: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("enrollment is not supported"))
    suspend fun rejectEnrollment(requestId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("enrollment is not supported"))
    /** One connection's frames; completes/throws on disconnect — reconnection is the store's job. */
    fun events(): Flow<String>
    fun capabilities(): Capabilities
    /**
     * Refresh the cached capability set from the daemon (`GET /api/whoami`). Default no-op so fakes
     * that only care about capabilities() stay valid; the real client fails closed on any failure.
     */
    suspend fun refreshCapabilities() {}
    fun close() {}
}
