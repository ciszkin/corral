package dev.corral

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.util.AttributeKey

import java.nio.file.Path
import kotlinx.coroutines.cancel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** What the gate decided for one call: run it, challenge it (401), or refuse it (403). */
sealed interface AccessDecision {
    data object Allow : AccessDecision
    data object Unauthorized : AccessDecision
    data class Forbidden(val reason: String) : AccessDecision
}

/**
 * Corral's one server-side authorisation module (OWASP API5:2023): authenticate the bearer first
 * (401), then look the method+route up in the plan's matrix and deny anything unlisted (403), then
 * check the principal's capability (403). Installed in the application pipeline, so REST routes, the
 * `/ws/events` upgrade and every `/mcp` call pass through it.
 *
 * Token mode is latched once, at construction (daemon start), from the 0600 access file: a present
 * usable file switches the gate on, while its absence leaves [current] null and the gate inert
 * (legacy-local mode). Once on, every REST route, `/ws/events` upgrade and `/mcp` call is
 * authenticated first (401) and then denied by default unless the method+route is enumerated and
 * the principal's capability allows it (403), keeping 401 and 403 distinguishable. A runtime file
 * deletion cannot flip the gate open — the last loaded table stays in force — and enabling or
 * leaving token mode takes a restart.
 *
 * The table is cached and re-stat'ed per request; when its fingerprint changes the old fingerprint
 * is revoked — open WS connections are cancelled and registered MCP hooks close their sessions, so
 * rotation is revocation. The whitelist directory is re-stat'ed the same way: a machine entry that
 * vanishes or becomes disabled is revoked per machine, leaving other machines' sessions open.
 */
class AccessControl(
    private val path: Path,
    private val whitelistDir: Path = Whitelist.defaultDir(),
    /**
     * The caller's source address; production reads the socket peer, tests may pin it so a
     * whitelisted machine principal can be exercised over Ktor's loopback test host.
     */
    internal val sourceAddressOf: (ApplicationCall) -> String? = { it.request.local.remoteAddress },
) {
    @Volatile private var table: AccessTable? = AccessFile.load(path)
    @Volatile private var stamp: Long = AccessFile.fingerprintOf(path)
    @Volatile private var whitelistStamp: Long = Whitelist.fingerprintOf(whitelistDir)
    @Volatile private var whitelistEntries: Map<String, MachineEntry> = Whitelist.load(whitelistDir)

    /** The latched mode: decided at start, never changed by a later file appearing or vanishing. */
    val tokenMode: Boolean = table != null

    private val webSockets = ConcurrentHashMap<DefaultWebSocketServerSession, SessionBinding>()
    private val revokedHooks = CopyOnWriteArrayList<(Long) -> Unit>()
    private val machineRevokedHooks = CopyOnWriteArrayList<(Set<String>) -> Unit>()

    /** The current table (null = legacy-local), reloading and revoking when a fingerprint changed. */
    fun current(): AccessTable? {
        if (!tokenMode) return null
        val accessNow = AccessFile.fingerprintOf(path)
        val whitelistNow = Whitelist.fingerprintOf(whitelistDir)
        val cached = table
        if (accessNow == stamp && whitelistNow == whitelistStamp) return cached
        synchronized(this) {
            val accessStamp = AccessFile.fingerprintOf(path)
            val whitelistStampNow = Whitelist.fingerprintOf(whitelistDir)
            if (accessStamp == stamp && whitelistStampNow == whitelistStamp) return table
            reloadTable(accessStamp)
            reloadWhitelist(whitelistStampNow)
            return table
        }
    }

    private fun reloadTable(now: Long) {
        if (now == stamp) return
        val previous = table
        val fresh = AccessFile.load(path)
        if (fresh == null) {
            // The file vanished after the latch. Token mode stays on and the last loaded table
            // keeps enforcing: deleting the file must never open the gate (fail-open). Leaving
            // token mode needs a daemon restart.
            stamp = now
            return
        }
        table = fresh
        stamp = now
        if (previous != null && fresh.fingerprint() != previous.fingerprint()) revoke(previous.fingerprint())
    }

    private fun reloadWhitelist(now: Long) {
        if (now == whitelistStamp) return
        val previous = whitelistEntries
        val fresh = Whitelist.load(whitelistDir)
        whitelistEntries = fresh
        whitelistStamp = now
        val vanished = previous.filter { (name, entry) ->
            entry.enabled && fresh[name]?.enabled != true
        }.keys
        if (vanished.isNotEmpty()) revokeMachines(vanished)
    }

    fun currentFingerprint(): Long = current()?.fingerprint() ?: 0L

    fun principalFor(bearer: String?): Principal? = current()?.principalFor(bearer)

    /** Resolve the current caller to a principal, bearer first then a non-loopback whitelisted source. */
    internal fun principalFor(bearer: String?, sourceAddress: String?): Principal? =
        current()?.let { resolve(it, bearer, sourceAddress) }

    /**
     * Token mode's authentication order: a bearer that resolves wins outright; otherwise a
     * non-loopback source address matching an enabled `whitelist.d` entry becomes that machine's
     * principal. A rule machine carries no grants; a monitor machine's screenshot decisions still
     * consult the access file's global grant set through [authorize].
     */
    internal fun resolve(table: AccessTable, bearer: String?, sourceAddress: String?): Principal? {
        table.principalFor(bearer)?.let { return it }
        if (sourceAddress == null || isLoopback(sourceAddress)) return null
        val entry = Whitelist.match(whitelistDir, sourceAddress) ?: return null
        return Principal(entry.role, machine = entry.name)
    }

    /**
     * Whether [sourceAddress] is a loopback literal: `127.0.0.0/8` or `::1`. Uses the literal
     * parser only (no DNS); null, hostnames and unparseable values are never loopback.
     */
    internal fun isLoopback(sourceAddress: String?): Boolean {
        val raw = sourceAddress ?: return false
        val normalized = Whitelist.normalizeIp(raw) ?: return false
        if (!normalized.contains(':')) return normalized.startsWith("127.")
        return normalized == "0:0:0:0:0:0:0:1" || normalized == "::1"
    }

    /** The whole decision for one call; 401 and 403 stay distinguishable. */
    fun decide(
        method: String,
        path: String,
        bearer: String?,
        sourceAddress: String? = null,
    ): AccessDecision {
        val current = current() ?: return AccessDecision.Allow
        if (isPublicEnrollmentRoute(method, path)) return AccessDecision.Allow
        val principal = resolve(current, bearer, sourceAddress) ?: return AccessDecision.Unauthorized
        return authorize(current, principal, method, path) ?: AccessDecision.Allow
    }

    /**
     * The matrix. Authentication already happened: a rule principal reaches every enumerated route;
     * a monitor reaches the read surface, a screenshot only with an object-level grant, and nothing
     * else. An unlisted method+route is refused for every principal.
     */
    fun authorize(table: AccessTable, principal: Principal, method: String, path: String): AccessDecision.Forbidden? {
        val rule = classify(method, path)
            ?: return AccessDecision.Forbidden("corral: unknown route $method $path - denied by default")
        if (principal.role == DaemonRole.RULE) return null
        return when (rule.capability) {
            Capability.POOL_READ, Capability.PRINCIPAL -> null
            Capability.SCREENSHOT -> {
                val serial = rule.serial.orEmpty()
                if (table.grantFor(principal, serial)) null
                else AccessDecision.Forbidden(
                    "corral: monitor cannot screenshot:read $serial - add it to ${AccessFile.SCREENSHOTS_KEY}")
            }
            else -> AccessDecision.Forbidden("corral: monitor cannot ${rule.capability.wire}")
        }
    }

    /** Register an open WS connection against the table generation and whitelist machine it used. */
    fun track(session: DefaultWebSocketServerSession, machine: String? = null) {
        webSockets[session] = SessionBinding(currentFingerprint(), machine)
    }

    /** A hook run when a table generation is revoked (MCP uses it to drop its sessions). */
    fun onRevoked(hook: (Long) -> Unit) {
        revokedHooks += hook
    }

    /** A hook run when whitelist machines vanish or are disabled (MCP uses it to drop their sessions). */
    fun onMachinesRevoked(hook: (Set<String>) -> Unit) {
        machineRevokedHooks += hook
    }

    /** Close everything bound to [fingerprint]; the next request with the vanished token is 401. */
    fun revoke(fingerprint: Long) {
        webSockets.entries.removeIf { (session, binding) ->
            if (binding.fingerprint == fingerprint) {
                runCatching { session.cancel() }
                true
            } else false
        }
        revokedHooks.forEach { hook -> runCatching { hook(fingerprint) } }
    }

    /** Close only sessions bound to [names]; other machines' sessions stay open. */
    fun revokeMachines(names: Set<String>) {
        if (names.isEmpty()) return
        val revoked = names.toSet()
        webSockets.entries.removeIf { (session, binding) ->
            if (binding.machine?.let(revoked::contains) == true) {
                runCatching { session.cancel() }
                true
            } else false
        }
        machineRevokedHooks.forEach { hook -> runCatching { hook(revoked) } }
    }

    private enum class Capability(val wire: String) {
        POOL_READ("pool:read"),
        PRINCIPAL("principal"),
        CONFIG_READ("config:read"),
        CONFIG_WRITE("config:write"),
        SCREENSHOT("screenshot:read"),
        LEASE_WRITE("lease:write"),
        EMULATOR_CONTROL("emulator:control"),
        MCP("mcp:use"),
        MACHINE_ADMIN("machine:admin"),
    }

    private data class RouteRule(val capability: Capability, val serial: String? = null)

    /** The plan's route×method matrix, one enumeration for every gate. */
    private fun classify(method: String, path: String): RouteRule? {
        val segments = path.split('/').drop(1)
        fun at(vararg expected: String): Boolean =
            segments.size == expected.size && expected.indices.all { segments[it] == expected[it] }
        return when (method) {
            "GET" -> when {
                path == "/ws/events" -> RouteRule(Capability.POOL_READ)
                path == "/api/whoami" -> RouteRule(Capability.PRINCIPAL)
                path == "/api/config" -> RouteRule(Capability.CONFIG_READ)
                path == "/api/machines" -> RouteRule(Capability.MACHINE_ADMIN)
                path == "/api/enroll/requests" -> RouteRule(Capability.MACHINE_ADMIN)
                path == "/api/devices" || path == "/api/status" || path == "/api/doctor" ||
                    path == "/api/queue" || path == "/api/check" || path == "/api/emulators" ||
                    path == "/api/update" -> RouteRule(Capability.POOL_READ)
                path == "/mcp" -> RouteRule(Capability.MCP)
                segments.size == 4 && segments[0] == "api" && segments[1] == "devices" &&
                    segments[3] == "screenshot" ->
                    RouteRule(Capability.SCREENSHOT, decoded(segments[2]))
                segments.size == 4 && segments[0] == "api" && segments[1] == "devices" &&
                    segments[3] == "build-provenance" ->
                    RouteRule(Capability.SCREENSHOT, decoded(segments[2]))
                else -> null
            }
            "POST" -> when {
                path == "/mcp" -> RouteRule(Capability.MCP)
                path == "/api/machines" -> RouteRule(Capability.MACHINE_ADMIN)
                segments.size == 3 && segments[0] == "api" && segments[1] == "machines" ->
                    RouteRule(Capability.MACHINE_ADMIN)
                segments.size == 5 && segments[0] == "api" && segments[1] == "enroll" &&
                    segments[2] == "requests" &&
                    (segments[4] == "approve" || segments[4] == "reject") ->
                    RouteRule(Capability.MACHINE_ADMIN)
                path == "/api/leases" -> RouteRule(Capability.LEASE_WRITE)
                segments.size == 5 && segments[0] == "api" && segments[1] == "leases" &&
                    segments[2] == "tickets" && segments[4] == "poll" -> RouteRule(Capability.LEASE_WRITE)
                segments.size == 4 && segments[0] == "api" && segments[1] == "leases" &&
                    segments[3] == "renew" -> RouteRule(Capability.LEASE_WRITE)
                segments.size == 4 && segments[0] == "api" && segments[1] == "emulators" &&
                    (segments[3] == "start" || segments[3] == "stop") -> RouteRule(Capability.EMULATOR_CONTROL)
                segments.size == 4 && segments[0] == "api" && segments[1] == "devices" &&
                    segments[3] == "installs" -> RouteRule(Capability.LEASE_WRITE)
                else -> null
            }
            "PUT" -> when {
                path == "/api/config" -> RouteRule(Capability.CONFIG_WRITE)
                else -> null
            }
            "DELETE" -> when {
                path == "/mcp" -> RouteRule(Capability.MCP)
                segments.size == 3 && segments[0] == "api" && segments[1] == "machines" ->
                    RouteRule(Capability.MACHINE_ADMIN)
                segments.size == 4 && segments[0] == "api" && segments[1] == "leases" &&
                    segments[2] == "tickets" -> RouteRule(Capability.LEASE_WRITE)
                segments.size == 3 && segments[0] == "api" && segments[1] == "leases" ->
                    RouteRule(Capability.LEASE_WRITE)
                else -> null
            }
            else -> null
        }
    }

    private fun decoded(segment: String): String = runCatching { segment.decodeURLPart() }.getOrDefault(segment)
}

/** The access-table generation and whitelist machine an open WS session authenticated with. */
internal data class SessionBinding(val fingerprint: Long, val machine: String?)

/** The authenticated principal of the current call, set by the gate before routing. */
val PrincipalKey = AttributeKey<Principal>("corral.principal")

const val MISSING_TOKEN_BODY = "corral: access token required (see ~/.config/corral/access)"

/**
 * The only two public enrollment route shapes: collection POST `/api/enroll/requests` and
 * four-segment status GET `/api/enroll/requests/<non-empty-id>`. No trailing slash, empty id,
 * query string or prefix sibling qualifies; collection GET and approve/reject are never public.
 */
internal fun isPublicEnrollmentRoute(method: String, path: String): Boolean {
    if ('?' in path || '#' in path) return false
    val segments = path.split('/').drop(1)
    return when (method) {
        "POST" -> path == "/api/enroll/requests"
        "GET" -> segments.size == 4 && segments[0] == "api" && segments[1] == "enroll" &&
            segments[2] == "requests" && segments[3].isNotEmpty()
        else -> false
    }
}

/** `Authorization: Bearer <token>` → token; any other scheme is unauthenticated, never guessed. */
fun bearerToken(header: String?): String? {
    val value = header?.trim() ?: return null
    if (!value.startsWith("Bearer ", ignoreCase = true)) return null
    return value.substring("Bearer ".length).trim().takeIf { it.isNotEmpty() }
}

/**
 * The one application-pipeline gate. Runs before `routing`, so a route body can never be reached
 * by an unauthenticated or unauthorised caller — including `/mcp` and the WS upgrade.
 */
fun Application.installAccessControl(access: AccessControl) = intercept(ApplicationCallPipeline.Plugins) {
    if (!access.tokenMode) return@intercept   // legacy-local, latched at start: no gate
    if (isPublicEnrollmentRoute(call.request.httpMethod.value, call.request.path())) return@intercept
    val current = access.current() ?: return@intercept
    val principal = access.resolve(
        current,
        bearerToken(call.request.header(HttpHeaders.Authorization)),
        access.sourceAddressOf(call),
    )
    if (principal == null) {
        call.respondText(MISSING_TOKEN_BODY, status = HttpStatusCode.Unauthorized)
        finish()
        return@intercept
    }
    call.attributes.put(PrincipalKey, principal)
    val denial = access.authorize(current, principal, call.request.httpMethod.value, call.request.path())
    if (denial != null) {
        call.respondText(denial.reason, status = HttpStatusCode.Forbidden)
        finish()
    }
}
