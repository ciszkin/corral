package dev.corral.ui

import dev.corral.Device
import dev.corral.DeviceStatus
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.corralJson
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.ConfigSetting
import dev.corral.ui.data.MachineInfo
import io.ktor.client.plugins.ClientRequestException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import kotlinx.coroutines.flow.first
import kotlinx.serialization.decodeFromString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val DENIAL_BODY =
    "corral: strict screenshots: denied-body is not leased by ui-owner — if ui-owner is an observer, " +
        "add it to CORRAL_SCREENSHOT_OBSERVERS; if it is a usable device, corral claim denied-body first, " +
        "or set CORRAL_SCREENSHOTS=open"

class CorralClientTest {
    private val freed = mutableListOf<Pair<String, String>>()
    private val started = mutableListOf<String>()
    private val stopped = mutableListOf<Pair<String, String>>()
    private val machineAdds = mutableListOf<String>()
    private val machineUpdates = mutableListOf<Pair<String, String>>()
    private val machineRemoves = mutableListOf<String>()
    private var whoamiBody = """{"role":"rule","capabilities":{"pool:read":true}}"""
    private var whoamiStatus = HttpStatusCode.OK
    private var lastAuthorization: String? = null
    private var lastWsAuthorization: String? = null

    private fun ApplicationTestBuilder.cannedServer() {
        application {
            install(ServerWebSockets)
            install(ServerContentNegotiation) { json(corralJson) }
            routing {
                get("/api/whoami") {
                    lastAuthorization = call.request.headers[HttpHeaders.Authorization]
                    call.respondText(whoamiBody, ContentType.Application.Json, whoamiStatus)
                }
                get("/api/status") { call.respond(StatusResponse(listOf(DeviceStatus("dev1", null)), "/fake/adb")) }
                get("/api/devices") {
                    call.respondText(
                        """[{"serial":"dev1","state":"device","transport":"usb","model":"Pixel 6","osVersion":"13","avd":null}]""",
                        ContentType.Application.Json)
                }
                get("/api/queue") { call.respond(listOf(QueueEntry(1, "w", "[any]", 0, 600))) }
                get("/api/devices/{serial}/screenshot") {
                    when (call.parameters["serial"]) {
                        "denied" -> { call.respond(HttpStatusCode.Forbidden); return@get }
                        "denied-body" -> {
                            call.respondText(
                                DENIAL_BODY, status = HttpStatusCode.Forbidden)
                            return@get
                        }
                        "denied-blank" -> { call.respondText("  ", status = HttpStatusCode.Forbidden); return@get }
                    }
                    assertEquals("dev1", call.parameters["serial"])
                    assertEquals("ui-owner", call.request.queryParameters["owner"])
                    call.respondBytes("png".encodeToByteArray(), ContentType.Image.PNG)
                }
                delete("/api/leases/{serial}") {
                    when (call.parameters["serial"]) {
                        "denied" -> { call.respond(HttpStatusCode.Conflict); return@delete }
                        "unauthorized" -> { call.respond(HttpStatusCode.Unauthorized); return@delete }
                        "forbidden" -> {
                            call.respondText("corral: local only", status = HttpStatusCode.Forbidden)
                            return@delete
                        }
                    }
                    freed += call.parameters["serial"]!! to call.receiveText()
                    call.respond(HttpStatusCode.OK)
                }
                get("/api/config") {
                    call.respondText(
                        """{"settings":[{"key":"CORRAL_PORT","value":"8798","default":"8798","restartRequired":true}],""" +
                        """"rules":{"readonly":["devices"],"valueflags":["-s"],"shell_skip":[],"init_floor":[]},""" +
                        """"rulesPath":"/fake/rules","envPath":"/fake/env"}""",
                        ContentType.Application.Json)
                }
                put("/api/config") {
                    val payload = call.receiveText()
                    when {
                        payload.contains("\"CORRAL_PORT\":\"80\"") ->
                            call.respondText("""{"errors":["CORRAL_PORT must be 1024 - 65535"]}""",
                                ContentType.Application.Json, HttpStatusCode.BadRequest)
                        payload.contains("\"CORRAL_PORT\":\"81\"") ->
                            call.respondText("corral: bad request", ContentType.Text.Plain, HttpStatusCode.BadRequest)
                        payload.contains("\"CORRAL_PORT\":\"82\"") ->
                            call.respondText("corral: local only", status = HttpStatusCode.Forbidden)
                        payload.contains("\"CORRAL_PORT\":\"83\"") ->
                            call.respondText("corral: authentication required", status = HttpStatusCode.Unauthorized)
                        payload.contains("\"CORRAL_PORT\":\"84\"") ->
                            call.respondText("corral: local only", status = HttpStatusCode.Forbidden)
                        payload.contains("\"CORRAL_PORT\":\"85\"") ->
                            call.respondText("corral: not found", status = HttpStatusCode.NotFound)
                        else ->
                            call.respondText("""{"restartRequired":true,"rulesLive":false,"warnings":["CORRAL_ADB not on PATH"]}""",
                                ContentType.Application.Json)
                    }
                }
                get("/api/machines") {
                    call.respondText(
                        """[{"name":"lab","ip":"10.0.0.5","role":"monitor","enabled":true,""" +
                        """"created":"2026-12-29T10:00:00Z","hostname":"lab-pc","note":"desk"}]""",
                        ContentType.Application.Json)
                }
                post("/api/machines") {
                    val payload = call.receiveText()
                    machineAdds += payload
                    when {
                        payload.contains("\"ip\":\"bad\"") ->
                            call.respondText("""{"error":"invalid machine IP - use an IPv4 or IPv6 literal"}""",
                                ContentType.Application.Json, HttpStatusCode.BadRequest)
                        payload.contains("\"ip\":\"denied\"") ->
                            call.respondText("corral: machine management is rule-only",
                                ContentType.Text.Plain, HttpStatusCode.Forbidden)
                        payload.contains("\"ip\":\"unauthorized\"") ->
                            call.respondText("corral: authentication required",
                                ContentType.Text.Plain, HttpStatusCode.Unauthorized)
                        else ->
                            call.respondText(
                                """{"name":"lab","ip":"10.0.0.5","role":"monitor","enabled":true,""" +
                                """"created":"2026-12-29T10:00:00Z","hostname":"","note":"desk"}""",
                                ContentType.Application.Json, HttpStatusCode.Created)
                    }
                }
                post("/api/machines/{name}") {
                    machineUpdates += call.parameters["name"]!! to call.receiveText()
                    call.respondText(
                        """{"name":"lab","ip":"10.0.0.5","role":"rule","enabled":false,""" +
                        """"created":"2026-12-29T10:00:00Z","hostname":"","note":"desk"}""",
                        ContentType.Application.Json)
                }
                delete("/api/machines/{name}") {
                    machineRemoves += call.parameters["name"]!!
                    call.respondText("""{"removed":true}""", ContentType.Application.Json)
                }
                get("/api/emulators") {
                    call.respondText(
                        """[{"avd":"Pixel6AVD","runningSerials":["emulator-5554"]},""" +
                        """{"avd":"BrokenAVD","runningSerials":[],"error":"emulator: ERROR: boom"}]""",
                        ContentType.Application.Json)
                }
                post("/api/emulators/{avd}/start") {
                    when (call.parameters["avd"]) {
                        "UnauthorizedAVD" -> { call.respond(HttpStatusCode.Unauthorized); return@post }
                        "ForbiddenAVD" -> {
                            call.respondText("corral: emulator control is local only", status = HttpStatusCode.Forbidden)
                            return@post
                        }
                    }
                    started += call.parameters["avd"]!!
                    call.respondText("""{"started":true,"alreadyRunning":false}""", ContentType.Application.Json)
                }
                post("/api/emulators/{avd}/stop") {
                    when (call.parameters["avd"]) {
                        "UnauthorizedAVD" -> { call.respond(HttpStatusCode.Unauthorized); return@post }
                        "ForbiddenAVD" -> {
                            call.respondText("corral: emulator control is local only", status = HttpStatusCode.Forbidden)
                            return@post
                        }
                    }
                    stopped += call.parameters["avd"]!! to call.receiveText()
                    call.respondText("""{"stopped":["emulator-5554"]}""", ContentType.Application.Json)
                }
                get("/api/doctor") {
                    call.respondText(
                        """{"adb":"/fake/adb","layers":[{"layer":"daemon","status":"ok","detail":"serving 1 device(s)"},""" +
                        """{"layer":"sdk-shim","status":"warn","detail":"shim missing"}]}""",
                        ContentType.Application.Json)
                }
                webSocket("/ws/events") {
                    lastWsAuthorization = call.request.headers[HttpHeaders.Authorization]
                    send(Frame.Text("""{"type":"hello","resources":["devices","queue"],"seq":0}"""))
                }
            }
        }
    }

    private fun ApplicationTestBuilder.client(token: String? = null): CorralClient {
        cannedServer()
        val http = createClient { corralClientConfig(token) }
        return CorralClient("", "ui-owner", http)
    }

    @Test fun statusParsesResponse() = testApplication {
        val s = client().status()
        assertEquals("/fake/adb", s.adb)
        assertEquals("dev1", s.devices.single().serial)
    }

    @Test fun queueParsesEntries() = testApplication {
        assertEquals(listOf(QueueEntry(1, "w", "[any]", 0, 600)), client().queue())
    }

    @Test fun devicesParsesInventory() = testApplication {
        assertEquals(
            Device("dev1", "device", "usb", "Pixel 6", "13", null),
            client().devices().single(),
        )
    }

    @Test fun screenshotSendsOwnerAndReturnsBytes() = testApplication {
        assertEquals("png", client().screenshot("dev1").decodeToString())
    }

    @Test fun forceFreeSendsDeleteWithForceBody() = testApplication {
        client().forceFree("dev1")
        assertEquals(listOf("dev1" to """{"owner":"ui-owner","force":true}"""), freed)
    }

    @Test fun emulatorsParseRows() = testApplication {
        assertEquals(
            listOf(
                AvdStatus("Pixel6AVD", listOf("emulator-5554")),
                AvdStatus("BrokenAVD", emptyList(), "emulator: ERROR: boom"),
            ),
            client().emulators(),
        )
    }

    @Test fun avdStatusLastErrorIgnoresAbsentAndBlank() {
        assertNull(AvdStatus("A", emptyList()).lastError)
        assertNull(AvdStatus("A", emptyList(), "  ").lastError)
        assertEquals("boom", AvdStatus("A", emptyList(), "boom").lastError)
    }

    @Test fun emulatorStartAndStopHitTheRoutes() = testApplication {
        client().apply {
            emulatorStart("Pixel6AVD")
            emulatorStop("Pixel6AVD", force = true)
        }
        assertEquals(listOf("Pixel6AVD"), started)
        assertEquals(listOf("Pixel6AVD" to """{"force":true}"""), stopped)
    }

    @Test fun eventsFirstFrameIsHello() = testApplication {
        assertTrue(client().events().first().contains("\"hello\""))
    }

    @Test fun ruleWhoamiMapsToTheFullHostCapabilities() = testApplication {
        whoamiBody = """{"role":"rule","capabilities":{"pool:read":true,"mcp:use":true}}"""
        val c = client()
        c.refreshCapabilities()
        assertEquals(Capabilities(canForceFree = true, canSaveConfig = true, canControlEmulators = true,
            canInstallUpdate = true, daemonHost = true, canManageMachines = true), c.capabilities())
        assertTrue(c.capabilities().canManageMachines)
    }

    @Test fun monitorWhoamiMapsToFailClosedCapabilities() = testApplication {
        whoamiBody = """{"role":"monitor","capabilities":{"pool:read":true,"lease:write":false}}"""
        val c = client()
        c.refreshCapabilities()
        assertEquals(Capabilities(canForceFree = false, canSaveConfig = false, canControlEmulators = false,
            canInstallUpdate = false, daemonHost = false, canManageMachines = false), c.capabilities())
        assertFalse(c.capabilities().canManageMachines)
    }

    @Test fun whoamiFailureIsTheSameFailClosedDefault() = testApplication {
        whoamiStatus = HttpStatusCode.Unauthorized
        val c = client()
        c.refreshCapabilities()
        assertEquals(Capabilities(canForceFree = false, canSaveConfig = false, canControlEmulators = false,
            canInstallUpdate = false, daemonHost = null, canManageMachines = false), c.capabilities())
        assertFalse(c.capabilities().canManageMachines)
    }

    @Test fun machinesParseResponse() = testApplication {
        assertEquals(
            listOf(MachineInfo("lab", "10.0.0.5", "monitor", enabled = true,
                created = "2026-12-29T10:00:00Z", hostname = "lab-pc", note = "desk")),
            client().machines(),
        )
    }

    @Test fun addMachinePostsJsonAndParsesCreated() = testApplication {
        val result = client().addMachine("lab", "10.0.0.5", "monitor", "desk")
        assertTrue(result.isSuccess)
        assertEquals("lab", result.getOrThrow().name)
        val body = machineAdds.single()
        assertTrue(body.contains("\"name\":\"lab\""), body)
        assertTrue(body.contains("\"ip\":\"10.0.0.5\""), body)
        assertTrue(body.contains("\"role\":\"monitor\""), body)
        assertTrue(body.contains("\"note\":\"desk\""), body)
    }

    @Test fun addMachine400BecomesResultFailureWithDaemonMessage() = testApplication {
        val result = client().addMachine("lab", "bad", "monitor", "")
        val e = result.exceptionOrNull()
        assertTrue(e is MachineApiException, "expected MachineApiException, got $e")
        assertEquals("invalid machine IP - use an IPv4 or IPv6 literal", e?.message)
    }

    @Test fun addMachine403BecomesADaemonRefusal() = testApplication {
        val e = assertFailsWith<DaemonRefusedException> {
            client().addMachine("lab", "denied", "monitor", "")
        }
        assertEquals(403, e.status)
        assertEquals("corral: machine management is rule-only", e.reason)
    }

    @Test fun addMachine401BecomesADaemonRefusal() = testApplication {
        val e = assertFailsWith<DaemonRefusedException> {
            client().addMachine("lab", "unauthorized", "monitor", "")
        }
        assertEquals(401, e.status)
    }

    @Test fun setMachinePostsOnlySetFieldsAndRemoveDeletes() = testApplication {
        val c = client()
        val updated = c.setMachine("lab", enabled = false, role = "rule").getOrThrow()
        assertEquals(false, updated.enabled)
        assertEquals("rule", updated.role)
        val (name, body) = machineUpdates.single()
        assertEquals("lab", name)
        assertTrue(body.contains("\"enabled\":false"), body)
        assertTrue(body.contains("\"role\":\"rule\""), body)
        assertFalse(body.contains("\"ip\""), body)

        assertTrue(c.removeMachine("lab").isSuccess)
        assertEquals(listOf("lab"), machineRemoves)
    }

    @Test fun everyRequestCarriesTheBearerWhenATokenIsConfigured() = testApplication {
        val c = client(token = "rule-token")
        c.refreshCapabilities()
        assertEquals("Bearer rule-token", lastAuthorization)
    }

    @Test fun noTokenMeansNoAuthorizationHeader() = testApplication {
        val c = client(token = null)
        c.refreshCapabilities()
        assertNull(lastAuthorization)
    }

    @Test fun theWebsocketUpgradeCarriesTheSameBearer() = testApplication {
        val c = client(token = "monitor-token")
        c.events().first()
        assertEquals("Bearer monitor-token", lastWsAuthorization)
    }

    @Test fun readAccessRuleTokenToleratesCommentsCrlfAndQuotes() {
        val dir = java.nio.file.Files.createTempDirectory("ui-access")
        val file = dir.resolve("access")
        java.nio.file.Files.writeString(file,
            "# operator note\r\nCORRAL_MONITOR_TOKEN = monitor-x \r\nCORRAL_RULE_TOKEN= \"rule-x\"\r\n")
        assertEquals("rule-x", readAccessRuleToken(file))
        assertNull(readAccessRuleToken(dir.resolve("absent")))
        java.nio.file.Files.writeString(file, "CORRAL_MONITOR_TOKEN=monitor-x\n")
        assertNull(readAccessRuleToken(file))
    }

    @Test fun configParsesResponse() = testApplication {
        val c = client().config()
        assertEquals(ConfigSetting("CORRAL_PORT", "8798", "8798", true), c.settings.single())
        assertEquals(ConfigRules(listOf("devices"), listOf("-s")), c.rules)
        assertEquals("/fake/rules", c.rulesPath)
        assertEquals("/fake/env", c.envPath)
    }

    /**
     * D9's compatibility half — the console mirror is additive and defaulted, so a console built
     * before `demo` reads a new daemon (and a new console reads an old one) without a crash and
     * without inventing a DEMO label for a real pool. This is the same pattern `updateRepo` uses.
     */
    @Test fun configDecodesTheDemoFlagFromANewDaemonAndDefaultsItForAnOldOne() {
        val rules = """"rules":{"readonly":[],"valueflags":[]}"""
        val old = corralJson.decodeFromString<dev.corral.ui.data.ConfigResponse>(
            """{"settings":[],$rules,"rulesPath":"/r","envPath":"/e"}""")
        assertFalse(old.demo, "a daemon that predates the field is serving a real pool")
        val demo = corralJson.decodeFromString<dev.corral.ui.data.ConfigResponse>(
            """{"settings":[],$rules,"rulesPath":"/r","envPath":"/e","demo":true}""")
        assertTrue(demo.demo)
    }

    @Test fun putConfigSuccessCarriesWarnings() = testApplication {        val res = client().putConfig(mapOf("CORRAL_ADB" to "adb"), null)
        assertEquals(listOf("CORRAL_ADB not on PATH"), res.getOrThrow().warnings)
    }

    @Test fun putConfigBadRequestBecomesConfigApiException() = testApplication {
        val e = client().putConfig(mapOf("CORRAL_PORT" to "80"), null).exceptionOrNull()
        assertTrue(e is ConfigApiException)
        assertEquals(listOf("CORRAL_PORT must be 1024 - 65535"), (e as ConfigApiException).errors)
    }

    @Test fun putConfigNonJsonBadRequestStaysInResult() = testApplication {
        val e = client().putConfig(mapOf("CORRAL_PORT" to "81"), null).exceptionOrNull()
        assertTrue(e is ConfigApiException)
        assertTrue((e as ConfigApiException).errors.single().isNotEmpty())
    }

    @Test fun putConfigForbiddenBecomesADaemonRefusal() = testApplication {
        val e = assertFailsWith<DaemonRefusedException> { client().putConfig(mapOf("CORRAL_PORT" to "82"), null) }
        assertEquals(403, e.status)
        assertEquals("corral: local only", e.reason)
    }

    @Test fun putConfigUnauthorizedBecomesADaemonRefusal() = testApplication {
        val e = assertFailsWith<DaemonRefusedException> { client().putConfig(mapOf("CORRAL_PORT" to "83"), null) }
        assertEquals(401, e.status)
        assertEquals("corral: authentication required", e.reason)
    }

    @Test fun putConfigOther4xxStillRethrows() = testApplication {
        assertFailsWith<ClientRequestException> { client().putConfig(mapOf("CORRAL_PORT" to "85"), null) }
    }

    @Test fun forceFree403BecomesADaemonRefusal() = testApplication {
        val e = assertFailsWith<DaemonRefusedException> { client().forceFree("forbidden") }
        assertEquals(403, e.status)
        assertEquals("corral: local only", e.reason)
        assertTrue(freed.isEmpty(), "a refused free must not be recorded as freed")
    }

    @Test fun emulatorStartAndStop403BecomeDaemonRefusals() = testApplication {
        val c = client()
        val start = assertFailsWith<DaemonRefusedException> { c.emulatorStart("ForbiddenAVD") }
        assertEquals(403, start.status)
        val stop = assertFailsWith<DaemonRefusedException> { c.emulatorStop("UnauthorizedAVD", force = false) }
        assertEquals(401, stop.status)
        assertTrue(started.isEmpty() && stopped.isEmpty())
    }

    /**
     * The taxonomy line: a screenshot 403 is policy, never a role refusal. It keeps its own type and
     * the daemon's reason, so the pool banner can explain it without demoting the session.
     */
    @Test fun screenshot403StaysPolicyDenial() = testApplication {
        val c = client()
        assertFailsWith<ScreenshotDeniedException> { c.screenshot("denied") }
        val e = assertFailsWith<ScreenshotDeniedException> { c.screenshot("denied-body") }
        assertEquals(DENIAL_BODY, e.reason)
    }

    @Test fun doctorParsesLayers() = testApplication {
        val d = client().doctor()
        assertEquals("/fake/adb", d.adb)
        assertEquals(listOf("daemon", "sdk-shim"), d.layers.map { it.layer })
        assertEquals(listOf("ok", "warn"), d.layers.map { it.status })
    }

    @Test fun screenshotForbiddenSurfacesAsPolicyDenial() = testApplication {
        assertFailsWith<ScreenshotDeniedException> { client().screenshot("denied") }
    }

    @Test fun forbiddenCarriesTheDaemonReasonIntoTheException() = testApplication {
        val e = assertFailsWith<ScreenshotDeniedException> { client().screenshot("denied-body") }
        assertEquals(DENIAL_BODY, e.reason)
    }

    @Test fun forbiddenWithEmptyBodyDegradesToANullReason() = testApplication {
        assertNull(assertFailsWith<ScreenshotDeniedException> { client().screenshot("denied") }.reason)
    }

    @Test fun forbiddenWithBlankBodyDegradesToANullReason() = testApplication {
        assertNull(assertFailsWith<ScreenshotDeniedException> { client().screenshot("denied-blank") }.reason)
    }

    @Test fun forceFreeConflictThrows() = testApplication {
        assertFailsWith<ClientRequestException> { client().forceFree("denied") }
    }

    @Test fun bareBaseUrlGainsTheHttpScheme() {
        assertEquals("http://localhost:8798", "localhost:8798".httpBaseUrl())
    }

    @Test fun explicitSchemesPassThroughUntouched() {
        assertEquals("http://h:1", "http://h:1".httpBaseUrl())
        assertEquals("https://h:1", "https://h:1".httpBaseUrl())
    }

    @Test fun emptyBaseUrlStaysRelative() {   // the embedded-server seam used by these tests
        assertEquals("", "".httpBaseUrl())
    }
}
