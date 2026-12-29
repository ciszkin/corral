package dev.corral.ui.app

import dev.corral.EventFrame
import dev.corral.ui.architecture.MviIntent
import dev.corral.ui.architecture.MviState
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.ProbeState
import dev.corral.ui.theme.ThemeMode

sealed interface Connection {
    data class Connected(val seq: Long) : Connection
    data object Connecting : Connection
    data class Disconnected(val sinceMs: Long) : Connection
}

data class AppState(
    val connection: Connection = Connection.Connecting,
    val seq: Long = -1,
    val url: String = "",
    val urlSource: LinkSource = LinkSource.DEFAULT,
    /** The ADB server socket this client last saved, mirroring the record's second key. */
    val adbSocket: String = "",
    /** Whether the next connection save also writes this machine's two-key record. */
    val applyToGates: Boolean = false,
    /** Environment variables (`CORRAL_URL`, `ADB_SERVER_SOCKET`) that outrank both files here. */
    val envShadow: List<String> = emptyList(),
    /** The last connection test's separate daemon/socket verdicts. */
    val probe: ProbeState = ProbeState(),
    /** `<step>: <reason>` for the last failed apply; null after a success or a dismissal. */
    val applyError: String? = null,
    /**
     * The bearer this session presents. In-memory only: a local console starts with the access
     * file's rule token; a remote console types its monitor token here, and it is never persisted
     * (`ui.conf` is not 0600).
     */
    val sessionToken: String = "",
    val daemonVersion: String = "",
    /**
     * The daemon serves a simulated pool (`corral demo`). Set from the hello frame and from the
     * `/api/status` poll, and cleared whenever the socket drops — a stale DEMO banner would be a
     * worse lie than none (I7).
     */
    val demo: Boolean = false,
    val useDark: Boolean = true,
    val prefs: Prefs = Prefs(),
    val lastUpdatedMs: Long = 0,
    /**
     * Session authority. MONITOR is the fail-closed default: no daemon has advertised a host bit
     * yet, and a fresh console must never flash HOST or show a mutating control it cannot keep.
     */
    val role: Role = Role.MONITOR,
    val roleSource: RoleSource = RoleSource.DEFAULT_NO_CAPABILITY,
    /** The daemon answered a mutating request with 401/403; the role is deliberately unchanged. */
    val refused: Boolean = false,
    val refusedStatus: Int? = null,
    val refusedReason: String? = null,
) : MviState

sealed interface AppIntent : MviIntent {
    data class Connect(
        val url: String,
        val owner: String,
        val adbSocket: String = "",
        val applyToGates: Boolean = false,
        /** The bearer for the new session; in-memory only, never written to `ui.conf`. */
        val token: String = "",
    ) : AppIntent
    data class TestConnection(
        val url: String? = null,
        val adbSocket: String? = null,
        /** A token typed into the editor, used for this probe even before Apply. */
        val token: String? = null,
    ) : AppIntent
    data class SetApplyToGates(val enabled: Boolean) : AppIntent
    data object DismissConnectionError : AppIntent
    data class SetTheme(val mode: ThemeMode) : AppIntent
    data class SetScrcpy(val path: String) : AppIntent
    /** Reclassifies the session; also clears a stale refusal. Never sent over the wire. */
    data class SetRole(val role: Role, val source: RoleSource) : AppIntent
    /** The daemon refused a mutating call; recorded for the banner, never applied to [AppState.role]. */
    data class DaemonRefused(val status: Int, val reason: String?) : AppIntent
    data object SocketOpened : AppIntent
    data class Frame(val frame: EventFrame) : AppIntent
    data object SocketClosed : AppIntent
}
