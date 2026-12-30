package dev.corral

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.JsonConvertException
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallFailed
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

@Serializable data class ClaimRequest(val selector: Selector = Selector(),
    val owner: String, val pid: Long = 0, val ttlSeconds: Long = 1800, val waitSeconds: Long = 0,
    val retryAfterMs: Long? = null,
    /** The claimant's machine; null (a legacy client) keeps the daemon's local PID check. */
    val hostId: String? = null)

@Serializable data class FreeRequest(val owner: String, val force: Boolean = false)

@Serializable data class AvdStatus(val avd: String, val runningSerials: List<String>, val error: String? = null)

@OptIn(ExperimentalSerializationApi::class)
@Serializable data class Started(
    @EncodeDefault val started: Boolean = true,
    @EncodeDefault val alreadyRunning: Boolean = false)

@Serializable data class Stopped(@SerialName("stopped") val serials: List<String>, val terminated: String? = null)

@Serializable data class StopBody(val force: Boolean = false)

@Serializable data class BusyResponse(val busy: List<BusyInfo>, val matching: Int, val timedOut: Boolean,
                                       val booting: Int = 0)

@Serializable data class TicketResponse(val ticket: String, val retryAfterMs: Long)

@Serializable data class TicketPollRequest(val owner: String, val pid: Long = 0)

@Serializable data class TicketCancelRequest(val owner: String)

@Serializable data class QueuedResponse(val state: String, val position: Int, val retryAfterMs: Long)

@Serializable data class CancelledResponse(val cancelled: Boolean)

@Serializable data class RenewRequest(val owner: String, val ttlSeconds: Long = 1800,
                                      /** Command pids the holder is reporting; empty leaves the lease's own list alone. */
                                      val pids: List<Long> = emptyList())

@OptIn(ExperimentalSerializationApi::class)
@Serializable data class ConfigRules(
    @EncodeDefault val readonly: List<String> = emptyList(),
    @EncodeDefault val valueflags: List<String> = emptyList(),
    @EncodeDefault val shell_skip: List<String> = emptyList(),
    @EncodeDefault val init_floor: List<String> = emptyList())

@Serializable data class ConfigResponse(val settings: List<ConfigSetting>, val rules: ConfigRules,
                                        val rulesPath: String, val envPath: String,
                                        val updateRepo: String = "",
                                        /** Additive and defaulted: a real pool omits it (I7). */
                                        val demo: Boolean = false)

@Serializable data class PutConfigRequest(val settings: Map<String, String> = emptyMap(), val rules: ConfigRules? = null)

@OptIn(ExperimentalSerializationApi::class)
@Serializable data class PutConfigResponse(
    @EncodeDefault val restartRequired: Boolean = true,
    /** Rules are re-read by the adb wrapper on every invocation, so a rules-only PUT needs no restart. */
    @EncodeDefault val rulesLive: Boolean = true,
    @EncodeDefault val warnings: List<String> = emptyList())

@Serializable data class ConfigErrors(val errors: List<String>)

@OptIn(ExperimentalSerializationApi::class)
@Serializable data class MachineResponse(val name: String, val ip: String, val role: String,
    @EncodeDefault val enabled: Boolean = true, @EncodeDefault val created: String = "",
    @EncodeDefault val hostname: String = "", @EncodeDefault val note: String = "")

@Serializable data class MachineUpsertRequest(val name: String? = null, val ip: String? = null,
    val role: String? = null, val note: String? = null, val enabled: Boolean? = null)

@Serializable data class EnrollmentCreateRequest(val name: String? = null,
    val hostname: String? = null, val role: String? = null, val note: String? = null)

@Serializable data class EnrollmentCreatedResponse(val requestId: String,
    val status: String, val pendingExpiresAt: String)

@Serializable data class EnrollmentRequestResponse(val requestId: String, val name: String,
    val hostname: String, val role: String, val note: String, val sourceIp: String,
    val ageSeconds: Long, val pendingExpiresAt: String)

@Serializable data class EnrollmentStatusResponse(val status: String,
    val name: String?, val role: String?)

@Serializable data class EnrollmentApproveRequest(val role: String? = null)

@Serializable data class DoctorLayer(val layer: String, val status: String, val detail: String)

@Serializable data class DoctorResponse(val adb: String, val layers: List<DoctorLayer>)

/**
 * The empty-pool hint: a possibility plus the recovery, never a diagnosis — the daemon cannot tell
 * `adb reconnect` from an unplugged device, both leave the same empty list.
 */
internal const val EMPTY_POOL_HINT =
    "an adb reconnect can leave the adb server's device list empty until the server is restarted; " +
        "if devices are plugged in, run: adb kill-server && adb start-server"

class AppEnv(
    /**
     * The served pool. Callers pass inventory already filtered by [Emulators.liveDevices] once; never
     * filter it again here — a second pass over an already-filtered list forgets the killed serial.
     */
    val devices: () -> List<Device>,
    val leases: LeaseManager,
    val adbPath: String? = null,
    val screenshotter: ScreenshotSource? = null,
    val policy: ScreenshotPolicy? = null,
    val events: Events? = null,
    val config: DaemonConfig? = null,
    val emulators: EmulatorHost? = null,
    val updateCheck: UpdateCheck? = null,
    /**
     * Server-side demo flag: the daemon serves a simulated pool. Read from `CORRAL_DEMO` once in
     * `main()`; every refusal below is decided from this value, never from the environment again.
     */
    val demo: Boolean = false,
    /**
     * The access-file gate, or null in legacy-local mode (no access file, the demo, and every
     * in-process test). This is the constructor seam: the daemon's path decision lives in `main()`,
     * never in the environment.
     */
    val access: AccessControl? = null,
    /**
     * The `whitelist.d` directory the machines API reads and writes. Production uses
     * [Whitelist.defaultDir] (the same default [AccessControl] reads), while tests pass a temp
     * directory and give that same directory to [AccessControl] so API writes and auth reloads
     * agree; the gate never opens the real HOME in a test.
     */
    val whitelistDir: Path = Whitelist.defaultDir(),
    /** Expected install records and their live check; null in demo or when not configured. */
    val provenance: BuildProvenance? = null,
    /** Memory-only credential-free enrollment queue (token mode only; routes refuse otherwise). */
    val enrollment: Enrollment = Enrollment(),
)

/** Any control char (C0 + DEL) smuggled into a value could inject lines or corrupt env/rules files. */
internal fun String.hasControlChars() = any { it < ' ' || it == '\u007F' }

/**
 * Serial(s) of [avd]'s live instances. The monitor tags a pool entry with its avd only after
 * `adb -s SERIAL emu avd name` succeeds, which it never does for an offline/unbooted emulator, so
 * the pool-derived match alone misses an orphaned instance. The launcher's start log names the
 * serial(s) it spawned (no adb needed); keep the ones the pool actually lists — offline included —
 * so an unenriched instance is reconciled without trusting a stale log for a departed AVD.
 */
private fun trackedEmulatorSerials(devices: List<Device>, emulators: EmulatorHost, avd: String): List<String> {
    val pool = devices.filter { it.transport == "emulator" }
    val poolSerials = pool.mapTo(mutableSetOf()) { it.serial }
    return (pool.filter { it.avd == avd }.map { it.serial } +
        emulators.logSerials(avd).filter { it in poolSerials }).distinct()
}

/** A wedged AVD: the pool serials it owns, and the reason a human needs to act. */
private class WedgeReason(val serials: List<String>, val reason: String)

/**
 * AVDs this daemon launched that are still alive and past the boot deadline, yet never reached
 * `state=device`+`booted` — a wedged emulator (the Windows smoke's `offline`/`booted:false`
 * forever, qemu burning CPU, adb never listing it online). Alive + past the deadline is the whole
 * signal: no CPU time is measured. An emulator that recovers (now `device`+`booted`) drops out.
 */
private fun wedgedAvds(devices: List<Device>, emulators: EmulatorHost?): Map<String, WedgeReason> {
    val e = emulators ?: return emptyMap()
    return e.launchedPastBootDeadline().mapNotNull { (avd, aliveSeconds) ->
        val serials = trackedEmulatorSerials(devices, e, avd)
        if (serials.any { s -> devices.firstOrNull { it.serial == s }?.usable() == true }) return@mapNotNull null
        val reason = if (serials.any { s -> devices.firstOrNull { it.serial == s }?.booted == true })
            "$avd registered with adb, then dropped offline - run: corral avd stop $avd"
        else
            "$avd has been running ${aliveSeconds}s without registering with adb - run: corral avd stop $avd"
        avd to WedgeReason(serials, reason)
    }.toMap()
}

/** The pool with each wedged emulator's serial flagged and the reason attached; identity is unchanged. */
private fun flagWedged(devices: List<Device>, wedged: Map<String, WedgeReason>): List<Device> {
    if (wedged.isEmpty()) return devices
    val bySerial = wedged.values.flatMap { w -> w.serials.map { it to w.reason } }.toMap()
    return devices.map { d -> bySerial[d.serial]?.let { d.copy(wedged = true, wedgeReason = it) } ?: d }
}

/**
 * I7's server-side guarantee: on a demo daemon every device this route serves is labelled, whatever
 * device source produced the pool. The label is decided from [AppEnv.demo] — read once at startup —
 * so a demo cannot be served unlabelled by a source that forgot to set it.
 */
private fun demoLabelled(devices: List<Device>, demo: Boolean): List<Device> =
    if (!demo) devices else devices.map { if (it.demo) it else it.copy(demo = true) }

/** systemd reads `EnvironmentFile` with `\`-continuations and quote handling; the daemon reads it verbatim. */
private fun String.envUnsafe(): Boolean =
    endsWith("\\") || startsWith("\"") || endsWith("\"") || startsWith("'") || endsWith("'")

/** The writer joins entries with `,`; the parser splits on `,`/`#`/whitespace — an entry must round-trip. */
private fun String.badRulesEntry(): Boolean =
    isBlank() || hasControlChars() || any { it.isWhitespace() || it == ',' || it == '#' || it == '=' }

/** Only host-only subcommands may be exempted from the unpinned guard over the API. */
private val SAFE_READONLY = setOf("devices", "start-server", "kill-server", "track-devices", "version", "help")

/** The explicit port in a Host header or Origin URL (null when absent). */
private fun authorityPort(value: String): String? {
    val authority = value.substringAfter("//", value).substringBefore('/')
    val afterV6 = if (authority.startsWith("[")) authority.substringAfter(']') else authority
    return afterV6.substringAfter(':', "").takeIf { it.isNotEmpty() }
}

/** An Origin is allowed only when its host passes the local Host allow-list and its port matches the request Host port. */
private fun originAllowed(
    origin: String?,
    host: String?,
    hosts: HostAllowList = HostAllowList.loopbackOnly,
): Boolean {
    if (origin == null) return true
    if (!hosts.allows(origin)) return false
    return authorityPort(origin) == authorityPort(host ?: "")
}

/** Refuses, with a 403, a browser Origin that is not local on the request's port; true when refused. */
internal suspend fun ApplicationCall.rejectsForeignOrigin(
    hosts: HostAllowList = HostAllowList.loopbackOnly,
): Boolean {
    if (originAllowed(request.header(HttpHeaders.Origin), request.header(HttpHeaders.Host), hosts)) return false
    respondText("corral: local only", status = HttpStatusCode.Forbidden)
    return true
}

/** Whether a bare command name resolves to an executable on PATH. */
private fun onPath(name: String): Boolean =
    (System.getenv("PATH") ?: "").split(File.pathSeparator)
        .any { dir -> runCatching { Files.isExecutable(Path.of(dir, name)) }.getOrDefault(false) }

/**
 * Ktor decodes `%20` to a space in a path parameter but leaves a raw `+` as-is, while form-encoded
 * clients send a space as `+`. Re-read the raw segment so a bare `+` also maps to a space, without
 * turning an encoded literal `+` (`%2B`) into one.
 */
private fun ApplicationCall.emulatorAvd(): String {
    val decoded = parameters["avd"]!!
    if ('+' !in decoded) return decoded
    val segments = request.local.uri.substringBefore('?').split('/')
    val i = segments.indexOfLast { it == "emulators" }
    val raw = if (i < 0) null else segments.getOrNull(i + 1)
    return raw?.let { runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8) }.getOrNull() } ?: decoded
}

/** Browser DNS-rebinding guard: the Host host-part must be loopback, local-interface IP, or our hostname. */
internal fun Application.guardLocalHost(hosts: HostAllowList = HostAllowList.loopbackOnly) = intercept(ApplicationCallPipeline.Plugins) {
    if (!hosts.allows(call.request.header(HttpHeaders.Host) ?: ""))
        call.respondText("corral: local only", status = HttpStatusCode.Forbidden)
}

/** The JSON codec shared by ContentNegotiation and the config route's shape-aware decode. */
private val apiJson = Json { ignoreUnknownKeys = true }

/** The first [limit] keys, each cut to [width] chars, plus a "+N more" tail — the 400 echo must not balloon. */
private fun keyPreview(keys: Collection<String>, limit: Int = 5, width: Int = 40): String {
    val shown = keys.take(limit).joinToString(", ") { if (it.length > width) it.take(width) + "..." else it }
    val more = keys.size - limit
    return if (more > 0) "$shown, +$more more" else shown
}

internal fun Application.corralModule(env: AppEnv, hosts: HostAllowList = HostAllowList.loopbackOnly) {
    install(ContentNegotiation) {
        register(ContentType.Application.Json, McpJsonConverter) {}   // MCP first: see McpJsonConverter
        json(apiJson)
    }
    install(WebSockets)
    // The token gate runs before routing, so every REST route, the /ws/events upgrade and /mcp are
    // behind it; deny-by-default lives in AccessControl, not in the route bodies.
    env.access?.let { installAccessControl(it) }
    // The daemon ships no SLF4J provider, so Ktor's own call-failure log is a no-op and a demo
    // daemon's error leaves an empty log tail (that is what CI run 44772818392 looked like). The
    // demo home's log IS the diagnosis when a scripted row fails, so name the failure on stderr
    // there; the real daemon keeps Ktor's (silent) default.
    if (env.demo) install(createApplicationPlugin("DemoCallFailures") {
        on(CallFailed) { call, cause ->
            System.err.println("corral: ${call.request.httpMethod.value} ${call.request.uri} failed: " +
                "${cause.message ?: cause.javaClass.name}")
            cause.printStackTrace()
        }
    })
    routing {
        machinesRoutes(env, hosts)
        enrollmentRoutes(env, hosts)
        webSocket("/ws/events") {
            val ev = env.events
                ?: run { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "corral: events not configured")); return@webSocket }
            val origin = call.request.header(HttpHeaders.Origin)
            if (origin != null && !hosts.allows(origin)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "corral: local only")); return@webSocket
            }
            send(Frame.Text(ev.helloFrame()))
            env.access?.track(this, call.attributes.getOrNull(PrincipalKey)?.machine)
            val pump = launch { ev.flow.collect { send(Frame.Text(it)) } }
            try { for (frame in incoming) { /* client frames are ignored; tolerance is part of the contract */ } }
            finally { pump.cancel() }
        }
        get("/api/devices") {
            val devices = demoLabelled(flagWedged(env.devices(), wedgedAvds(env.devices(), env.emulators)), env.demo)
            call.respond(devices)
        }
        get("/api/whoami") {
            // The gate set the principal; legacy-local mode has none and is the local rule owner.
            val principal = env.access?.let {
                call.attributes.getOrNull(PrincipalKey)
                    ?: it.principalFor(bearerToken(call.request.header(HttpHeaders.Authorization)))
            }
            val role = principal?.role ?: DaemonRole.RULE
            call.respond(WhoamiResponse(roleName(role), capabilitiesFor(role), machine = principal?.machine))
        }
        get("/api/status") {
            call.respond(StatusResponse(
                devices = env.devices().map { d -> DeviceStatus(d.serial, env.leases.snapshot[d.serial], d.booted) },
                adb = env.adbPath ?: "",
                version = VersionSource.version,
                demo = env.demo,
                pid = ProcessHandle.current().pid()
            ))
        }
        get("/api/doctor") {
            val adbPath = env.adbPath ?: "adb"
            val devices = env.devices()
            val daemonLayer = DoctorLayer("daemon", "ok",
                "serving ${devices.size} device(s)" + if (devices.isEmpty()) " - $EMPTY_POOL_HINT" else "")
            // A demo has no gates to inspect and no network to reach: the two host layers are
            // reported as SKIPPED with the reason, never as FAIL — a demo is not a broken install
            // (I2, I4). Nothing here reads a real path: the demo's rules live in its own home.
            if (env.demo) {
                call.respond(DoctorResponse(adbPath, listOf(
                    DoctorLayer("demo", "ok", "fake pool, no gates installed"),
                    daemonLayer,
                    DoctorLayer("sdk-shim", "skipped", "demo mode"),
                    DoctorLayer("rules", "skipped", "demo mode"))))
                return@get
            }
            val rulesPath = RulesFile.defaultPath()
            val rules = RulesFile.load()
            val (shimStatus, shimDetail) = SdkShim.probe(Path.of(adbPath))
            val nonHostOnly = rules.readonly - SAFE_READONLY
            val identityDiverged = rules.shellSkip != DEFAULT_SHELL_SKIP || rules.initFloor != DEFAULT_INIT_FLOOR
            val reasons = buildList {
                if (nonHostOnly.isNotEmpty()) add("lists non-host-only readonly ${nonHostOnly.sorted().joinToString(", ")}")
                if (identityDiverged) add("identity lists differ from the defaults")
            }
            val rulesLayer = when {
                !rulesPath.toFile().exists() -> DoctorLayer("rules", "fail", "$rulesPath missing")
                rules.readonly.isEmpty() || rules.valueFlags.isEmpty() ->
                    DoctorLayer("rules", "fail", "$rulesPath has no readonly or valueflags list")
                reasons.isNotEmpty() -> DoctorLayer("rules", "warn", "$rulesPath ${reasons.joinToString("; ")}")
                else -> DoctorLayer("rules", "ok", "$rulesPath (${rules.readonly.size} readonly)")
            }
            val wedged = wedgedAvds(devices, env.emulators)
            call.respond(DoctorResponse(adbPath, listOfNotNull(
                daemonLayer,
                DoctorLayer("sdk-shim", shimStatus, shimDetail),
                rulesLayer,
                wedged.takeIf { it.isNotEmpty() }?.let { w ->
                    DoctorLayer("emulators", "fail",
                        w.entries.joinToString("; ") { (avd, r) -> r.reason })
                })))
        }
        get("/api/update") {
            val checker = env.updateCheck ?: run {
                call.respond(UpdateInfo(currentVersion = VersionSource.version, state = UpdateState.DISABLED))
                return@get
            }
            // cached by default; `?force` runs a fresh check, bounded by the HTTP timeout in the feed
            val info = if (call.request.queryParameters["force"] != null) checker.checkNow() else checker.current()
            call.respond(info)
        }
        get("/api/check") {
            val r = env.leases.check(call.parameters["serial"] ?: "", call.parameters["owner"] ?: "")
            call.respond(r)
        }
        post("/api/leases") {
            if (call.rejectsForeignOrigin(hosts)) return@post
            val req = call.receive<ClaimRequest>()
            if (req.waitSeconds > 0) {
                val t = env.leases.enqueue(req.selector, req.owner, req.pid, req.ttlSeconds, req.waitSeconds,
                    retryAfterMs = req.retryAfterMs ?: DEFAULT_RETRY_AFTER_MS, hostId = req.hostId)
                call.respond(HttpStatusCode.Accepted, TicketResponse(t.id, t.pollCadenceMs))
            } else {
                try {
                    call.respond(env.leases.requestClaim(req.selector, req.owner, req.pid, req.ttlSeconds,
                        hostId = req.hostId))
                } catch (e: LeaseBusyException) {
                    call.respond(HttpStatusCode.Conflict, BusyResponse(e.busy, e.matching, e.timedOut, e.booting))
                }
            }
        }
        post("/api/leases/tickets/{ticket}/poll") {
            if (call.rejectsForeignOrigin(hosts)) return@post
            val req = call.receive<TicketPollRequest>()
            when (val p = env.leases.poll(call.parameters["ticket"]!!, req.owner, req.pid)) {
                is Poll.Offered -> call.respond(p.lease)
                is Poll.Queued -> call.respond(HttpStatusCode.Accepted, QueuedResponse("queued", p.position, p.retryAfterMs))
                is Poll.Expired -> call.respond(HttpStatusCode.Gone, mapOf("error" to when (p.reason) {
                    TicketEnd.DEADLINE -> "ticket deadline expired"
                    TicketEnd.SILENCE -> "ticket dropped: not polled in time"
                }))
                Poll.Unknown -> call.respond(HttpStatusCode.Gone, mapOf("error" to "ticket expired or unknown"))
            }
        }
        delete("/api/leases/tickets/{ticket}") {
            if (call.rejectsForeignOrigin(hosts)) return@delete
            val owner = runCatching { call.receive<TicketCancelRequest>().owner }
                .getOrElse { call.request.queryParameters["owner"] ?: "" }
            if (owner.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "owner is required"))
            } else {
                when (env.leases.cancelTicket(call.parameters["ticket"]!!, owner)) {
                    CancelResult.CANCELLED -> call.respond(CancelledResponse(true))
                    CancelResult.NOT_FOUND -> call.respond(HttpStatusCode.NotFound, mapOf("error" to "ticket not found"))
                    CancelResult.FORBIDDEN -> call.respond(HttpStatusCode.Forbidden, mapOf("error" to "ticket not owned by you"))
                }
            }
        }
        get("/api/queue") { call.respond(env.leases.queueSnapshot()) }
        get("/api/config") {
            val cfg = env.config ?: run {
                call.respondText("corral: config not wired", status = HttpStatusCode.ServiceUnavailable); return@get }
            val r = RulesFile.load()
            call.respond(ConfigResponse(
                cfg.settings(),
                ConfigRules(r.readonly.sorted(), r.valueFlags.sorted(), r.shellSkip.sorted(), r.initFloor.sorted()),
                RulesFile.defaultPath().toString(), DaemonConfig.defaultPath().toString(), updateRepo(),
                demo = env.demo))
        }
        put("/api/config") {
            if (call.rejectsForeignOrigin(hosts)) return@put
            val config = env.config ?: run {
                call.respondText("corral: config not wired", status = HttpStatusCode.ServiceUnavailable); return@put }
            val req = try {
                val body = call.receive<JsonObject>()
                // A body of pure unknown keys decodes to an empty PutConfigRequest and would answer a
                // silent 200. Refuse the shape instead of pretending the write happened.
                if (body.isNotEmpty() && "settings" !in body && "rules" !in body) {
                    call.respond(HttpStatusCode.BadRequest, ConfigErrors(listOf(
                        "unrecognised config body - expected {\"settings\":{...}} (and/or {\"rules\":{...}}), " +
                            "but received key(s): ${keyPreview(body.keys)}" +
                            " - e.g. {\"settings\":{\"CORRAL_SCREENSHOTS\":\"open\"}}")))
                    return@put
                }
                apiJson.decodeFromJsonElement<PutConfigRequest>(body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // decode failures must teach, not sit mute (the Windows smoke hit a bare 4xx here)
                val malformed = e is JsonConvertException || e.cause is JsonConvertException ||
                    e is SerializationException
                if (malformed) {
                    val why = (e as? JsonConvertException ?: e.cause as? JsonConvertException)
                        ?.message?.lineSequence()?.firstOrNull() ?: e.message?.lineSequence()?.firstOrNull()
                    call.respond(HttpStatusCode.BadRequest, ConfigErrors(listOf(
                        "malformed JSON body" + (why?.let { ": $it" } ?: ""))))
                } else {
                    call.respond(HttpStatusCode.UnsupportedMediaType, ConfigErrors(listOf(
                        "send Content-Type: application/json (PowerShell: Invoke-RestMethod -ContentType 'application/json')")))
                }
                return@put
            }
            val errors = mutableListOf<String>()
            val warnings = mutableListOf<String>()
            val clean = mutableMapOf<String, String>()
            var rulesToWrite: Pair<Set<String>?, Set<String>?>? = null
            req.settings.forEach { (k, raw) ->
                val demoRefusal = if (env.demo) demoSettingRefusal(k, raw) else null
                if (demoRefusal != null) errors += demoRefusal
                else when (k) {
                    "CORRAL_PORT" -> parsePort(raw.trim())?.let { clean[k] = it.toString() }
                        ?: run { errors += "CORRAL_PORT must be 1024 - 65535" }
                    "CORRAL_BIND" -> errors += "CORRAL_BIND is owner-managed: edit daemon.env and restart the daemon"
                    "CORRAL_SCREENSHOTS" -> raw.trim().lowercase().takeIf { it == "strict" || it == "open" }
                        ?.let { clean[k] = it } ?: run { errors += "CORRAL_SCREENSHOTS must be strict or open" }
                    "CORRAL_EMULATOR_LAUNCHER" -> raw.trim().lowercase()
                        .takeIf { it == "" || it == "systemd" || it == "direct" }
                        ?.let { clean[k] = it }
                        ?: run { errors += "CORRAL_EMULATOR_LAUNCHER must be blank, systemd or direct" }
                    "CORRAL_SCREENSHOT_OBSERVERS" -> {
                        val names = raw.split(',').map(String::trim).filter(String::isNotEmpty)
                        when {
                            names.any { it.hasControlChars() } ->
                                errors += "CORRAL_SCREENSHOT_OBSERVERS must not contain control characters"
                            names.any { it.envUnsafe() } ->
                                errors += "$k must not end with '\\' or start/end with a quote"
                            else -> clean[k] = names.distinct().joinToString(",")
                        }
                    }
                    "CORRAL_ADB" -> raw.trim().takeIf { it.isNotEmpty() }
                        ?.let {
                            when {
                                it.envUnsafe() -> errors += "$k must not end with '\\' or start/end with a quote"
                                it.hasControlChars() -> errors += "CORRAL_ADB must not contain control characters"
                                adbValueUsable(it) -> {
                                    clean["CORRAL_ADB"] = it
                                    if (!it.contains('/') && !it.contains('\\') && !onPath(it))
                                        warnings += "CORRAL_ADB '$it' is not on PATH - device discovery will fail"
                                }
                                else -> errors += "CORRAL_ADB must be an existing executable path or a bare command name"
                            }
                        } ?: run { errors += "CORRAL_ADB must be a non-blank path" }
                    "CORRAL_EMULATOR" -> {
                        val v = raw.trim()
                        when {
                            v.isEmpty() -> clean[k] = ""   // blank clears it: resolve from the SDK sibling/PATH
                            v.envUnsafe() -> errors += "$k must not end with '\\' or start/end with a quote"
                            v.hasControlChars() -> errors += "CORRAL_EMULATOR must not contain control characters"
                            adbValueUsable(v) -> {
                                clean["CORRAL_EMULATOR"] = v
                                if (!v.contains('/') && !v.contains('\\') && !onPath(v))
                                    warnings += "CORRAL_EMULATOR '$v' is not on PATH - emulator start will fail"
                            }
                            else -> errors += "CORRAL_EMULATOR must be an existing executable path or a bare command name"
                        }
                    }
                    "CORRAL_DB" -> raw.trim().takeIf { it.isNotEmpty() }
                        ?.let {
                            when {
                                it.envUnsafe() -> errors += "$k must not end with '\\' or start/end with a quote"
                                it.hasControlChars() -> errors += "CORRAL_DB must not contain control characters"
                                dbPathUsable(it) -> clean["CORRAL_DB"] = it
                                else -> errors += "CORRAL_DB must be an absolute path under a writable directory"
                            }
                        } ?: run { errors += "CORRAL_DB must be a non-blank path" }
                    "CORRAL_GRADLE_TASKS" -> raw.trim()
                        .let {
                            when {
                                it.hasControlChars() -> errors += "$k must not contain control characters"
                                it.envUnsafe() -> errors += "$k must not end with '\\' or start/end with a quote"
                                else -> clean[k] = it
                            }
                        }
                    "CORRAL_UPDATE_CHECK" -> raw.trim().lowercase().takeIf { it == "on" || it == "off" }
                        ?.let { clean[k] = it } ?: run { errors += "CORRAL_UPDATE_CHECK must be on or off" }
                    "CORRAL_REMOTE_ENABLE" -> raw.trim().lowercase().takeIf { it == "on" || it == "off" }
                        ?.let { clean[k] = it } ?: run { errors += "CORRAL_REMOTE_ENABLE must be on or off" }
                    "CORRAL_UDS_PATH" -> raw.trim().let {
                        when {
                            it.hasControlChars() -> errors += "$k must not contain control characters"
                            it.envUnsafe() -> errors += "$k must not end with '\\' or start/end with a quote"
                            else -> clean[k] = it
                        }
                    }
                    else -> {
                        if (k == "CORRAL_REPO")
                            errors += "CORRAL_REPO is read-only - it is set in the daemon's own environment, " +
                                "and it decides where updates come from"
                        else
                            errors += "unknown setting $k - accepted: " +
                                DaemonConfig.KEYS.map { it.key }
                                    .filterNot { it in DaemonConfig.OWNER_MANAGED_KEYS }
                                    .joinToString(", ")
                    }
                }
            }
            req.rules?.let { r ->
                val badEntries = listOf("readonly" to r.readonly, "valueflags" to r.valueflags,
                    "shell_skip" to r.shell_skip, "init_floor" to r.init_floor)
                    .flatMap { (name, l) -> l.filter { it.badRulesEntry() }.map { "$name='$it'" } }
                if (badEntries.isNotEmpty())
                    errors += "rules entries must be non-blank and free of whitespace, ',' '#' '=' (${badEntries.joinToString(", ")})"
                if (r.valueflags.any { !it.startsWith("-") })
                    errors += "valueflags entries must start with '-' (${r.valueflags.filter { !it.startsWith("-") }.joinToString(", ") { "'$it'" }})"
                if (r.valueflags.any { it.startsWith("-s") })
                    errors += "-s is the pin, not a value flag"

                val current = RulesFile.load()
                // an empty list or one equal to the file's list means "no change" — a UI echo-back
                // is a silent no-op, so only a real change is validated and written
                val readonly = r.readonly.map(String::trim).filter(String::isNotEmpty).toSet()
                    .takeIf { it.isNotEmpty() && it != current.readonly }
                val valueflags = r.valueflags.map(String::trim).filter(String::isNotEmpty).toSet()
                    .takeIf { it.isNotEmpty() && it != current.valueFlags }
                val shellSkip = r.shell_skip.map(String::trim).filter(String::isNotEmpty).toSet()
                val initFloor = r.init_floor.map(String::trim).filter(String::isNotEmpty).toSet()

                // readonly: only a CHANGE that introduces a non-host-only command is refused
                readonly?.let {
                    val nonHostOnly = it - SAFE_READONLY
                    if (nonHostOnly.isNotEmpty())
                        errors += "readonly must only list host-only commands over the API (${nonHostOnly.sorted().joinToString(", ")}) - edit ${RulesFile.defaultPath()} to exempt a device-touching command deliberately"
                }
                // identity lists: file-only; any real (non-empty, changed) list is refused — an omitted/empty/echoed one is a no-op
                if (shellSkip.isNotEmpty() && shellSkip != current.shellSkip)
                    errors += "shell_skip is file-only; edit ${RulesFile.defaultPath()} to change the identity walk"
                if (initFloor.isNotEmpty() && initFloor != current.initFloor)
                    errors += "init_floor is file-only; edit ${RulesFile.defaultPath()} to change the identity walk"
                rulesToWrite = readonly to valueflags
            }
            if (errors.isNotEmpty()) { call.respond(HttpStatusCode.BadRequest, ConfigErrors(errors)); return@put }
            if (clean.isNotEmpty()) EnvFile.write(DaemonConfig.defaultPath(), clean)
            rulesToWrite?.let { (readonly, valueflags) ->
                if (readonly != null || valueflags != null) RulesFile.writeGate(readonly, valueflags) }
            // per-key: a live key (CORRAL_UPDATE_CHECK) needs no restart; any restart-bound key still does
            call.respond(PutConfigResponse(
                restartRequired = clean.keys.any { config.restartRequired(it) },
                rulesLive = req.rules != null, warnings = warnings))
        }
        get("/api/devices/{serial}/screenshot") {
            val serial = call.parameters["serial"]!!
            val shotter = env.screenshotter
                ?: run { call.respondText("corral: screenshots not configured", status = HttpStatusCode.ServiceUnavailable); return@get }
            val policy = env.policy ?: env.config?.let(::screenshotPolicy) ?: ScreenshotPolicy()
            val owner = call.request.queryParameters["owner"] ?: ""
            // A monitor's decision is already made (grant ∩ serial) by the interceptor; the
            // cooperative ?owner= policy is the RULE path's identity and is never consulted for a
            // monitor — otherwise the installer-seeded observer string would be a bypass.
            val principal = env.access?.let { call.attributes.getOrNull(PrincipalKey) }
            val denial = if (principal?.role == DaemonRole.MONITOR) null
                         else policy.denies(serial, env.leases.snapshot[serial], owner)
            if (denial != null) { call.respondText(denial, status = HttpStatusCode.Forbidden); return@get }
            try {
                call.respondBytes(shotter.capture(serial), ContentType.Image.PNG)
            } catch (e: CaptureException.UnusableDevice) {
                call.respondText(e.message ?: "device not usable", status = HttpStatusCode.NotFound)
            } catch (e: CaptureException.UnknownDevice) {
                call.respondText(e.message ?: "device not connected", status = HttpStatusCode.NotFound)
            } catch (e: CaptureException.AdbFailure) {
                call.respondText(e.message ?: "screencap failed", status = HttpStatusCode.BadGateway)
            }
        }
        get("/api/devices/{serial}/build-provenance") {
            val serial = call.parameters["serial"]!!
            val p = env.provenance
            call.respond(p?.check(serial) ?: BuildProvenanceResponse(
                serial, System.currentTimeMillis(), stale = false, trackedPackages = 0, packages = emptyList()))
        }
        post("/api/devices/{serial}/installs") {
            if (call.rejectsForeignOrigin(hosts)) return@post
            val serial = call.parameters["serial"]!!
            if (env.demo) {
                call.respondText("corral: install records are not available in demo",
                    status = HttpStatusCode.Conflict)
                return@post
            }
            val provenance = env.provenance ?: run {
                call.respondText("corral: build provenance not configured",
                    status = HttpStatusCode.ServiceUnavailable)
                return@post
            }
            val rec = try {
                call.receive<InstallRecord>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val malformed = e is JsonConvertException || e.cause is JsonConvertException ||
                    e is SerializationException
                if (malformed) {
                    val why = (e as? JsonConvertException ?: e.cause as? JsonConvertException)
                        ?.message?.lineSequence()?.firstOrNull() ?: e.message?.lineSequence()?.firstOrNull()
                    call.respondText("corral: malformed JSON body" + (why?.let { ": $it" } ?: ""),
                        status = HttpStatusCode.BadRequest)
                } else {
                    call.respondText("corral: send Content-Type: application/json",
                        status = HttpStatusCode.UnsupportedMediaType)
                }
                return@post
            }
            val strings = listOfNotNull(rec.packageName, rec.versionName, rec.versionCode,
                rec.owner, rec.source, rec.apk)
            if (rec.packageName.isBlank() || strings.any { it.hasControlChars() }) {
                call.respondText(
                    "corral: invalid install record - packageName must not be blank and no field may contain control characters",
                    status = HttpStatusCode.BadRequest)
                return@post
            }
            provenance.record(serial, rec)
            call.respond(mapOf("recorded" to true))
        }
        get("/api/emulators") {
            val e = env.emulators ?: run {
                call.respondText("corral: emulators not configured", status = HttpStatusCode.ServiceUnavailable); return@get }
            val list = e.list() ?: run {
                // a missing binary is not "no AVDs" — the Windows smoke read that lie twice
                call.respondText("corral: emulator binary not found - set CORRAL_EMULATOR (or place it beside the SDK adb)",
                    status = HttpStatusCode.BadGateway); return@get }
            val running = env.devices()
            call.respond(list.map { avd ->
                val serials = trackedEmulatorSerials(running, e, avd)
                AvdStatus(avd, serials, error = if (serials.isEmpty()) e.lastError(avd) else null)
            })
        }
        post("/api/emulators/{avd}/start") {
            if (call.rejectsForeignOrigin(hosts)) return@post
            val e = env.emulators ?: run {
                call.respondText("corral: emulators not configured", status = HttpStatusCode.ServiceUnavailable); return@post }
            val avd = call.emulatorAvd()
            val running = trackedEmulatorSerials(env.devices(), e, avd)
            val avds = e.list()
            when {
                running.isNotEmpty() || e.isRunning(avd) -> call.respond(Started(alreadyRunning = true))
                avds == null ->
                    call.respondText("corral: emulator binary not usable - set CORRAL_EMULATOR", status = HttpStatusCode.BadGateway)
                avd !in avds ->
                    call.respondText("corral: unknown avd $avd - known: ${avds.joinToString(", ")}", status = HttpStatusCode.NotFound)
                else -> try {
                    if (e.start(avd)) call.respond(HttpStatusCode.Accepted, Started())
                    else call.respond(Started(alreadyRunning = true))
                } catch (ex: EmulatorException) {
                    call.respondText("corral: ${ex.message}", status = HttpStatusCode.BadGateway)
                }
            }
        }
        post("/api/emulators/{avd}/stop") {
            if (call.rejectsForeignOrigin(hosts)) return@post
            val e = env.emulators ?: run {
                call.respondText("corral: emulators not configured", status = HttpStatusCode.ServiceUnavailable); return@post }
            val avd = call.emulatorAvd()
            val force = call.receive<StopBody>().force
            val serials = trackedEmulatorSerials(env.devices(), e, avd)
            val held = serials.firstNotNullOfOrNull { env.leases.snapshot[it]?.owner }
            if (held != null && !force) {
                call.respondText("corral: $avd is leased by $held - free it first, or POST {\"force\":true}",
                    status = HttpStatusCode.Conflict); return@post
            }
            val failures = mutableListOf<String>()
            serials.forEach { serial ->
                runCatching { e.stop(serial) }
                    .onSuccess { env.leases.free(serial, owner = "", force = true) }
                    .onFailure { failures += (it.message ?: "emu kill failed for $serial") }
            }
            if (failures.isNotEmpty()) {
                // an offline/unbooted serial can't be killed, but it is still tracked: end the
                // unit/process so the AVD doesn't stay stuck "already running", and say why
                e.stopAvd(avd)
                call.respondText("corral: ${failures.joinToString("; ")}", status = HttpStatusCode.BadGateway)
                return@post
            }
            call.respond(Stopped(serials, e.stopAvd(avd)))
        }
        delete("/api/leases/{serial}") {
            if (call.rejectsForeignOrigin(hosts)) return@delete
            val req = call.receive<FreeRequest>()
            try { env.leases.free(call.parameters["serial"]!!, req.owner, req.force); call.respond(mapOf("freed" to true)) }
            catch (e: IllegalStateException) { call.respond(HttpStatusCode.Conflict, mapOf("error" to e.message)) }
        }
        post("/api/leases/{serial}/renew") {
            if (call.rejectsForeignOrigin(hosts)) return@post
            val req = call.receive<RenewRequest>()
            try { call.respond(env.leases.renew(call.parameters["serial"]!!, req.owner, req.ttlSeconds, req.pids)) }
            catch (e: IllegalStateException) { call.respond(HttpStatusCode.Conflict, mapOf("error" to e.message)) }
        }
    }
}
