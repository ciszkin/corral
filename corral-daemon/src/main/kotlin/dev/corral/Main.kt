package dev.corral

import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.cio.unixConnector
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

internal fun resolvePort(config: DaemonConfig): Int {
    val raw = config.get("CORRAL_PORT")
    parsePort(raw)?.let { return it }
    val chosen = parsePort(config.get("CORRAL_PORT", useFile = false)) ?: 8798
    System.err.println("corral: CORRAL_PORT '$raw' is unusable; using $chosen")
    return chosen
}

internal fun resolveDbPath(config: DaemonConfig): Path {
    val raw = config.get("CORRAL_DB")
    if (dbPathUsable(raw)) return Path.of(raw)
    val fallback = config.get("CORRAL_DB", useFile = false)
    val chosen = if (dbPathUsable(fallback)) fallback else config.defaultValue("CORRAL_DB")
    System.err.println("corral: CORRAL_DB '$raw' is unusable; using '$chosen'")
    return Path.of(chosen)
}

internal fun screenshotPolicy(config: DaemonConfig): ScreenshotPolicy =
    ScreenshotPolicy(config.get("CORRAL_SCREENSHOTS"), config.get("CORRAL_SCREENSHOT_OBSERVERS"))

internal fun resolveAdb(config: DaemonConfig): String {
    val raw = config.get("CORRAL_ADB")
    if (adbValueUsable(raw)) return raw
    val fileValue = config.fileValue("CORRAL_ADB")?.takeIf { it.isNotBlank() }
    if (fileValue == null || adbValueUsable(fileValue)) {
        // an env-provided bad value is preserved so /api/doctor can surface it, but say so
        System.err.println("corral: CORRAL_ADB '$raw' is unusable (from the environment)")
        return raw
    }
    val fallback = config.get("CORRAL_ADB", useFile = false)
    val chosen = if (adbValueUsable(fallback)) fallback else config.defaultValue("CORRAL_ADB")
    System.err.println("corral: CORRAL_ADB '$raw' is unusable; using '$chosen'")
    return chosen
}

/**
 * `CORRAL_DEMO=1` — the server-side demo flag, read once right after config resolution and then
 * held in a value: every gate below is decided from it, so a `PUT` can only ever be refused (I9).
 *
 * The flag is **environment-only by design**: `CORRAL_DEMO` is not a `daemon.env` key (`get` falls
 * through to the inherited environment for any unregistered key), it is not a registered
 * `DaemonConfig` key, and it has no `-D` twin — so the process's own environment, set by the
 * supervisor, is the one and only source, and `PUT /api/config` can neither set nor clear it.
 */
internal fun demoMode(config: DaemonConfig): Boolean =
    config.get("CORRAL_DEMO").trim().lowercase() in setOf("1", "true")

/**
 * `--stdio` serves the same MCP surface on stdin/stdout instead of the loopback HTTP listener —
 * the transport a container host (Glama) runs, with no TCP port at all. Opt-in: no args means the
 * shipped HTTP daemon, unchanged.
 */
internal fun stdioMode(args: Array<String>): Boolean = args.contains("--stdio")

/** The historical default listener address; CORRAL_BIND overrides it for the HTTP listener. */
internal const val DAEMON_HOST = "127.0.0.1"

/** What [daemonServer] should bind: the TCP host(s)/port plus an optional UDS. */
internal data class ListenerPlan(
    val port: Int,
    val bindHost: String = DAEMON_HOST,
    val udsPath: String? = null,
) {
    /**
     * TCP bind addresses in order. The canonical loopback values (127.0.0.1 / localhost) or an
     * all-interfaces wildcard are one connector; any other value — including loopback aliases
     * such as 127.0.0.2 or ::1 — keeps 127.0.0.1 first and adds the configured one, so local
     * clients never fail closed and an unavailable address (e.g. ::1 without IPv6 loopback) is
     * retried while loopback serves.
     */
    val tcpHosts: List<String> = when {
        isCanonicalLoopbackBind(bindHost) || bindHostIsWildcard(bindHost) -> listOf(bindHost)
        else -> listOf(DAEMON_HOST, bindHost)
    }

    /** The extra non-loopback address to retry, or null when the plan has one TCP connector. */
    val extraHost: String? get() = tcpHosts.getOrNull(1)
}

/** One-line ASCII refusal for an off-loopback bind with no access file (legacy-local mode). */
internal fun offLoopbackWithoutAccessMessage(path: Path = AccessFile.defaultPath()): String =
    "corral: refusing to bind off-loopback without an access file - run the installer or create " +
        "${asciiPreview(path.toString())} first"

/**
 * Resolve the listener set from `daemon.env` **before** the engine starts.
 *
 * The pinned Ktor CIO engine has **no HTTPS** (`CIOApplicationEngine` throws
 * `UnsupportedOperationException: CIO Engine does not currently support HTTPS` for an SSL connector),
 * so this build ships no built-in TLS listener: remote monitors are served by an operator TLS
 * terminator (Caddy/nginx) in front of the listener, as the plan's documented alternative, or
 * directly over a trusted private network (Tailscale/LAN) with `CORRAL_BIND` set.
 * `CORRAL_REMOTE_ENABLE` therefore fails fast — a reserved knob that refuses instead of silently
 * pretending a TLS listener exists — and names the supported path. `CORRAL_UDS_PATH` is the one
 * optional extra listener here (POSIX only).
 *
 * A non-loopback bind also requires an existing access file: without one the daemon would be
 * legacy-local (unauthenticated), so it refuses to start instead of exposing itself.
 */
internal fun resolveListenerPlan(
    config: DaemonConfig,
    port: Int,
    tokensPresent: Boolean,
    osName: String = System.getProperty("os.name"),
    accessFilePresent: Boolean = tokensPresent,
): ListenerPlan {
    val bindHost = resolveBindHost(config)
    if (!bindHostIsLoopback(bindHost) && !accessFilePresent)
        throw IllegalStateException(offLoopbackWithoutAccessMessage())
    var plan = ListenerPlan(port, bindHost = bindHost)
    val enabled = config.get("CORRAL_REMOTE_ENABLE").trim().lowercase() in setOf("1", "true", "on", "yes")
    if (enabled) {
        if (!tokensPresent) throw IllegalStateException(
            "corral: CORRAL_REMOTE_ENABLE is on but ${AccessFile.defaultPath()} has no rule+monitor " +
                "tokens - the daemon refuses to expose itself without the access file (never expose without tokens)")
        throw IllegalStateException(
            "corral: CORRAL_REMOTE_ENABLE cannot start a built-in TLS listener: the pinned Ktor CIO engine " +
                "has no HTTPS. Keep the daemon on 127.0.0.1 and terminate TLS with Caddy/nginx in front of it " +
                "(README: 'Remote monitor over TLS'); the bearer tokens still gate every request. " +
                "Set CORRAL_REMOTE_ENABLE=off to start.")
    }
    val udsRaw = config.get("CORRAL_UDS_PATH").trim()
    if (udsRaw.isNotEmpty()) {
        if (osName.startsWith("Windows", ignoreCase = true)) {
            // Row 112 owner decision 3: a copied daemon.env must not take the Windows daemon down.
            // Loopback is the unconditional base listener, so warn plainly and keep it; no UDS
            // connector is ever constructed on Windows.
            System.err.println(
                "corral: CORRAL_UDS_PATH '$udsRaw' is POSIX-only - Windows has no Unix-socket " +
                    "listener; ignoring it and falling back to the TCP loopback listener (127.0.0.1)")
        } else {
            plan = plan.copy(udsPath = udsRaw)
        }
    }
    return plan
}

/**
 * The default daemon: HTTP/WS plus `/mcp`; [listeners] adds the optional POSIX UDS listener.
 * The primary engine always binds the first [ListenerPlan.tcpHosts] entry (127.0.0.1 unless the
 * configured bind is loopback or an all-interfaces wildcard), and an extra specific non-loopback
 * address is bound by a second engine that starts when available and retries every 30 s in the
 * background while loopback keeps serving. Host guard scope follows the configured bind.
 */
internal fun daemonServer(
    port: Int,
    env: AppEnv,
    listeners: ListenerPlan = ListenerPlan(port),
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    val hosts = hostAllowListFor(listeners.bindHost)
    val tcpHosts = listeners.tcpHosts
    val extraHost = tcpHosts.getOrNull(1)
    val primary = embeddedServer(CIO, configure = {
        connectors.add(EngineConnectorBuilder().apply {
            host = tcpHosts.first()
            this.port = port
        })
        listeners.udsPath?.let { unixConnector(it) }
    }) {
        guardLocalHost(hosts)
        corralModule(env, hosts)
        installMcp(env)
    }
    if (extraHost == null) return primary

    val extra = AtomicReference<EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>?>(null)
    primary.monitor.subscribe(ApplicationStopped) { _ ->
        runCatching { extra.getAndSet(null)?.stop(0, 200) }
    }
    primary.monitor.subscribe(ApplicationStarted) { application ->
        application.launch(Dispatchers.IO) {
            val actualPort = if (port != 0) port else runCatching {
                primary.engine.resolvedConnectors().firstOrNull { it.port > 0 }?.port ?: 0
            }.getOrDefault(0)
            if (actualPort == 0) return@launch
            ExtraBindRetry(host = extraHost, port = actualPort, start = {
                val server = extraListener(extraHost, actualPort, env, hosts)
                extra.set(server)
            }).run()
        }
    }
    return primary
}

/** Bind the extra address (probe first so a failed retry starts no engine) and return its server. */
internal fun extraListener(
    host: String,
    port: Int,
    env: AppEnv,
    hosts: HostAllowList,
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    val address = InetAddress.getByName(host)
    ServerSocket().use { probe ->
        probe.bind(InetSocketAddress(address, port), 50)
    }
    val server = embeddedServer(CIO, configure = {
        connectors.add(EngineConnectorBuilder().apply {
            this.host = host
            this.port = port
        })
    }) {
        guardLocalHost(hosts)
        corralModule(env, hosts)
        installMcp(env)
    }
    try {
        server.start(wait = false)
    } catch (e: Throwable) {
        runCatching { server.stop(0, 200) }
        throw e
    }
    return server
}

/** A file value the API wrote that the daemon had to reject: say so, then the effective value shows in GET. */
private fun warnRejectedFileValue(config: DaemonConfig, key: String) {
    val file = config.fileValue(key)?.takeIf { it.isNotBlank() } ?: return
    if (!config.usable(key, file))
        System.err.println("corral: $key '$file' in ${DaemonConfig.defaultPath()} is unusable; using '${config.get(key)}'")
}

fun main(args: Array<String>) {
    // `--stdio` is a child process serving MCP on its own pipe: no port, no db lock, no HOME
    // writes, no update check. Everything below that would do those is gated on this one value.
    val stdio = stdioMode(args)
    val config = DaemonConfig()
    warnRejectedFileValue(config, "CORRAL_PORT")
    warnRejectedFileValue(config, "CORRAL_DB")
    warnRejectedFileValue(config, "CORRAL_ADB")
    warnRejectedFileValue(config, "CORRAL_SCREENSHOTS")
    warnRejectedFileValue(config, "CORRAL_EMULATOR_LAUNCHER")
    // Demo mode is decided once, here, and every host-write gate below reads this value.
    val demo = demoMode(config)
    // The bind address is trust-boundary configuration: refuse an unparseable value, and refuse
    // an off-loopback bind with no access file (that would be unauthenticated legacy-local mode),
    // up front before touching the DB or binding anything. stdio has no TCP listener; the in-JVM
    // demo stays on loopback like before (it is tokenless, so it must never bind off-host).
    if (!stdio && !demo) try {
        val bindHost = resolveBindHost(config)
        if (!bindHostIsLoopback(bindHost) && !Files.isRegularFile(AccessFile.defaultPath())) {
            System.err.println(offLoopbackWithoutAccessMessage())
            exitProcess(1)
        }
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        exitProcess(1)
    }
    val port = if (stdio) 0 else resolvePort(config)
    val dbPath = if (stdio) null else resolveDbPath(config)
    dbPath?.parent?.let { Files.createDirectories(it) }
    // Refuse a second daemon on the same DB: each would keep its own in-memory leases over one
    // SQLite file and double-lease. The OS drops the lock on crash, so a dead daemon never blocks.
    // Keep the returned reference for the process lifetime — an unreferenced FileLock can be
    // collected, which would release it.
    val dbLock = dbPath?.let { path ->
        DbLock.acquire(path) ?: run {
            System.err.println("corral: another daemon already holds $path - refusing to start (two daemons must not share one CORRAL_DB)")
            exitProcess(1)
        }
    }
    val adb = resolveAdb(config)
    // A stdio server is one client on one pipe: leases live with the process, so no file backs them.
    val db = dbPath?.let { Db(it) }
    val scope = CoroutineScope(Dispatchers.IO)
    // The demo's world is the whole device side: pool, screenshots and emulator host, in-JVM (I1).
    // Loading it before anything else means a broken world fails before a single write.
    val world = if (demo) DemoWorld.load(scope) else null
    val emulators: EmulatorHost = world ?: Emulators(adb, { Emulators.resolveEmulatorPath(adb = adb) },
        launcherFor(override = config.get("CORRAL_EMULATOR_LAUNCHER"), adbPath = adb))
    // A graceful stop ends direct children; a SIGKILL can still orphan them.
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { emulators.shutdown() } })

    val monitor: DeviceSource = world ?: DeviceMonitor(adb, System.getenv("CORRAL_FAKE_DEVICES"), scope)
    // The one pool every consumer sees: adb's inventory minus serials this daemon just killed. Filter
    // here, exactly once per read — `liveDevices` forgets a serial adb no longer lists, so handing it
    // an already-filtered list would drop the suppression and resurrect the stopped emulator.
    val pool: () -> List<Device> = { emulators.liveDevices(monitor.devices) }
    val leases = LeaseManager(pool, db)
    leases.recoverPersisted()
    monitor.onChange = { leases.dispatchFreeDevices() }

    monitor.start()

    // Self-heal the SDK adb shim: an SDK update replaces platform-tools/adb (and the shim
    // with it); the daemon restores the wrapper, keeping the newer binary as adb.real.
    // Both heals are gated from the flag read above rather than at the call sites, so the 10 s tick
    // below cannot reintroduce the write: the demo touches no shim (I2) and no rules file (I3).
    val adbPath = Path.of(adb)
    val wrapperSource = Path.of(System.getProperty("user.home"), "bin", "adb")
    var lastShimStatus: String? = null
    fun selfHealSdkShim() {
        if (demo || stdio) return
        val status = runCatching { SdkShim.ensure(adbPath, wrapperSource) }.getOrNull() ?: return
        if (status != lastShimStatus) { println("corral: $status"); lastShimStatus = status }
    }
    selfHealSdkShim()

    var lastRulesStatus: String? = null
    fun selfHealRules() {
        if (demo || stdio) return
        val status = runCatching { RulesFile.ensure() }.getOrNull() ?: return
        if (status != lastRulesStatus) { println("corral: $status"); lastRulesStatus = status }
    }
    selfHealRules()

    scope.launch { while (true) { delay(10_000); try { leases.sweep() } catch (_: Exception) {}; runCatching { emulators.reapFailed() }; selfHealSdkShim(); selfHealRules() } } // expiry reaper + queue dispatch; inventory changes dispatch via monitor.onChange

    // The one outbound call: once shortly after boot, then daily. Off Dispatchers.IO and wrapped so a
    // missing network never delays or fails startup, and the loop can never die on a thrown check.
    // In demo mode the switch is fixed off in the supplier AND the loop is never started (I5): a
    // file or inherited CORRAL_UPDATE_CHECK=on cannot re-arm it.
    // The real daemon must re-read the file every cycle, exactly like UpdateCheck's default
    // supplier: the `config` built at the top of main() is a constructor snapshot of
    // `daemon.env`, so handing it over would freeze the kill-switch until a restart — `PUT
    // /api/config` writes the file, and only a fresh instance sees that write.
    val updateCheck = UpdateCheck(config = { if (demo) demoUpdateOff() else DaemonConfig() })
    if (!demo && !stdio) scope.launch {
        delay(5_000)
        while (true) {
            runCatching { updateCheck.checkNow() }
            delay(24 * 60 * 60 * 1000L)
        }
    }
    if (demo) watchSupervisor(scope)

    // SSE is an HTTP route; a stdio server has no stream for it and no page to keep current.
    val events = if (stdio) null else Events(
        { pool().map { DeviceStatus(it.serial, leases.snapshot[it.serial], it.booted) } },
        { leases.queueSnapshot() },
        scope, demo = demo)
    // Token mode is decided once here: an access file means the bearer gate runs everywhere
    // (loopback included), and its absence keeps legacy-local exactly as before. The demo is
    // always legacy-local: a simulated pool has nothing to protect and every demo/test stays green.
    val access = if (demo) null else AccessControl(AccessFile.defaultPath())
    // Listener knobs are resolved before anything binds: a remote request without tokens or a
    // keystore must fail here, never produce a plaintext off-host socket.
    val listeners = if (demo || stdio) ListenerPlan(port) else try {
        resolveListenerPlan(
            config, port,
            tokensPresent = access?.current()?.hasBothTokens() == true,
            accessFilePresent = Files.isRegularFile(AccessFile.defaultPath()),
        )
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        exitProcess(1)
    }
    val provenance = if (demo) null else BuildProvenance(adb)
    val env = AppEnv(pool, leases, adb, world ?: Screenshotter(pool, adb), screenshotPolicy(config), events,
        config, emulators, updateCheck, demo, access = access, provenance = provenance)
    events?.start()
    if (stdio) {
        serveStdio(env)
    } else {
        daemonServer(port, env, listeners).start(wait = true)
    }
}
