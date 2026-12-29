package dev.corral.ui.app

import dev.corral.EventFrame
import dev.corral.corralJson
import dev.corral.ui.CorralApi
import dev.corral.ui.architecture.BaseMviViewModel
import dev.corral.ui.data.ClientRecord
import dev.corral.ui.data.ClientRecordWriter
import dev.corral.ui.data.LinkSource
import dev.corral.ui.data.PROBE_TIMEOUT_MS
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.ProbeOutcome
import dev.corral.ui.data.ProbeState
import dev.corral.ui.data.UiPrefs
import dev.corral.ui.data.envShadowNames
import dev.corral.ui.data.parseSocketTarget
import dev.corral.ui.data.probeDaemon
import dev.corral.ui.data.probeSocket
import dev.corral.ui.data.tcpConnect
import dev.corral.ui.theme.ThemeMode
import javax.swing.UIManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString

/**
 * The local refusal a MONITOR gets from [AppIntent.Connect]: `<step>: <reason>` in the same shape as
 * the apply failures, so the editor's error line can state why nothing was written.
 */
internal const val CONNECTION_REFUSED_MONITOR =
    "role: a MONITOR session cannot change the connection — this console only reads the daemon"

class AppViewModel(
    private val apiFactory: (url: String, owner: String, token: String) -> CorralApi,
    private val prefsStore: UiPrefs,
    initial: Prefs,
    private val initialUrl: String,
    private val initialOwner: String,
    private val initialSource: LinkSource,
    vmScope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** The local `CORRAL_UI_ROLE` override, or null when unset; the daemon's answer wins over it. */
    private val roleOverride: Role? = null,
    private val record: ClientRecordWriter = ClientRecord(),
    private val env: Map<String, String> = System.getenv(),
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
    private val socketConnect: (String, Int, Int) -> Boolean = ::tcpConnect,
    /** The rule token from a local access file; a remote console replaces it in the dialog. */
    private val initialToken: String = "",
) : BaseMviViewModel<AppIntent, AppState, Nothing>(vmScope) {

    private val _frames = MutableSharedFlow<EventFrame>(
        replay = 64,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val frames: SharedFlow<EventFrame> = _frames.asSharedFlow()

    private var lastSeq = -1L
    private var loopJob: Job? = null
    @Volatile
    private var api: CorralApi? = null

    init {
        reduceState {
            copy(
                url = initialUrl,
                urlSource = initialSource,
                adbSocket = initial.adbSocket,
                envShadow = envShadowNames(env),
                useDark = resolveUseDark(initial.themeMode),
                prefs = initial,
                sessionToken = initialToken,
                lastUpdatedMs = clock(),
            )
        }
    }

    override fun initialState() = AppState()

    fun start() {
        launchLoop(initialUrl, initialOwner, initialToken)
    }

    fun currentApi(): CorralApi? = api

    override fun onIntent(intent: AppIntent) {
        when (intent) {
            // Row 104's gate, extended to the connection editor (row 103): a MONITOR keeps the
            // current values legible, but no intent may write ui.conf, the two-key record or a
            // reconnect. TestConnection stays allowed — a probe mutates nothing.
            is AppIntent.Connect -> if (state.value.role == Role.HOST) {
                applyConnection(intent)
            } else {
                reduceState { copy(applyError = CONNECTION_REFUSED_MONITOR) }
            }
            is AppIntent.TestConnection -> testConnection(intent)
            is AppIntent.SetApplyToGates -> reduceState { copy(applyToGates = intent.enabled) }
            AppIntent.DismissConnectionError -> reduceState { copy(applyError = null) }
            is AppIntent.SetTheme -> {
                val p = persist { it.copy(themeMode = intent.mode) }
                reduceState { copy(prefs = p, useDark = resolveUseDark(intent.mode)) }
            }
            is AppIntent.SetScrcpy -> persist { it.copy(scrcpyPath = intent.path) }
            is AppIntent.SetRole -> reduceState {
                copy(
                    role = intent.role, roleSource = intent.source,
                    refused = false, refusedStatus = null, refusedReason = null,
                )
            }
            is AppIntent.DaemonRefused -> reduceState {
                copy(refused = true, refusedStatus = intent.status, refusedReason = intent.reason)
            }
            AppIntent.SocketOpened -> reduceState {
                copy(
                    connection = Connection.Connecting, daemonVersion = "", demo = false,
                    refused = false, refusedStatus = null, refusedReason = null,
                )
            }
            is AppIntent.Frame -> onFrame(intent.frame)
            AppIntent.SocketClosed -> reduceState {
                copy(connection = Connection.Disconnected(clock()), daemonVersion = "", demo = false)
            }
        }
    }

    /**
     * `record` → `ui.conf` → `reconnect`, never any other order. With the toggle off, only
     * `ui.conf` is written. A failure at any step names that step, leaves the live link and
     * `ui.conf` (for a record failure) untouched, and never reconnects.
     */
    private fun applyConnection(intent: AppIntent.Connect) {
        val url = intent.url.trim()
        val socket = intent.adbSocket.trim()
        val shadow = envShadowNames(env)

        if (intent.applyToGates) {
            val refusal = when {
                url.isBlank() || socket.isBlank() -> "both a daemon URL and an ADB socket are required"
                parseSocketTarget(socket) == null -> "invalid adb socket. Use tcp:<host>:<port>"
                else -> null
            }
            if (refusal != null) {
                reduceState { copy(envShadow = shadow, applyError = "record: $refusal") }
                return
            }
            val written = record.write(url, socket)
            if (written.isFailure) {
                reduceState {
                    copy(
                        envShadow = shadow,
                        applyError = written.exceptionOrNull()?.message ?: "record: write failed",
                    )
                }
                return
            }
        }

        val next = state.value.prefs.copy(url = url, owner = intent.owner, adbSocket = socket)
        val saved = runCatching { prefsStore.save(next) }
        if (saved.isFailure) {
            val error = saved.exceptionOrNull()
            val reason = error?.message?.takeIf { it.isNotBlank() } ?: error?.javaClass?.simpleName ?: "write failed"
            val consequence = if (intent.applyToGates) {
                " — the record was updated; the console is still on the old link"
            } else {
                ""
            }
            reduceState { copy(envShadow = shadow, applyError = "ui.conf: $reason$consequence") }
            return
        }

        lastSeq = -1
        reduceState {
            copy(
                prefs = next,
                url = url,
                adbSocket = socket,
                applyToGates = false,
                urlSource = LinkSource.PREFS,
                daemonVersion = "",
                demo = false,
                envShadow = shadow,
                probe = ProbeState(),
                applyError = null,
                sessionToken = intent.token,
                refused = false, refusedStatus = null, refusedReason = null,
            )
        }
        launchLoop(url, intent.owner, intent.token)
    }

    /**
     * Bounded checks for the draft values (falling back to the live link). A temporary client is
     * built for a draft URL that is not the live one and closed afterwards; nothing is written and
     * no reconnect is triggered.
     */
    private fun testConnection(intent: AppIntent.TestConnection) {
        val draftUrl = intent.url?.trim() ?: state.value.url
        val draftSocket = intent.adbSocket?.trim() ?: state.value.adbSocket
        // The field token wins for this probe; a null field keeps the session's bearer as before
        // (and a blank one probes tokenless). The live client is reused only when both the URL and
        // bearer match — a typed token on the same URL still needs its own temporary client.
        val probeToken = intent.token ?: state.value.sessionToken
        reduceState { copy(probe = ProbeState(testing = true)) }
        vmScope.launch {
            val live = currentApi()
            val reuseLive = live != null && draftUrl == state.value.url &&
                probeToken == state.value.sessionToken
            val temporary = if (reuseLive) {
                null
            } else {
                runCatching {
                    apiFactory(draftUrl, state.value.prefs.owner, probeToken)
                }.getOrNull()
            }
            try {
                val api = if (reuseLive) live else temporary
                val daemon = if (api == null) {
                    ProbeOutcome.DaemonFailed("no client for $draftUrl")
                } else {
                    probeDaemon(api, probeTimeoutMs)
                }
                val socket = probeSocket(draftSocket, probeTimeoutMs.toInt(), socketConnect)
                reduceState { copy(probe = ProbeState(daemon = daemon, socket = socket)) }
            } finally {
                if (temporary != null && temporary !== live) runCatching { temporary.close() }
            }
        }
    }

    /**
     * The daemon's own version and demo flag from `/api/status`, reported by the status poll that
     * already runs — the path a client that never sees a hello frame still gets the label through.
     */
    fun onDaemonStatus(version: String, demo: Boolean) {
        reduceState { copy(daemonVersion = version, demo = demo) }
    }

    private fun launchLoop(url: String, owner: String, token: String) {
        loopJob?.cancel()
        runCatching { api?.close() }
        val client = apiFactory(url, owner, token)
        api = client
        loopJob = vmScope.launch {
            // Ask the daemon who we are before the socket loop: a monitor must never flash HOST,
            // and a daemon that does not answer leaves the fail-closed default in place.
            runCatching { client.refreshCapabilities() }
            val (role, source) = resolveRole(RoleInputs(client.capabilities().daemonHost, roleOverride))
            onIntent(AppIntent.SetRole(role, source))
            socketLoop(client)
        }
    }

    private fun persist(transform: (Prefs) -> Prefs): Prefs {
        val p = transform(state.value.prefs)
        runCatching { prefsStore.save(p) }
        reduceState { copy(prefs = p) }
        return p
    }

    private suspend fun socketLoop(api: CorralApi) {
        var backoffMs = 1000L
        while (true) {
            onIntent(AppIntent.SocketOpened)
            try {
                api.events().collect {
                    onIntent(AppIntent.Frame(corralJson.decodeFromString(it)))
                    backoffMs = 1000L
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            onIntent(AppIntent.SocketClosed)
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(5000L)
        }
    }

    private fun onFrame(f: EventFrame) {
        when (f.type) {
            "hello" -> {
                lastSeq = f.seq
                reduceState {
                    copy(connection = Connection.Connected(f.seq), seq = f.seq, lastUpdatedMs = clock(), demo = f.demo)
                }
            }
            "state.changed" -> {
                if (gap(f.seq)) _frames.tryEmit(EventFrame("state.changed", emptyList(), f.seq))
                lastSeq = f.seq
                reduceState { copy(connection = Connection.Connected(f.seq), seq = f.seq, lastUpdatedMs = clock()) }
            }
            else -> Unit
        }
        _frames.tryEmit(f)
    }

    private fun gap(seq: Long) = lastSeq >= 0 && seq > lastSeq + 1
}

internal fun resolveUseDark(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.DARK -> true
    ThemeMode.LIGHT -> false
    // best-effort sniff: fall back to light where the LAF cannot be read (exotic hosts)
    ThemeMode.SYSTEM -> runCatching {
        UIManager.getLookAndFeel()?.javaClass?.name?.contains("Dark") == true
    }.getOrDefault(false)
}
