package dev.corral

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
data class Device(val serial: String, val state: String,
                  val transport: String = transportOf(serial),
                  val model: String? = null, val osVersion: String? = null,
                  val avd: String? = null,
                  val booted: Boolean = transport != "emulator",
                  /** This emulator's AVD is alive but has never registered with adb past the boot
                   *  deadline. Visibility only — [usable] still refuses it. */
                  val wedged: Boolean = false,
                  val wedgeReason: String? = null,
                  /**
                   * A simulated device (`corral demo`). Additive and defaulted, so a client built
                   * before the field reads a new daemon safely; the demo label is what makes a fake
                   * pool unmistakable in every surface (plan §9, I7).
                   */
                  val demo: Boolean = false) {
    companion object {
        fun transportOf(serial: String) = when {
            serial.startsWith("emulator-") -> "emulator"
            serial.contains(":") -> "wifi"
            else -> "usb"
        }
    }
}

@Serializable
data class Lease(val serial: String, val owner: String, val pid: Long = 0,
                 val expiresAt: Long, val pendingAccept: Boolean = false,
                 val offeredAt: Long = 0,
                 /** Pids the holder registered as still driving this device — the command it started.
                  *  Survives the holder's own pid, so a SIGKILLed CLI does not free a live device. */
                 val pids: List<Long> = emptyList(),
                 /** The claimant's machine id; null means a legacy client, treated as local so the
                  *  PID check stays the old behaviour. A different id disables PID pruning. */
                 val hostId: String? = null)

@Serializable data class DeviceStatus(val serial: String, val lease: Lease?, val booted: Boolean = true)

/**
 * `/api/status`. [demo] is additive and defaulted: a daemon built before it decodes as a real one
 * on a new client, and a JSON body with it decodes on a client that ignores unknown keys (I7).
 */
@Serializable data class StatusResponse(val devices: List<DeviceStatus>, val adb: String,
                                         val version: String = "",
                                         val demo: Boolean = false,
                                         /** The JVM serving this port: a demo supervisor uses it to prove the answer is its own child. */
                                         val pid: Long = 0)

/** The four outcomes of a check, carried explicitly so a consumer cannot infer one from another field. */
@Serializable
enum class UpdateState { DISABLED, UNKNOWN, CURRENT, UPDATE_AVAILABLE }

/**
 * Why a check came back [UpdateState.UNKNOWN]. UNKNOWN has several honest causes — the feed was
 * never reached, it answered non-200, its tag was unreadable, or no check has run yet — and they
 * must not be collapsed into one sentence that asserts a cause the daemon did not observe.
 */
@Serializable
enum class UpdateReason { NOT_CHECKED, UNREACHABLE, HTTP_ERROR, UNPARSEABLE }

/**
 * The result of one update check. [state] is authoritative; [updateAvailable] and [checksEnabled]
 * are derived defaults that cannot disagree with it (the constructor refuses an inconsistent pair).
 * A failed or unreadable feed is [UpdateState.UNKNOWN] — never expressed as "up to date", which is
 * the lie this type exists to prevent. [latestVersion] is present iff [state] is CURRENT/UPDATE_AVAILABLE.
 * [reason] and [httpStatus] explain an UNKNOWN without over-claiming its cause, and are additive.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class UpdateInfo(
    @EncodeDefault val currentVersion: String = "",
    @EncodeDefault val state: UpdateState = UpdateState.UNKNOWN,
    @EncodeDefault val latestVersion: String? = null,
    @EncodeDefault val updateAvailable: Boolean = state == UpdateState.UPDATE_AVAILABLE,
    @EncodeDefault val releaseUrl: String? = null,
    @EncodeDefault val checksEnabled: Boolean = state != UpdateState.DISABLED,
    @EncodeDefault val reason: UpdateReason? = null,
    @EncodeDefault val httpStatus: Int? = null) {
    init {
        val known = state == UpdateState.CURRENT || state == UpdateState.UPDATE_AVAILABLE
        require(known == (latestVersion != null)) {
            "latestVersion must be present iff state is CURRENT or UPDATE_AVAILABLE (state=$state, latestVersion=$latestVersion)"
        }
        require((state == UpdateState.UPDATE_AVAILABLE) == updateAvailable) {
            "updateAvailable must be true iff state is UPDATE_AVAILABLE"
        }
        require((state != UpdateState.DISABLED) == checksEnabled) {
            "checksEnabled must be false iff state is DISABLED"
        }
        // an "update available" without a page to open renders a null URL; the parser already
        // guarantees both tag and url, so the wire must not smuggle in a half-object
        require(state != UpdateState.UPDATE_AVAILABLE || !releaseUrl.isNullOrBlank()) {
            "releaseUrl must be present when state is UPDATE_AVAILABLE"
        }
        require(reason == null || state == UpdateState.UNKNOWN) {
            "reason is only meaningful when state is UNKNOWN"
        }
        require(httpStatus == null || reason == UpdateReason.HTTP_ERROR) {
            "httpStatus is only meaningful with an HTTP_ERROR reason"
        }
    }
}

@Serializable data class QueueEntry(val position: Int, val owner: String, val selector: String,
    val waitedSeconds: Long, val deadlineIn: Long)

/**
 * One WS frame. [demo] rides the `hello` frame — the first thing any client reads — so a console
 * knows the pool is a simulation before it draws a device. Additive and defaulted (I7).
 */
@Serializable
data class EventFrame(val type: String, val resources: List<String> = emptyList(), val seq: Long = 0,
                      val demo: Boolean = false)
