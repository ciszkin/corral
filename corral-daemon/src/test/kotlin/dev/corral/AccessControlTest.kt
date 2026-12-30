package dev.corral

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.path
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import io.ktor.websocket.close
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Task 2's acceptance: every row of the plan's route×method matrix, plus the Review Focus pins. */
class AccessControlTest {
    private val rule = "rule-token-aaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val monitor = "monitor-token-bbbbbbbbbbbbbbbbbbbbbbbbb"

    private fun accessFile(
        ruleToken: String? = rule,
        monitorToken: String? = monitor,
        grants: String? = null,
    ): Path {
        val dir = createTempDirectory("access")
        return dir.resolve("access").also { path ->
            val lines = buildList {
                ruleToken?.let { add("${AccessFile.RULE_KEY}=$it") }
                monitorToken?.let { add("${AccessFile.MONITOR_KEY}=$it") }
                grants?.let { add("${AccessFile.SCREENSHOTS_KEY}=$it") }
            }
            Files.writeString(path, lines.joinToString("\n", postfix = "\n"))
        }
    }

    private fun whitelistDir(): Path = createTempDirectory("whitelist").resolve("whitelist.d")

    private fun addMachine(
        dir: Path,
        name: String,
        ip: String,
        role: DaemonRole,
        enabled: Boolean = true,
    ) {
        Whitelist.write(dir, MachineEntry(name = name, ip = ip, role = role, enabled = enabled))
    }

    private fun tokenDaemon(
        access: AccessControl,
        devices: List<Device> = listOf(Device("dev1", "device")),
        screenshotter: ScreenshotSource? = null,
        policy: ScreenshotPolicy? = null,
        config: DaemonConfig? = null,
    ) = AppEnv(
        { devices }, LeaseManager({ devices }, null), screenshotter = screenshotter, policy = policy,
        config = config, access = access)

    private fun ApplicationTestBuilder.corral(env: AppEnv) {
        // The loopback Host guard is covered by ApiTest/McpTest and is orthogonal to the token gate;
        // omitting it here keeps the matrix about authentication/authorisation only (the Ktor test
        // client sends no Host header on a relative URL, which the guard would rightly refuse).
        application { corralModule(env); installMcp(env) }
    }

    /**
     * A real WebSocket route that tracks each connection against [AccessControl] with the machine
     * name in the path (or null for "bearer"). The gate is left off so the test can bind any machine
     * without forging a source address; revocation still runs through the production track/cancel path.
     */
    private fun ApplicationTestBuilder.corralWithSocketSeam(access: AccessControl) {
        val devices = listOf(Device("dev1", "device"))
        val env = AppEnv({ devices }, LeaseManager({ devices }, null))
        application {
            corralModule(env)
            routing {
                webSocket("/test-ws/{machine}") {
                    val machine = call.parameters["machine"]!!.takeIf { it != "bearer" }
                    access.track(this, machine)
                    send(Frame.Text("ready"))
                    for (frame in incoming) {
                        if (frame is Frame.Text) send(Frame.Text(frame.readText()))
                    }
                }
            }
        }
    }

    private suspend fun DefaultClientWebSocketSession.awaitReady() {
        val first = withTimeout(5_000) { incoming.receive() }
        assertEquals("ready", (first as? Frame.Text)?.readText())
    }

    /** Round-trips one frame; null when the server closed/cancelled the socket. */
    private suspend fun DefaultClientWebSocketSession.ping(): String? = runCatching {
        withTimeout(2_000) {
            send(Frame.Text("ping"))
            (incoming.receive() as? Frame.Text)?.readText()
        }
    }.getOrNull()

    private fun assertAllowed(status: HttpStatusCode, where: String) {
        assertNotEquals(HttpStatusCode.Unauthorized, status, "$where must not be 401 for an authenticated principal")
        assertNotEquals(HttpStatusCode.Forbidden, status, "$where must not be 403 for an authenticated principal")
    }

    private fun assertRefused(status: HttpStatusCode, where: String) {
        assertEquals(HttpStatusCode.Forbidden, status, "$where must be 403 for a monitor")
    }

    // ---- rows 1–9: the read surface both roles may use --------------------------------

    @Test fun ruleReachesEveryReadRoute() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        suspend fun status(path: String) = client.get(path) { header(HttpHeaders.Authorization, "Bearer $rule") }.status
        assertEquals(HttpStatusCode.OK, status("/api/devices"))
        assertEquals(HttpStatusCode.OK, status("/api/status"))
        assertEquals(HttpStatusCode.OK, status("/api/queue"))
        assertEquals(HttpStatusCode.OK, status("/api/check?serial=dev1&owner=x"))
        assertEquals(HttpStatusCode.OK, status("/api/update"))
        // these need wiring the default test env does not have; allowed is what the matrix asserts
        assertAllowed(status("/api/doctor"), "/api/doctor")
        assertAllowed(status("/api/emulators"), "/api/emulators")
        val who = client.get("/api/whoami") { header(HttpHeaders.Authorization, "Bearer $rule") }
        assertEquals(HttpStatusCode.OK, who.status)
        assertEquals("rule", Json.parseToJsonElement(who.bodyAsText()).jsonObject["role"]?.jsonPrimitive?.content)
    }

    @Test fun monitorReachesEveryReadRoute() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        suspend fun status(path: String) = client.get(path) { header(HttpHeaders.Authorization, "Bearer $monitor") }.status
        assertEquals(HttpStatusCode.OK, status("/api/devices"))
        assertEquals(HttpStatusCode.OK, status("/api/status"))
        assertEquals(HttpStatusCode.OK, status("/api/queue"))
        assertEquals(HttpStatusCode.OK, status("/api/check?serial=dev1&owner=x"))
        assertEquals(HttpStatusCode.OK, status("/api/update"))
        assertAllowed(status("/api/doctor"), "/api/doctor")
        assertAllowed(status("/api/emulators"), "/api/emulators")
        val who = client.get("/api/whoami") { header(HttpHeaders.Authorization, "Bearer $monitor") }
        assertEquals(HttpStatusCode.OK, who.status)
        assertEquals("monitor", Json.parseToJsonElement(who.bodyAsText()).jsonObject["role"]?.jsonPrimitive?.content)
    }

    @Test fun monitorWebsocketUpgradeSucceeds() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val ws = createClient { install(WebSockets) }
        val session = ws.webSocketSession("/ws/events") { header(HttpHeaders.Authorization, "Bearer $monitor") }
        // a completed handshake is the assertion; the test env has no events stream
        session.close()
    }

    @Test fun ruleWebsocketUpgradeSucceeds() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val ws = createClient { install(WebSockets) }
        val session = ws.webSocketSession("/ws/events") { header(HttpHeaders.Authorization, "Bearer $rule") }
        session.close()
    }

    // ---- rows 10–19: rule-only routes ------------------------------------------------

    @Test fun monitorGetConfigIs403() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val r = client.get("/api/config") { header(HttpHeaders.Authorization, "Bearer $monitor") }
        assertEquals(HttpStatusCode.Forbidden, r.status)
    }

    @Test fun monitorPutConfigIs403() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val r = client.put("/api/config") {
            header(HttpHeaders.Authorization, "Bearer $monitor")
            contentType(ContentType.Application.Json)
            setBody("""{"settings":{"CORRAL_SCREENSHOTS":"open"}}""")
        }
        assertEquals(HttpStatusCode.Forbidden, r.status)
    }

    @Test fun monitorIs403OnEveryLeaseMutation() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        suspend fun HttpRequestBuilder.body(block: HttpRequestBuilder.() -> Unit) {
            header(HttpHeaders.Authorization, "Bearer $monitor")
            block()
        }
        val claim = client.post("/api/leases") {
            body { contentType(ContentType.Application.Json); setBody("""{"selector":{"serial":"dev1"},"owner":"m"}""") }
        }
        assertRefused(claim.status, "POST /api/leases")
        val poll = client.post("/api/leases/tickets/t/poll") {
            body { contentType(ContentType.Application.Json); setBody("""{"owner":"m"}""") }
        }
        assertRefused(poll.status, "POST /api/leases/tickets/t/poll")
        assertRefused(client.delete("/api/leases/tickets/t") {
            body { contentType(ContentType.Application.Json); setBody("""{"owner":"m"}""") }
        }.status, "DELETE /api/leases/tickets/t")
        assertRefused(client.delete("/api/leases/dev1") {
            body { contentType(ContentType.Application.Json); setBody("""{"owner":"m","force":true}""") }
        }.status, "DELETE /api/leases/dev1")
        assertRefused(client.post("/api/leases/dev1/renew") {
            body { contentType(ContentType.Application.Json); setBody("""{"owner":"m"}""") }
        }.status, "POST /api/leases/dev1/renew")
    }

    @Test fun monitorIs403OnEmulatorControl() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        suspend fun post(path: String) = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $monitor")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertRefused(post("/api/emulators/Pixel/start").status, "start")
        assertRefused(post("/api/emulators/Pixel/stop").status, "stop")
    }

    @Test fun ruleReachesTheRuleOnlyRoutes() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        suspend fun post(path: String) = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $rule")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertAllowed(client.get("/api/config") { header(HttpHeaders.Authorization, "Bearer $rule") }.status,
            "GET /api/config")
        assertAllowed(client.put("/api/config") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            contentType(ContentType.Application.Json)
            setBody("""{"settings":{"CORRAL_SCREENSHOTS":"strict"}}""")
        }.status, "PUT /api/config")
        assertAllowed(client.post("/api/leases") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"r"}""")
        }.status, "POST /api/leases")
        // rows 14–17: the rule side of every lease mutation the monitor test only denies
        assertAllowed(client.post("/api/leases/tickets/t1/poll") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            contentType(ContentType.Application.Json)
            setBody("""{"owner":"r"}""")
        }.status, "POST /api/leases/tickets/{t}/poll")
        assertAllowed(client.delete("/api/leases/tickets/t1") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            contentType(ContentType.Application.Json)
            setBody("""{"owner":"r"}""")
        }.status, "DELETE /api/leases/tickets/{t}")
        assertAllowed(client.delete("/api/leases/dev1") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            contentType(ContentType.Application.Json)
            setBody("""{"owner":"r","force":true}""")
        }.status, "DELETE /api/leases/{serial}")
        assertAllowed(client.post("/api/leases/dev1/renew") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            contentType(ContentType.Application.Json)
            setBody("""{"owner":"r"}""")
        }.status, "POST /api/leases/{serial}/renew")
        assertAllowed(post("/api/emulators/Pixel/start").status, "emulator start")
        assertAllowed(post("/api/emulators/Pixel/stop").status, "emulator stop")
    }

    // ---- row 20: /mcp is gated like REST, every call ----------------------------------

    @Test fun monitorIs403OnEveryMcpCallIncludingInitialize() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        suspend fun mcp(method: String, body: String? = null) = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $monitor")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        val initialize = mcp("initialize",
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"monitor","version":"1"}}}""")
        assertEquals(HttpStatusCode.Forbidden, initialize.status)
        val text = initialize.bodyAsText()
        assertFalse(text.contains("\"result\""), "initialize must never execute for a monitor: $text")
        assertFalse(text.contains("protocolVersion"), "initialize must never answer a monitor: $text")

        val list = mcp("tools/list", """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        assertEquals(HttpStatusCode.Forbidden, list.status)
        assertFalse(list.bodyAsText().contains("\"tools\""))

        // GET is a 405 for a valid rule and a 403 for a monitor: the method never escapes the gate.
        assertEquals(HttpStatusCode.MethodNotAllowed, client.get("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $rule")
        }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $monitor")
        }.status)

        // DELETE too, even with no session.
        assertEquals(HttpStatusCode.Forbidden, client.delete("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $monitor")
        }.status)
    }

    @Test fun ruleMcpInitializeExecutes() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val r = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"rule","version":"1"}}}""")
        }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.bodyAsText().contains("protocolVersion"))
    }

    // ---- row 21: unknown route or method denies even a rule principal ------------------

    @Test fun unknownRouteIs403EvenForRule() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/nope") {
            header(HttpHeaders.Authorization, "Bearer $rule")
        }.status)
    }

    @Test fun unknownMethodOnAKnownPathIs403EvenForRule() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        // PATCH /api/devices: the canonical method-switch probe
        assertEquals(HttpStatusCode.Forbidden, client.request("/api/devices") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            method = HttpMethod.Patch
        }.status)
        // GET on a mutating route's sibling path is its own row, not "any method passes because GET does"
        assertEquals(HttpStatusCode.Forbidden, client.delete("/api/devices") {
            header(HttpHeaders.Authorization, "Bearer $rule")
        }.status)
    }

    // ---- row 22: missing / invalid / rotated tokens are 401, not 403 ------------------

    @Test fun tokenlessLoopbackIs401InTokenMode() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val read = client.get("/api/devices")
        assertEquals(HttpStatusCode.Unauthorized, read.status)
        val text = read.bodyAsText()
        assertTrue(text.contains("~/.config/corral/access"), "the 401 must point at the access file: $text")
        assertFalse(text.contains(rule), "the 401 must never echo a token")

        assertEquals(HttpStatusCode.Unauthorized, client.put("/api/config") {
            contentType(ContentType.Application.Json)
            setBody("""{"settings":{}}""")
        }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/mcp") {
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        }.status)
    }

    @Test fun tokenlessWebsocketUpgradeIsRefusedInTokenMode() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val ws = createClient { install(WebSockets) }
        assertFails {
            withTimeout(5_000) { ws.webSocketSession("/ws/events") }
        }
    }

    @Test fun invalidTokenIs401AndTheBodiesStayDistinguishable() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile())))
        val unauthorized = client.get("/api/devices") { header(HttpHeaders.Authorization, "Bearer nope") }
        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
        val body401 = unauthorized.bodyAsText()

        val forbidden = client.get("/api/config") { header(HttpHeaders.Authorization, "Bearer $monitor") }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        val body403 = forbidden.bodyAsText()

        assertNotEquals(body401, body403)
        assertTrue(body403.contains("monitor"), "a 403 names the denied capability/role: $body403")
    }

    @Test fun halfWrittenAccessFileMakesTheMissingRole401() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile(monitorToken = null))))
        assertEquals(HttpStatusCode.OK, client.get("/api/devices") {
            header(HttpHeaders.Authorization, "Bearer $rule")
        }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/devices") {
            header(HttpHeaders.Authorization, "Bearer $monitor")
        }.status)
    }

    @Test fun rotationRevokesTheOldTokenAndClosesTheOpenSocket() = testApplication {
        val path = accessFile()
        val access = AccessControl(path)
        val leases = LeaseManager({ listOf(Device("dev1", "device")) }, null)
        val eventsScope = CoroutineScope(Job())
        val events = Events({ emptyList() }, { emptyList() }, eventsScope)
        val env = AppEnv({ listOf(Device("dev1", "device")) }, leases, events = events, access = access)
        corral(env)
        events.start()
        try {
            val ws = createClient { install(WebSockets) }
            val http = createClient { }
            val session = ws.webSocketSession("/ws/events") { header(HttpHeaders.Authorization, "Bearer $monitor") }
            // hello frame proves the socket is established
            withTimeout(5_000) { session.incoming.receive() }

            val rotated = "monitor-token-cccccccccccccccccccccccccccc"
            Thread.sleep(5)
            AccessFile.upsert(path, DaemonRole.MONITOR, rotated)

            // the next request with the NEW token reloads the table and revokes the old fingerprint
            assertEquals(HttpStatusCode.OK, http.get("/api/devices") {
                header(HttpHeaders.Authorization, "Bearer $rotated")
            }.status)
            assertEquals(HttpStatusCode.Unauthorized, http.get("/api/devices") {
                header(HttpHeaders.Authorization, "Bearer $monitor")
            }.status)
            // the revocation closes the open socket: the next receive ends the channel
            val closed = withTimeoutOrNull(5_000) {
                runCatching { while (true) session.incoming.receive() }
                true
            }
            assertTrue(closed == true, "a rotation must close the WS bound to the vanished token")
        } finally {
            eventsScope.cancel()
        }
    }

    // ---- row 12: the screenshot grant is object-level; ?owner= never grants a monitor ----

    private object FakeShots : ScreenshotSource {
        override suspend fun capture(serial: String): ByteArray = "png".encodeToByteArray()
    }

    private suspend fun ApplicationTestBuilder.monitorShot(serial: String, owner: String? = null) =
        client.get("/api/devices/$serial/screenshot" + (owner?.let { "?owner=$it" } ?: "")) {
            header(HttpHeaders.Authorization, "Bearer $monitor")
        }

    @Test fun monitorOwnerParameterNeverGrants() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile()), screenshotter = FakeShots,
            policy = ScreenshotPolicy("strict", "corral-ui")))
        // the installer seeds CORRAL_SCREENSHOT_OBSERVERS=corral-ui; that string must grant nothing
        assertEquals(HttpStatusCode.Forbidden, monitorShot("ser-1", owner = "corral-ui").status)
        assertEquals(HttpStatusCode.Forbidden, monitorShot("ser-1", owner = "corral-ui").status)
    }

    @Test fun monitorScreenshotGrantIsBoundToTheExactSerial() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile(grants = "ser-9")), screenshotter = FakeShots,
            policy = ScreenshotPolicy("strict")))
        assertEquals(HttpStatusCode.OK, monitorShot("ser-9").status)
        // the query string is ignored in both directions
        assertEquals(HttpStatusCode.OK, monitorShot("ser-9", owner = "someone-else").status)
        assertEquals(HttpStatusCode.Forbidden, monitorShot("ser-1", owner = "corral-ui").status)
    }

    @Test fun monitorWildcardGrantCoversEverySerial() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile(grants = "*")), screenshotter = FakeShots))
        assertEquals(HttpStatusCode.OK, monitorShot("ser-1").status)
        assertEquals(HttpStatusCode.OK, monitorShot("ser-2").status)
    }

    @Test fun monitorWithoutAGrantLineIsDenied() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile()), screenshotter = FakeShots,
            policy = ScreenshotPolicy("open")))
        // even CORRAL_SCREENSHOTS=open is rule-path policy: a monitor still needs the grant
        assertEquals(HttpStatusCode.Forbidden, monitorShot("ser-1").status)
    }

    @Test fun ruleScreenshotPathKeepsTodayPolicy() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile()), screenshotter = FakeShots,
            policy = ScreenshotPolicy("strict", "corral-ui")))
        suspend fun ruleShot(serial: String, owner: String) =
            client.get("/api/devices/$serial/screenshot?owner=$owner") {
                header(HttpHeaders.Authorization, "Bearer $rule")
            }.status
        assertEquals(HttpStatusCode.OK, ruleShot("ser-1", "corral-ui"))   // the seeded observer
        assertEquals(HttpStatusCode.Forbidden, ruleShot("ser-1", "stranger"))
    }

    @Test fun ruleRotationDropsTheAgentMcpSession() = testApplication {
        val path = accessFile()
        val access = AccessControl(path)
        corral(tokenDaemon(access))
        suspend fun mcp(body: String, sid: String?, token: String) = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            sid?.let { header("mcp-session-id", it) }
            setBody(body)
        }
        val init = mcp(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"agent","version":"1"}}}""",
            null, rule)
        assertEquals(HttpStatusCode.OK, init.status)
        val sid = init.headers["mcp-session-id"]!!

        val rotated = "rule-token-dddddddddddddddddddddddddddddd"
        Thread.sleep(5)
        AccessFile.upsert(path, DaemonRole.RULE, rotated)
        // a request with the new token reloads the table and revokes the old generation
        assertEquals(HttpStatusCode.OK, client.get("/api/devices") {
            header(HttpHeaders.Authorization, "Bearer $rotated")
        }.status)

        var last: HttpStatusCode? = null
        withTimeout(5_000) {
            while (true) {
                last = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", sid, rotated).status
                if (last != HttpStatusCode.OK) break
                delay(25)
            }
        }
        assertTrue(last == HttpStatusCode.NotFound || last == HttpStatusCode.BadRequest,
            "a rule rotation must drop the agent's MCP session; last status was $last")
    }

    // ---- legacy-local mode: no file, today's behaviour exactly ------------------------
    @Test fun noAccessFileLeavesLegacyLocalModeUntouched() = testApplication {
        corral(tokenDaemon(AccessControl(accessFile().resolveSibling("absent"))))
        assertEquals(HttpStatusCode.OK, client.get("/api/devices").status)
        // config is unwired in the default env; a 503 is the legacy answer, never a 401/403
        assertAllowed(client.get("/api/config") { header(HttpHeaders.Host, "127.0.0.1:8798") }.status, "GET /api/config")
        assertEquals(HttpStatusCode.OK, client.post("/api/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"legacy"}""")
        }.status)
    }

    @Test fun legacyLocalModeNeverInstallsAGate() = testApplication {
        // a null access control is the same thing as an absent file in the daemon: no interceptor
        corral(tokenDaemon(AccessControl(accessFile().resolveSibling("absent"))))
        val ws = createClient { install(WebSockets) }
        val session = ws.webSocketSession("/ws/events")
        session.close()
    }

    // ---- the mode is latched at daemon start: no runtime file change opens or closes the gate ----

    @Test fun deletingTheAccessFileAtRuntimeKeepsTheGateEnforcing() = testApplication {
        val path = accessFile()
        corral(tokenDaemon(AccessControl(path)))
        suspend fun get(bearer: String?, route: String = "/api/devices") = client.get(route) {
            bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }.status
        suspend fun monitorPutConfig() = client.put("/api/config") {
            header(HttpHeaders.Authorization, "Bearer $monitor")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }.status

        // token mode before the deletion
        assertEquals(HttpStatusCode.Unauthorized, get(null))
        assertEquals(HttpStatusCode.OK, get(rule))
        assertRefused(monitorPutConfig(), "monitor PUT /api/config in token mode")

        Files.delete(path)

        // a deleted file must not flip the gate fail-open to legacy-local: same 401s and 403s
        assertEquals(HttpStatusCode.Unauthorized, get(null),
            "a tokenless request after the file was deleted must still be 401, never legacy-local")
        assertEquals(HttpStatusCode.Unauthorized, get("not-a-token"))
        assertEquals(HttpStatusCode.OK, get(rule), "the table loaded at start stays in force")
        assertRefused(monitorPutConfig(), "monitor PUT /api/config after the file was deleted")
        assertEquals(HttpStatusCode.Forbidden, get(rule, "/api/nope"))
    }

    @Test fun accessFileAppearingAtRuntimeDoesNotEnableTokenModeWithoutARestart() = testApplication {
        val path = accessFile().resolveSibling("created-later")
        corral(tokenDaemon(AccessControl(path)))
        suspend fun status(bearer: String?, route: String = "/api/devices") = client.get(route) {
            bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }.status

        // started without a file: legacy-local
        assertEquals(HttpStatusCode.OK, status(null))

        Files.writeString(path, "${AccessFile.RULE_KEY}=$rule\n${AccessFile.MONITOR_KEY}=$monitor\n")

        // still legacy-local: the mode is latched until the daemon restarts
        assertEquals(HttpStatusCode.OK, status(null))
        assertEquals(HttpStatusCode.OK, status(monitor))
        assertAllowed(client.put("/api/config") {
            header(HttpHeaders.Authorization, "Bearer $monitor")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }.status, "a late-created access file must not start gating this process")
    }

    // ---- machine whitelist: source-address authentication in token mode ------------------

    @Test fun loopbackSourceNeverMatchesAWhitelistEntry() {
        val wl = whitelistDir()
        addMachine(wl, "local4", "127.0.0.1", DaemonRole.RULE)
        addMachine(wl, "local6", "::1", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)

        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "127.0.0.1"))
        assertEquals(AccessDecision.Unauthorized, access.decide("PUT", "/api/config", null, "127.0.0.1"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "::1"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "0:0:0:0:0:0:0:1"))
        assertNull(access.principalFor(null, "127.0.0.1"))
        assertNull(access.principalFor(null, "::1"))
    }

    @Test fun isLoopbackRecognizesLoopbackLiteralsAndNeverResolvesNames() {
        val access = AccessControl(accessFile(), whitelistDir())
        assertTrue(access.isLoopback("127.0.0.1"))
        assertTrue(access.isLoopback("127.255.255.254"))
        assertTrue(access.isLoopback("::1"))
        assertTrue(access.isLoopback("0:0:0:0:0:0:0:1"))

        assertFalse(access.isLoopback(null))
        assertFalse(access.isLoopback(""))
        assertFalse(access.isLoopback("100.64.0.1"))
        assertFalse(access.isLoopback("2001:db8::1"))
        assertFalse(access.isLoopback("::"))
        assertFalse(access.isLoopback("example.com"))
        assertFalse(access.isLoopback("localhost"))
        assertFalse(access.isLoopback("127.0.0.999"))
        assertFalse(access.isLoopback("100.64.0.1:8798"))
    }

    @Test fun enabledRuleMachineIsAuthorizedBySourceAddress() {
        val wl = whitelistDir()
        addMachine(wl, "desk-rule", "100.64.0.10", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)

        assertEquals(AccessDecision.Allow, access.decide("PUT", "/api/config", null, "100.64.0.10"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/config", null, "100.64.0.10"))
        assertEquals(AccessDecision.Allow, access.decide("POST", "/api/leases", null, "100.64.0.10"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", null, "100.64.0.10"))
        assertTrue(access.decide("GET", "/api/nope", null, "100.64.0.10") is AccessDecision.Forbidden,
            "a whitelisted rule machine still hits the unknown-route denial")

        val principal = access.principalFor(null, "100.64.0.10")
        assertNotNull(principal)
        assertEquals(DaemonRole.RULE, principal.role)
        assertEquals("desk-rule", principal.machine)
    }

    @Test fun enabledMonitorMachineGetsTheMonitorMatrix() {
        val wl = whitelistDir()
        addMachine(wl, "desk-monitor", "100.64.0.11", DaemonRole.MONITOR)
        val access = AccessControl(accessFile(), wl)

        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", null, "100.64.0.11"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/status", null, "100.64.0.11"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/whoami", null, "100.64.0.11"))
        assertTrue(access.decide("GET", "/api/config", null, "100.64.0.11") is AccessDecision.Forbidden)
        assertTrue(access.decide("PUT", "/api/config", null, "100.64.0.11") is AccessDecision.Forbidden)
        assertTrue(access.decide("POST", "/api/leases", null, "100.64.0.11") is AccessDecision.Forbidden)
        assertTrue(access.decide("POST", "/api/emulators/Pixel/start", null, "100.64.0.11") is AccessDecision.Forbidden)
        assertTrue(access.decide("POST", "/mcp", null, "100.64.0.11") is AccessDecision.Forbidden)
        assertTrue(access.decide("GET", "/api/nope", null, "100.64.0.11") is AccessDecision.Forbidden)
        assertTrue(access.decide("GET", "/api/devices/ser-1/screenshot", null, "100.64.0.11") is AccessDecision.Forbidden)

        val principal = access.principalFor(null, "100.64.0.11")
        assertNotNull(principal)
        assertEquals(DaemonRole.MONITOR, principal.role)
        assertEquals("desk-monitor", principal.machine)
    }

    @Test fun monitorMachineScreenshotUsesTheAccessFileGlobalGrants() {
        val wl = whitelistDir()
        addMachine(wl, "desk-monitor", "100.64.0.12", DaemonRole.MONITOR)

        val granted = AccessControl(accessFile(grants = "ser-9"), wl)
        assertEquals(AccessDecision.Allow,
            granted.decide("GET", "/api/devices/ser-9/screenshot", null, "100.64.0.12"))
        assertTrue(granted.decide("GET", "/api/devices/ser-1/screenshot", null, "100.64.0.12") is AccessDecision.Forbidden)

        val wildcard = AccessControl(accessFile(grants = "*"), wl)
        assertEquals(AccessDecision.Allow, wildcard.decide("GET", "/api/devices/ser-1/screenshot", null, "100.64.0.12"))

        val noGrants = AccessControl(accessFile(), wl)
        assertTrue(noGrants.decide("GET", "/api/devices/ser-9/screenshot", null, "100.64.0.12") is AccessDecision.Forbidden)
    }

    @Test fun disabledOrUnknownMachineFallsBackToUnauthorized() {
        val wl = whitelistDir()
        addMachine(wl, "disabled", "100.64.0.13", DaemonRole.RULE, enabled = false)
        addMachine(wl, "other", "100.64.0.14", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)

        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "100.64.0.13"))
        assertEquals(AccessDecision.Unauthorized, access.decide("PUT", "/api/config", null, "100.64.0.13"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "100.64.0.99"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, null))
        assertNull(access.principalFor(null, "100.64.0.13"))
        assertNull(access.principalFor(null, "100.64.0.99"))
        assertNull(access.principalFor(null, null))
    }

    @Test fun validRuleBearerWinsOverMonitorWhitelistEntryOnSameSource() {
        val wl = whitelistDir()
        addMachine(wl, "laptop", "100.64.0.15", DaemonRole.MONITOR)
        val access = AccessControl(accessFile(), wl)

        assertEquals(AccessDecision.Allow, access.decide("PUT", "/api/config", rule, "100.64.0.15"))
        val rulePrincipal = access.principalFor(rule, "100.64.0.15")
        assertNotNull(rulePrincipal)
        assertEquals(DaemonRole.RULE, rulePrincipal.role)
        assertNull(rulePrincipal.machine)

        assertTrue(access.decide("PUT", "/api/config", monitor, "100.64.0.15") is AccessDecision.Forbidden)
        val monitorPrincipal = access.principalFor(monitor, "100.64.0.15")
        assertNotNull(monitorPrincipal)
        assertEquals(DaemonRole.MONITOR, monitorPrincipal.role)
        assertNull(monitorPrincipal.machine)

        assertTrue(access.decide("PUT", "/api/config", null, "100.64.0.15") is AccessDecision.Forbidden)
        val machinePrincipal = access.principalFor(null, "100.64.0.15")
        assertNotNull(machinePrincipal)
        assertEquals(DaemonRole.MONITOR, machinePrincipal.role)
        assertEquals("laptop", machinePrincipal.machine)
    }

    @Test fun missingWhitelistDirectoryMatchesThePreWhitelistDecisionTable() {
        val access = AccessControl(accessFile(grants = "ser-9"), createTempDirectory("wl").resolve("absent"))

        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", rule, "100.64.0.20"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", monitor, "100.64.0.20"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "100.64.0.20"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, null))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "127.0.0.1"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", "bad", "100.64.0.20"))
        assertTrue(access.decide("PUT", "/api/config", monitor, "100.64.0.20") is AccessDecision.Forbidden)
        assertEquals(AccessDecision.Allow, access.decide("PUT", "/api/config", rule, "100.64.0.20"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices/ser-9/screenshot", monitor, null))
        assertTrue(access.decide("GET", "/api/devices/ser-1/screenshot", monitor, null) is AccessDecision.Forbidden)
    }

    @Test fun legacyLocalModeNeverConsultsTheWhitelist() {
        val wl = whitelistDir()
        addMachine(wl, "local", "127.0.0.1", DaemonRole.RULE)
        addMachine(wl, "remote", "100.64.0.30", DaemonRole.RULE)
        val access = AccessControl(accessFile().resolveSibling("absent"), wl)

        assertFalse(access.tokenMode)
        assertEquals(AccessDecision.Allow, access.decide("PUT", "/api/config", null, "100.64.0.30"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", null, "127.0.0.1"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", null, null))
        assertNull(access.principalFor(null, "100.64.0.30"))
    }

    @Test fun unparseableHostnameAndNullSourcesNeverWhitelist() {
        val wl = whitelistDir()
        addMachine(wl, "net-rule", "100.64.0.16", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)

        for (source in listOf(
            null, "", " ", "example.com", "not-an-ip", "100.64.0.999", "100.640.0.16",
            "100.64.0.0/24", "100.64.0.16:8798", "agent-1.tailnet", "0:0:0:0:0:0:0:2",
        )) {
            assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, source),
                "source=$source must never match a whitelist entry")
            assertFalse(access.isLoopback(source), "source=$source is not loopback")
            assertNull(access.principalFor(null, source), "source=$source yields no principal")
        }
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", null, "100.64.0.16"))
    }

    @Test fun invalidWhitelistEntriesNeverMatch() {
        val wl = createTempDirectory("wl-invalid").resolve("whitelist.d")
        Files.createDirectories(wl)
        fun raw(name: String, ip: String, role: String = "rule", recordedName: String = name) {
            Files.writeString(wl.resolve(name),
                "${Whitelist.NAME_KEY}=$recordedName\n" +
                    "${Whitelist.IP_KEY}=$ip\n" +
                    "${Whitelist.ROLE_KEY}=$role\n" +
                    "${Whitelist.ENABLED_KEY}=true\n")
        }
        raw("hostname-ip", "agent-1.tailnet")
        raw("bad-octet", "100.64.0.999")
        raw("cidr-ip", "100.64.0.0/24")
        raw("bad-role", "100.64.0.40", role = "admin")
        raw("mismatched-name", "100.64.0.41", recordedName = "different-name")
        // the valid file pins the hostname test to a real IP entry; a source hostname must still never match
        addMachine(wl, "valid-host", "100.64.0.42", DaemonRole.RULE)
        Files.writeString(wl.resolve("valid-host"),
            Files.readString(wl.resolve("valid-host")) + "${Whitelist.HOSTNAME_KEY}=agent-1.tailnet\n")
        val access = AccessControl(accessFile(), wl)

        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "agent-1.tailnet"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "100.64.0.999"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "100.64.0.0/24"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "100.64.0.40"))
        assertEquals(AccessDecision.Unauthorized, access.decide("GET", "/api/devices", null, "100.64.0.41"))
        assertEquals(AccessDecision.Allow, access.decide("GET", "/api/devices", null, "100.64.0.42"))
    }

    // ---- machine whitelist live reload and per-machine session revocation ------------------

    @Test fun disablingMachineClosesOnlyItsOwnSocket() = testApplication {
        val wl = whitelistDir()
        addMachine(wl, "a", "100.64.1.1", DaemonRole.RULE)
        addMachine(wl, "b", "100.64.1.2", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)
        val revoked = mutableListOf<Set<String>>()
        access.onMachinesRevoked { revoked += it }
        corralWithSocketSeam(access)

        val ws = createClient { install(WebSockets) }
        val a = ws.webSocketSession("/test-ws/a")
        val b = ws.webSocketSession("/test-ws/b")
        a.awaitReady()
        b.awaitReady()

        Whitelist.setEnabled(wl, "a", false)
        access.current()

        assertNull(a.ping(), "disabling machine a must close its open socket")
        assertEquals("ping", b.ping(), "disabling machine a must leave machine b's socket open")
        assertEquals(listOf(setOf("a")), revoked)
        assertNull(access.principalFor(null, "100.64.1.1"))
        assertEquals("b", access.principalFor(null, "100.64.1.2")?.machine)
    }

    @Test fun deletingMachineFileClosesOnlyItsOwnSocket() = testApplication {
        val wl = whitelistDir()
        addMachine(wl, "a", "100.64.1.3", DaemonRole.RULE)
        addMachine(wl, "b", "100.64.1.4", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)
        val revoked = mutableListOf<Set<String>>()
        access.onMachinesRevoked { revoked += it }
        corralWithSocketSeam(access)

        val ws = createClient { install(WebSockets) }
        val a = ws.webSocketSession("/test-ws/a")
        val b = ws.webSocketSession("/test-ws/b")
        a.awaitReady()
        b.awaitReady()

        assertTrue(Whitelist.remove(wl, "a"))
        access.current()

        assertNull(a.ping(), "deleting machine a must close its open socket")
        assertEquals("ping", b.ping(), "deleting machine a must leave machine b's socket open")
        assertEquals(listOf(setOf("a")), revoked)
        assertNull(access.principalFor(null, "100.64.1.3"))
        assertEquals("b", access.principalFor(null, "100.64.1.4")?.machine)
    }

    @Test fun unrelatedWhitelistWriteCancelsNothing() = testApplication {
        val wl = whitelistDir()
        addMachine(wl, "a", "100.64.1.5", DaemonRole.RULE)
        addMachine(wl, "b", "100.64.1.6", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)
        val revoked = mutableListOf<Set<String>>()
        access.onMachinesRevoked { revoked += it }
        corralWithSocketSeam(access)

        val ws = createClient { install(WebSockets) }
        val a = ws.webSocketSession("/test-ws/a")
        val b = ws.webSocketSession("/test-ws/b")
        a.awaitReady()
        b.awaitReady()

        // another machine appears
        addMachine(wl, "c", "100.64.1.7", DaemonRole.RULE)
        access.current()
        assertEquals("ping", a.ping(), "adding machine c must not close a's socket")
        assertEquals("ping", b.ping(), "adding machine c must not close b's socket")

        // an existing machine's metadata changes
        val updated = Whitelist.load(wl).getValue("b").copy(note = "updated note")
        Whitelist.write(wl, updated)
        access.current()
        assertEquals("ping", a.ping(), "editing b's metadata must not close a's socket")
        assertEquals("ping", b.ping(), "editing b's metadata must not close b's socket")

        // unrelated file noise in the directory
        Files.writeString(wl.resolve("noise.tmp"), "not a machine entry\n")
        access.current()
        assertEquals("ping", a.ping(), "unrelated whitelist noise must not close a's socket")
        assertEquals("ping", b.ping(), "unrelated whitelist noise must not close b's socket")
        assertTrue(revoked.isEmpty(), "unrelated whitelist changes must not revoke any machine: $revoked")
    }

    @Test fun accessFileRotationStillClosesEveryGenerationSocket() = testApplication {
        val path = accessFile()
        val wl = whitelistDir()
        addMachine(wl, "a", "100.64.1.8", DaemonRole.RULE)
        addMachine(wl, "b", "100.64.1.9", DaemonRole.RULE)
        val access = AccessControl(path, wl)
        val revokedMachines = mutableListOf<Set<String>>()
        val revokedGenerations = mutableListOf<Long>()
        access.onMachinesRevoked { revokedMachines += it }
        access.onRevoked { revokedGenerations += it }
        corralWithSocketSeam(access)

        val ws = createClient { install(WebSockets) }
        val a = ws.webSocketSession("/test-ws/a")
        val b = ws.webSocketSession("/test-ws/b")
        a.awaitReady()
        b.awaitReady()

        val rotated = "rule-token-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        Thread.sleep(5)
        AccessFile.upsert(path, DaemonRole.RULE, rotated)
        access.current()

        assertNull(a.ping(), "access-file rotation must close every old-generation socket (a)")
        assertNull(b.ping(), "access-file rotation must close every old-generation socket (b)")
        assertTrue(revokedMachines.isEmpty(), "rotation is generation-wide, not a machine revocation: $revokedMachines")
        assertEquals(1, revokedGenerations.size)
        assertEquals(Whitelist.load(wl).keys, setOf("a", "b"), "rotation must not disturb the whitelist entries")
    }

    @Test fun whitelistDirectoryCreatedAfterStartIsPickedUpOnNextRequest() {
        val wl = whitelistDir()
        val access = AccessControl(accessFile(), wl)
        val revoked = mutableListOf<Set<String>>()
        access.onMachinesRevoked { revoked += it }
        assertFalse(Files.exists(wl))
        assertNull(access.principalFor(null, "100.64.1.10"))

        addMachine(wl, "late", "100.64.1.10", DaemonRole.RULE)
        assertNotNull(access.current())
        assertEquals("late", access.principalFor(null, "100.64.1.10")?.machine)
        assertTrue(revoked.isEmpty(), "creating whitelist.d after start must not revoke anything: $revoked")

        // the late-created directory is now the baseline: disabling that entry revokes it
        assertTrue(Whitelist.setEnabled(wl, "late", false))
        access.current()
        assertEquals(listOf(setOf("late")), revoked)
        assertNull(access.principalFor(null, "100.64.1.10"))
    }

    @Test fun revokeMachinesNotifiesOnlyMachineHooksWithTheRevokedNames() {
        val wl = whitelistDir()
        addMachine(wl, "a", "100.64.1.11", DaemonRole.RULE)
        addMachine(wl, "b", "100.64.1.12", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)
        val machineHooks = mutableListOf<Set<String>>()
        val generationHooks = mutableListOf<Long>()
        access.onMachinesRevoked { machineHooks += it }
        access.onRevoked { generationHooks += it }

        access.current()
        assertTrue(machineHooks.isEmpty(), "an unchanged whitelist must not revoke anything")
        assertTrue(generationHooks.isEmpty())

        assertTrue(Whitelist.setEnabled(wl, "a", false))
        access.current()
        assertEquals(listOf(setOf("a")), machineHooks)
        assertTrue(generationHooks.isEmpty(), "machine revocation must not fire generation hooks")

        access.revokeMachines(setOf("b"))
        assertEquals(listOf(setOf("a"), setOf("b")), machineHooks)
        assertTrue(generationHooks.isEmpty())

        access.revokeMachines(emptySet())
        assertEquals(2, machineHooks.size, "an empty machine revocation must be a no-op")
    }

    @Test fun initiallyDisabledOrAbsentEntriesNeverSpuriouslyRevoke() {
        val wl = whitelistDir()
        addMachine(wl, "a", "100.64.1.13", DaemonRole.RULE)
        addMachine(wl, "b", "100.64.1.14", DaemonRole.RULE, enabled = false)
        val access = AccessControl(accessFile(), wl)
        val revoked = mutableListOf<Set<String>>()
        access.onMachinesRevoked { revoked += it }

        access.current()
        assertTrue(revoked.isEmpty())

        // b was already disabled at start, so deleting it is not a transition out of the active set
        assertTrue(Whitelist.remove(wl, "b"))
        access.current()
        assertTrue(revoked.isEmpty(), "deleting an already-disabled entry must not revoke: $revoked")

        assertTrue(Whitelist.remove(wl, "a"))
        access.current()
        assertEquals(listOf(setOf("a")), revoked)
    }

    @Test fun disablingMachineDropsItsMcpSessionAndTickets() = testApplication {
        val wl = whitelistDir()
        addMachine(wl, "laptop", "100.64.1.15", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)
        val devices = listOf(Device("dev1", "device"))
        val leases = LeaseManager({ devices }, null)
        val env = AppEnv({ devices }, leases, access = access)
        application {
            corralModule(env)
            installMcp(env)
            // The test client's source is loopback (never whitelisted), so bind the MCP calls to
            // the whitelisted machine after the gate resolves the qualifying rule bearer.
            intercept(ApplicationCallPipeline.Plugins) {
                val principal = call.attributes.getOrNull(PrincipalKey)
                if (principal != null && call.request.path() == "/mcp") {
                    call.attributes.put(PrincipalKey, principal.copy(machine = "laptop"))
                }
            }
        }
        suspend fun mcp(body: String, sid: String? = null) = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $rule")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            sid?.let { header("mcp-session-id", it) }
            setBody(body)
        }
        val init = mcp(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"laptop-agent","version":"1"}}}""")
        assertEquals(HttpStatusCode.OK, init.status)
        val sid = init.headers["mcp-session-id"]!!
        val claim = CoroutineScope(coroutineContext).launch {
            mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"claim","arguments":{"selector":{"serial":"dev1"},"waitSeconds":60}}}""", sid)
        }
        withTimeout(5_000) { while (leases.queueSnapshot().isEmpty()) delay(10) }
        assertTrue(leases.queueSnapshot().single().owner.startsWith("mcp:laptop-agent:"))

        assertTrue(Whitelist.setEnabled(wl, "laptop", false))
        // the next request reloads whitelist.d; the original rule bearer still authenticates
        assertEquals(HttpStatusCode.OK, client.get("/api/devices") {
            header(HttpHeaders.Authorization, "Bearer $rule")
        }.status)

        var last: HttpStatusCode? = null
        withTimeout(5_000) {
            while (true) {
                last = mcp("""{"jsonrpc":"2.0","id":3,"method":"tools/list"}""", sid).status
                if (last != HttpStatusCode.OK) break
                delay(25)
            }
        }
        assertTrue(last == HttpStatusCode.NotFound || last == HttpStatusCode.BadRequest,
            "disabling a machine must drop its MCP session; last status was $last")
        withTimeout(5_000) { while (leases.queueSnapshot().isNotEmpty()) delay(10) }
        claim.cancelAndJoin()
    }

    // ---- enrollment gate exception and rule-only classification -----------------------------

    private val machineAdminEnrollmentShapes = listOf(
        "GET" to "/api/enroll/requests",
        "POST" to "/api/enroll/requests/abc123/approve",
        "POST" to "/api/enroll/requests/abc123/reject",
        "POST" to "/api/enroll/requests//approve",
    )

    private val unclassifiedEnrollmentShapes = listOf(
        "GET" to "/api/enroll",
        "GET" to "/api/enroll/",
        "POST" to "/api/enroll",
        "GET" to "/api/enroll/requests/",
        "POST" to "/api/enroll/requests/",
        "POST" to "/api/enroll/requests/abc123",
        "PUT" to "/api/enroll/requests",
        "DELETE" to "/api/enroll/requests",
        "PUT" to "/api/enroll/requests/abc123",
        "DELETE" to "/api/enroll/requests/abc123",
        "PATCH" to "/api/enroll/requests/abc123",
        "GET" to "/api/enroll/requests/abc123/",
        "GET" to "/api/enroll/requests/abc123/extra",
        "GET" to "/api/enroll/requests/abc123/approve",
        "GET" to "/api/enroll/requests/abc123/reject",
        "POST" to "/api/enroll/requests/abc123/other",
        "POST" to "/api/enroll/requests/abc123/approve/",
        "POST" to "/api/enroll/requests/abc123/reject/extra",
        "POST" to "/api/enroll/requests/abc123/approve/deep",
        "DELETE" to "/api/enroll/requests/abc123/reject",
        "POST" to "/api/enroll/requestsXYZ",
        "GET" to "/api/enroll/requestsXYZ/abc123",
    )

    @Test fun enrollmentDecideMatrixClassifiesOnlyExactShapes() {
        val wl = whitelistDir()
        addMachine(wl, "rule-src", "100.64.0.9", DaemonRole.RULE)
        val access = AccessControl(accessFile(), wl)

        val publicShapes = listOf(
            "POST" to "/api/enroll/requests",
            "GET" to "/api/enroll/requests/abc123",
            "GET" to "/api/enroll/requests/0123456789abcdef0123456789abcdef",
        )
        for ((m, p) in publicShapes) {
            assertEquals(AccessDecision.Allow, access.decide(m, p, null, null), "$m $p tokenless null source")
            assertEquals(AccessDecision.Allow, access.decide(m, p, null, "127.0.0.1"), "$m $p loopback")
            assertEquals(AccessDecision.Allow, access.decide(m, p, "garbage", "100.64.0.50"),
                "$m $p must bypass even a bad bearer")
            assertEquals(AccessDecision.Allow, access.decide(m, p, monitor, "100.64.0.50"), "$m $p monitor")
        }

        for ((m, p) in machineAdminEnrollmentShapes) {
            assertEquals(AccessDecision.Unauthorized, access.decide(m, p, null, null), "$m $p tokenless")
            assertEquals(AccessDecision.Unauthorized, access.decide(m, p, null, "100.64.0.50"), "$m $p unknown src")
            assertEquals(AccessDecision.Unauthorized, access.decide(m, p, "bad-bearer", "100.64.0.50"), "$m $p bad bearer")
            val mon = access.decide(m, p, monitor, null)
            assertTrue(mon is AccessDecision.Forbidden, "$m $p monitor bearer must be 403, got $mon")
            assertEquals(AccessDecision.Allow, access.decide(m, p, rule, null), "$m $p rule bearer")
            assertEquals(AccessDecision.Allow, access.decide(m, p, null, "100.64.0.9"), "$m $p rule machine src")
        }

        for ((m, p) in unclassifiedEnrollmentShapes) {
            assertEquals(AccessDecision.Unauthorized, access.decide(m, p, null, null), "$m $p tokenless")
            assertEquals(AccessDecision.Unauthorized, access.decide(m, p, null, "100.64.0.50"), "$m $p unknown src")
            for (bearer in listOf(monitor, rule)) {
                val d = access.decide(m, p, bearer, null)
                assertTrue(d is AccessDecision.Forbidden && "unknown route" in d.reason,
                    "$m $p bearer must be unknown-route 403, got $d")
            }
            val srcRule = access.decide(m, p, null, "100.64.0.9")
            assertTrue(srcRule is AccessDecision.Forbidden, "$m $p rule machine src must be 403, got $srcRule")
        }

        // decide() given raw strings containing query/fragment suffixes never treats them as public.
        for ((m, p) in listOf(
            "POST" to "/api/enroll/requests?x=1",
            "GET" to "/api/enroll/requests/abc123?x=1",
        )) {
            assertEquals(AccessDecision.Unauthorized, access.decide(m, p, null, null))
            assertTrue(access.decide(m, p, rule, null) is AccessDecision.Forbidden)
        }

        // Legacy-local gate stays inert; the route layer answers its own 409.
        val legacy = AccessControl(accessFile().resolveSibling("absent"), wl)
        assertFalse(legacy.tokenMode)
        assertEquals(AccessDecision.Allow, legacy.decide("GET", "/api/enroll/requests", null, null))
    }

    private suspend fun HttpClient.enrollMatrixStatus(
        method: String,
        path: String,
        bearer: String? = null,
        body: String? = null,
    ): Pair<HttpStatusCode, String> {
        val r = request(path) {
            this.method = HttpMethod.parse(method)
            bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            if (method == "POST" || method == "PUT" || method == "PATCH") {
                contentType(ContentType.Application.Json)
                setBody(body ?: if (path.endsWith("/approve")) "{}" else """{"name":"matrix-desk","hostname":"matrix.lan"}""")
            }
        }
        return r.status to r.bodyAsText()
    }

    @Test fun enrollmentHttpGateBypassesOnlyTwoPublicShapesAndDeniesByDefault() = testApplication {
        val wl = whitelistDir()
        addMachine(wl, "mon-machine", "100.64.0.220", DaemonRole.MONITOR)
        addMachine(wl, "rule-machine", "100.64.0.221", DaemonRole.RULE)
        var source: String? = "100.64.0.210"
        val access = AccessControl(accessFile(), wl, sourceAddressOf = { source })
        val devices = listOf(Device("dev1", "device"))
        corral(AppEnv({ devices }, LeaseManager({ devices }, null), access = access, whitelistDir = wl))

        // Two public shapes pass the gate with no bearer, no whitelisted source and even a garbage bearer.
        val (createStatus, createBody) = client.enrollMatrixStatus("POST", "/api/enroll/requests")
        assertEquals(HttpStatusCode.Created, createStatus, createBody)
        val id = Json.parseToJsonElement(createBody).jsonObject.getValue("requestId").jsonPrimitive.content

        source = null
        assertEquals(HttpStatusCode.OK,
            client.enrollMatrixStatus("GET", "/api/enroll/requests/$id").first)
        source = "127.0.0.1"
        assertEquals(HttpStatusCode.OK,
            client.enrollMatrixStatus("GET", "/api/enroll/requests/$id").first)
        assertEquals(HttpStatusCode.OK,
            client.enrollMatrixStatus("GET", "/api/enroll/requests/$id", bearer = "garbage").first)
        source = "100.64.0.211"
        assertEquals(HttpStatusCode.Created,
            client.enrollMatrixStatus("POST", "/api/enroll/requests", bearer = "garbage",
                body = """{"name":"matrix-desk-2","hostname":"matrix2.lan"}""").first)

        // MACHINE_ADMIN shapes: tokenless 401, monitor bearer/source 403, rule bearer/source allowed.
        source = "100.64.0.210"
        val adminHttp = listOf(
            "GET" to "/api/enroll/requests",
            "POST" to "/api/enroll/requests/$id/approve",
            "POST" to "/api/enroll/requests/$id/reject",
        )
        // Check refusals before rule approval, because approval whitelists source 100.64.0.210 itself.
        for ((m, p) in adminHttp) {
            assertEquals(HttpStatusCode.Unauthorized, client.enrollMatrixStatus(m, p).first, "$m $p tokenless")
            assertEquals(HttpStatusCode.Forbidden,
                client.enrollMatrixStatus(m, p, bearer = monitor).first, "$m $p monitor bearer")
        }
        source = "100.64.0.220"
        for ((m, p) in adminHttp) {
            assertEquals(HttpStatusCode.Forbidden, client.enrollMatrixStatus(m, p).first, "$m $p monitor machine")
        }
        source = "100.64.0.210"
        for ((m, p) in adminHttp) {
            assertAllowed(client.enrollMatrixStatus(m, p, bearer = rule).first, "$m $p rule bearer")
        }
        source = "100.64.0.221"
        assertEquals(HttpStatusCode.OK, client.enrollMatrixStatus("GET", "/api/enroll/requests").first)

        // Every other enrollment-shaped path/method: 401 tokenless, 403 with rule or monitor bearer.
        for ((m, p) in unclassifiedEnrollmentShapes) {
            source = "100.64.0.212"
            val (noAuth, body401) = client.enrollMatrixStatus(m, p)
            assertEquals(HttpStatusCode.Unauthorized, noAuth, "$m $p tokenless -> $body401")
            assertEquals(MISSING_TOKEN_BODY, body401)
            source = "127.0.0.1"
            assertEquals(HttpStatusCode.Unauthorized, client.enrollMatrixStatus(m, p).first, "$m $p loopback")
            source = "100.64.0.212"
            val (ruleStatus, ruleBody) = client.enrollMatrixStatus(m, p, bearer = rule)
            assertEquals(HttpStatusCode.Forbidden, ruleStatus, "$m $p rule bearer -> $ruleBody")
            assertEquals(HttpStatusCode.Forbidden,
                client.enrollMatrixStatus(m, p, bearer = monitor).first, "$m $p monitor bearer")
            source = "100.64.0.221"
            assertEquals(HttpStatusCode.Forbidden, client.enrollMatrixStatus(m, p).first,
                "$m $p rule machine source must be 403")
        }
    }
}
