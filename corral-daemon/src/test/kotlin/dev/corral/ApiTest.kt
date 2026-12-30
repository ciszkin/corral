package dev.corral

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ApiTest {
    private val testDevices = {
        listOf(Device("dev1", "device", model = "Pixel_6", osVersion = "13"),
               Device("dev2", "device", model = "SM-S918B", osVersion = "13"))
    }

    /** JSON string literal for a host path: Windows backslashes must be escaped before the API sees it. */
    private fun jsonStr(value: String): String = JsonPrimitive(value).toString()

    /** Both ends: a stale file left by an earlier run must not decide what a config test writes. */
    @BeforeTest @AfterTest fun cleanConfigFixtures() {
        Files.deleteIfExists(RulesFile.defaultPath())
        Files.deleteIfExists(DaemonConfig.defaultPath())
    }

    /** L1 hermeticity: the config files the suite writes stay in the sandbox, never the developer's ~/.config. */
    @Test fun configFilesStayInsideTheTestHomeSandbox() {
        val home = Path.of(System.getProperty("user.home")).toAbsolutePath()
        assertTrue(home.endsWith(Path.of("build", "test-home")),
            "tests must run with user.home at build/test-home, was $home")
        for (path in listOf(RulesFile.defaultPath(), DaemonConfig.defaultPath()))
            assertTrue(path.toAbsolutePath().startsWith(home), "$path escapes the test-home sandbox $home")
    }

    private fun ApplicationTestBuilder.corral(
        leases: LeaseManager = LeaseManager(testDevices, db = null),
        adbPath: String? = null,
    ) = application { corralModule(AppEnv(testDevices, leases, adbPath)) }

    private fun ApplicationTestBuilder.corralWithEvents(events: Events, leases: LeaseManager) =
        application { corralModule(AppEnv(testDevices, leases, events = events)) }

    private fun withApi(block: suspend CoroutineScope.(HttpClient) -> Unit) =
        testApplication { corral(); CoroutineScope(coroutineContext).block(client) }

    private fun withApi(leases: LeaseManager, block: suspend CoroutineScope.(HttpClient) -> Unit) =
        testApplication { corral(leases); CoroutineScope(coroutineContext).block(client) }

    private fun withApi(devices: List<Device>, block: suspend CoroutineScope.(HttpClient) -> Unit) =
        testApplication {
            application { corralModule(AppEnv({ devices }, LeaseManager({ devices }, db = null))) }
            CoroutineScope(coroutineContext).block(client)
        }

    private fun fakeScreenshotter(devices: List<Device>, fail: Boolean = false): Screenshotter {
        val dir = createTempDirectory("shot")
        val fakeAdb = if (fail) TestBinaries.failingAdb(dir, stderr = "boom", exit = 3)
                      else TestBinaries.screenAdb(dir)
        return Screenshotter({ devices }, fakeAdb.toString())
    }

    private fun withScreenshotApi(
        devices: List<Device> = testDevices(),
        policy: ScreenshotPolicy = ScreenshotPolicy("strict"),
        failAdb: Boolean = false,
        block: suspend CoroutineScope.(HttpClient) -> Unit,
    ) = testApplication {
        val leases = LeaseManager({ devices }, db = null)
        application {
            corralModule(AppEnv({ devices }, leases, screenshotter = fakeScreenshotter(devices, failAdb), policy = policy))
        }
        CoroutineScope(coroutineContext).block(client)
    }

    private fun withConfigApi(config: DaemonConfig, block: suspend CoroutineScope.(HttpClient) -> Unit) =
        testApplication {
            application {
                corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), config = config))
            }
            CoroutineScope(coroutineContext).block(client)
        }

    private class RecordingLauncher : EmulatorLauncher {
        val stopped = mutableListOf<String>()
        var running = false
        override fun start(bin: String, avd: String, log: Path) {}
        override fun isRunning(avd: String): Boolean = running
        override fun stop(avd: String): String? { stopped += avd; return "unit ${systemdUnitName(avd)}" }
        override fun lastExit(avd: String): Int? = null
    }

    private fun exitLauncher(exit: Int) = object : EmulatorLauncher {
        override fun start(bin: String, avd: String, log: Path) {}
        override fun isRunning(avd: String): Boolean = false
        override fun stop(avd: String): String? = null
        override fun lastExit(avd: String): Int? = exit
    }

    private fun withEmulatorApi(
        devices: List<Device>,
        adbLog: Path? = null,
        binary: Boolean = true,
        avds: String = "Pixel6AVD\nSmallAVD\n",
        listExit: Int = 0,
        avd: TestBinaries.AvdBehavior = TestBinaries.AvdBehavior.STAY_ALIVE,
        launcher: EmulatorLauncher = DefaultLauncher(),
        now: () -> Long = { System.currentTimeMillis() },
        block: suspend CoroutineScope.(HttpClient) -> Unit,
    ) = testApplication {
        val dir = createTempDirectory("emu")
        val emu = if (binary) TestBinaries.emulator(dir, listAvds = avds, listExit = listExit, avd = avd) else null
        val adb = if (adbLog != null) TestBinaries.loggingAdb(dir, adbLog) else TestBinaries.noop(dir)
        val emulators = Emulators(adb.toString(), { emu?.toString() }, launcher, now)
        try {
            val pool = { emulators.liveDevices(devices) }
            application {
                corralModule(AppEnv(pool, LeaseManager(pool, db = null), emulators = emulators))
            }
            CoroutineScope(coroutineContext).block(client)
        } finally {
            emulators.shutdown()
        }
    }

    @Test fun configReportsEffectiveValuesDefaultsAndPaths() {
        val rules = GateRules(setOf("-s"), setOf("-p"), setOf("bash", "sh"), setOf("systemd"))
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(rules, rulesPath)

        val config = DaemonConfig(
            fileValues = mapOf("CORRAL_PORT" to "9000"),
            inherited = mapOf("CORRAL_SCREENSHOTS" to "open"))

        withConfigApi(config) { c ->
            val r = c.get("/api/config")
            assertEquals(HttpStatusCode.OK, r.status)
            val body = Json.decodeFromString<ConfigResponse>(r.bodyAsText())

            val rawRules = Json.parseToJsonElement(r.bodyAsText()).jsonObject["rules"]!!.jsonObject
            for (key in listOf("readonly", "valueflags", "shell_skip", "init_floor"))
                assertTrue(key in rawRules, "wire key '$key' missing from rules")

            val port = body.settings.first { it.key == "CORRAL_PORT" }
            assertEquals("9000", port.value)
            assertEquals("8798", port.default)
            assertTrue(port.restartRequired)

            val shots = body.settings.first { it.key == "CORRAL_SCREENSHOTS" }
            assertEquals("open", shots.value)
            assertEquals("strict", shots.default)

            val adb = body.settings.first { it.key == "CORRAL_ADB" }
            assertEquals("adb", adb.value)
            assertEquals("adb", adb.default)

            assertEquals(listOf("-s"), body.rules.readonly)
            assertEquals(listOf("-p"), body.rules.valueflags)
            assertEquals(listOf("bash", "sh"), body.rules.shell_skip)
            assertEquals(listOf("systemd"), body.rules.init_floor)
            assertEquals(rulesPath.toString(), body.rulesPath)
            assertEquals(DaemonConfig.defaultPath().toString(), body.envPath)
        }
    }

    @Test fun configCarriesTheUpdateSourceAndEveryWritableKnob() {
        withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
            val body = Json.decodeFromString<ConfigResponse>(c.get("/api/config").bodyAsText())
            assertEquals(updateRepo(), body.updateRepo)
            assertEquals(DaemonConfig.KEYS.size, body.settings.size)
            assertEquals(DaemonConfig.KEYS.map { it.key }, body.settings.map { it.key })
            assertTrue(body.settings.none { it.key == "CORRAL_REPO" })
            // the row-86 listener knobs are default-off and visible to a rule client
            assertEquals("off", body.settings.first { it.key == "CORRAL_REMOTE_ENABLE" }.value)
            assertEquals("", body.settings.first { it.key == "CORRAL_UDS_PATH" }.value)
            assertEquals("127.0.0.1", body.settings.first { it.key == "CORRAL_BIND" }.value)
            assertEquals("", body.settings.first { it.key == "CORRAL_UDS_PATH" }.value)
        }
    }

    @Test fun updateRepoFallsBackToTheBuiltInDefaultOnlyWhenTheEnvIsBlankOrUnset() {
        assertEquals("ciszkin/corral", updateRepo { null })
        assertEquals("ciszkin/corral", updateRepo { "" })
        assertEquals("ciszkin/corral", updateRepo { "   " })
        assertEquals("acme/fork", updateRepo { "acme/fork" })
    }

    @Test fun configReportsTheEffectiveValueWhenTheFileValueIsUnusable() {
        val config = DaemonConfig(
            fileValues = mapOf("CORRAL_PORT" to "22"),
            inherited = mapOf("CORRAL_PORT" to "9000"))

        withConfigApi(config) { c ->
            val body = Json.decodeFromString<ConfigResponse>(c.get("/api/config").bodyAsText())
            assertEquals("9000", body.settings.first { it.key == "CORRAL_PORT" }.value)
        }
    }

    @Test fun configEmitsRuleKeysEvenWhenAListIsEmpty() {
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices"), emptySet()), rulesPath)

        withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
            val rawRules = Json.parseToJsonElement(c.get("/api/config").bodyAsText())
                .jsonObject["rules"]!!.jsonObject
            for (key in listOf("readonly", "valueflags", "shell_skip", "init_floor"))
                assertTrue(key in rawRules, "wire key '$key' missing from rules when its list is empty")
            assertEquals(0, rawRules["valueflags"]!!.jsonArray.size)
        }
    }

    @Test fun configUnwiredAnswers503() = withApi { c ->
        val r = c.get("/api/config")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status)
        assertTrue(r.bodyAsText().contains("config not wired"))
    }

    private suspend fun HttpClient.putConfig(json: String) =
        put("/api/config") { contentType(ContentType.Application.Json); setBody(json) }

    @Test fun putWithoutJsonContentTypeTeachesTheHeader() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.put("/api/config") { setBody("""{"settings":{}}""") }   // no content-type -> text/plain
        assertEquals(HttpStatusCode.UnsupportedMediaType, r.status)
        val errs = Json.decodeFromString<ConfigErrors>(r.bodyAsText())
        assertTrue(errs.errors.any { it.contains("application/json") }, "expected the content-type teaching, got ${errs.errors}")
    }

    @Test fun putWithMalformedJsonIsA400WithABody() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.put("/api/config") { contentType(ContentType.Application.Json); setBody("{not json") }
        assertEquals(HttpStatusCode.BadRequest, r.status)
        val errs = Json.decodeFromString<ConfigErrors>(r.bodyAsText())
        assertTrue(errs.errors.any { it.startsWith("malformed JSON body") }, "got ${errs.errors}")
    }

    /** `{"key":…,"value":…}` — the first Windows-smoke body; it used to be a silent 200 that wrote nothing. */
    @Test fun putRejectsKeyValueBodyShape() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"key":"CORRAL_SCREENSHOTS","value":"open"}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        val err = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.joinToString(" ")
        assertContains(err, "key")
        assertContains(err, "value")
        assertContains(err, """{"settings":{"CORRAL_SCREENSHOTS":"open"}}""")

        // the echoed keys are capped: first five, a "+N more" tail, then each key cut so one huge key can't balloon
        val eight = (1..8).joinToString(",") { "\"k$it\":1" }
        val many = Json.decodeFromString<ConfigErrors>(c.putConfig("""{$eight}""").bodyAsText()).errors.single()
        assertContains(many, "k1, k2, k3, k4, k5, +3 more")
        assertFalse(many.contains('\n'))

        val longKey = "Z".repeat(500)
        val huge = Json.decodeFromString<ConfigErrors>(c.putConfig("""{"$longKey":1}""").bodyAsText()).errors.single()
        assertContains(huge, "Z".repeat(40) + "...")
        assertFalse(huge.contains("Z".repeat(41)))
    }

    /** `{"CORRAL_SCREENSHOTS":"open"}` — the second Windows-smoke body; same silent 200. */
    @Test fun putRejectsFlatSettingBodyShape() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"CORRAL_SCREENSHOTS":"open"}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        val err = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.joinToString(" ")
        assertContains(err, "CORRAL_SCREENSHOTS")
        assertContains(err, """{"settings":{"CORRAL_SCREENSHOTS":"open"}}""")
    }

    @Test fun putCorrectShapeWritesTheSetting() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"open"}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(Json.decodeFromString<PutConfigResponse>(r.bodyAsText()).restartRequired)
        assertEquals("open", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_SCREENSHOTS"])
    }

    @Test fun putEmptyObjectIsANoop200() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        // deliberate: an empty no-op save must not become a 400 — the UI may PUT {} when nothing changed
        val r = c.putConfig("{}")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(Json.decodeFromString<PutConfigResponse>(r.bodyAsText()).warnings.isEmpty())
        assertFalse(Files.exists(DaemonConfig.defaultPath()))
    }

    @Test fun putKeepsLeniencyForAnUnknownKeyAlongsideSettings() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"open"},"someUnknownKey":1}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("open", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_SCREENSHOTS"])
    }

    /** Valid JSON that is not a top-level object: the JsonObject decode fails and must teach a 400, not a 500. */
    @Test fun putRejectsAValidJsonNonObjectBody() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        for (raw in listOf("[1,2,3]", "\"x\"", "42")) {
            val r = c.putConfig(raw)
            assertEquals(HttpStatusCode.BadRequest, r.status, "body $raw")
            val errs = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors
            assertTrue(errs.any { it.startsWith("malformed JSON body") }, "body $raw gave ${errs}")
            assertFalse(Files.exists(DaemonConfig.defaultPath()), "body $raw wrote the env file")
        }
    }

    @Test fun putWritesKnownSettingsAndRules() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"open"},"rules":{"readonly":["devices"],"valueflags":["-p"]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(Json.decodeFromString<PutConfigResponse>(r.bodyAsText()).restartRequired)
        val raw = Json.parseToJsonElement(r.bodyAsText()).jsonObject
        assertEquals(JsonPrimitive(true), raw["restartRequired"])
        assertTrue(raw["warnings"] is JsonArray, "warnings key missing from the PUT wire response")
        assertEquals("open", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_SCREENSHOTS"])
        val rules = RulesFile.load(RulesFile.defaultPath())
        assertEquals(setOf("devices"), rules.readonly)
        assertEquals(setOf("-p"), rules.valueFlags)
        assertEquals(DEFAULT_SHELL_SKIP, rules.shellSkip)
        assertEquals(DEFAULT_INIT_FLOOR, rules.initFloor)
    }

    @Test fun putInvalidPortIs400AndWritesNothing() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000", "KEEP" to "yes"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"settings":{"CORRAL_PORT":"99999"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        val errs = Json.decodeFromString<ConfigErrors>(r.bodyAsText())
        assertTrue(errs.errors.any { it.contains("CORRAL_PORT") }, "expected a CORRAL_PORT error, got ${errs.errors}")
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putRefusesCorralBindAsOwnerManagedAndWritesNothingAtomically() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val expected = "CORRAL_BIND is owner-managed: edit daemon.env and restart the daemon"
        listOf("0.0.0.0", "100.64.24.55", "127.0.0.1", "bogus").forEach { value ->
            val r = c.putConfig("""{"settings":{"CORRAL_BIND":"$value"}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status, "PUT CORRAL_BIND '$value' must be refused")
            val errs = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors
            assertEquals(listOf(expected), errs)
            assertTrue(errs.all { e -> e.all { it.code in 0x20..0x7E } }, "API errors must be ASCII: $errs")
        }
        assertFalse(Files.exists(envPath), "refused CORRAL_BIND PUT must write nothing")

        // Whole PUT is rejected atomically: another valid setting/rules in the same body is not written.
        val mixed = c.putConfig(
            """{"settings":{"CORRAL_SCREENSHOTS":"open","CORRAL_BIND":"100.64.24.55"},"rules":{"valueflags":["-p"]}}""")
        assertEquals(HttpStatusCode.BadRequest, mixed.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(mixed.bodyAsText()).errors.contains(expected))
        assertFalse(Files.exists(envPath), "no settings from a mixed refused PUT are written")
        assertFalse(Files.exists(RulesFile.defaultPath()), "no rules from a mixed refused PUT are written")

        // A valid single-setting PUT still succeeds, and a later mixed PUT leaves it untouched.
        val ok = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"open"}}""")
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals("open", EnvFile.read(envPath)["CORRAL_SCREENSHOTS"])
        val laterMixed = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"strict","CORRAL_BIND":"0.0.0.0"}}""")
        assertEquals(HttpStatusCode.BadRequest, laterMixed.status)
        assertEquals("open", EnvFile.read(envPath)["CORRAL_SCREENSHOTS"], "the whole later PUT was rejected")
        assertFalse(EnvFile.read(envPath).containsKey("CORRAL_BIND"))
    }

    @Test fun putRejectsBadScreenshotsMode() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val bad = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"sometimes"}}""")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(bad.bodyAsText()).errors.any { it.contains("CORRAL_SCREENSHOTS") })

        val ok = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"OPEN"}}""")
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals("open", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_SCREENSHOTS"])
    }

    @Test fun putRejectsAnUnknownSettingKeyAndWritesNothing() =
        withConfigApi(DaemonConfig(fileValues = mapOf("CORRAL_PORT" to "9000"), inherited = emptyMap())) { c ->
            val envPath = DaemonConfig.defaultPath()
            EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000", "KEEP" to "yes"))
            val before = Files.readString(envPath)

            val r = c.putConfig("""{"settings":{"CORRAL_SCREENSHOT_OBSERVER":"bob"}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status)
            val err = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.joinToString(" ")
            assertContains(err, "CORRAL_SCREENSHOT_OBSERVER")
            val accepted = DaemonConfig.KEYS.map { it.key }
                .filterNot { it in DaemonConfig.OWNER_MANAGED_KEYS }
            assertContains(err, accepted.joinToString(", "))
            assertContains(err, "CORRAL_PORT")
            assertFalse(err.contains("CORRAL_BIND"),
                "owner-managed CORRAL_BIND must not be listed as an accepted PUT key: $err")
            assertEquals(before, Files.readString(envPath))

            val after = Json.decodeFromString<ConfigResponse>(c.get("/api/config").bodyAsText())
            assertEquals("9000", after.settings.first { it.key == "CORRAL_PORT" }.value)
        }

    @Test fun putRefusesCorralRepoAsReadOnly() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_REPO":"acme/fork"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        val err = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.joinToString(" ")
        assertContains(err, "CORRAL_REPO")
        assertContains(err, "read-only")
        assertContains(err, "environment")
        assertFalse(err.contains("unknown setting"))
        assertFalse(Files.exists(DaemonConfig.defaultPath()))
    }

    @Test fun putRejectsABadEmulatorLauncherAndWritesNothing() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000", "KEEP" to "yes"))
        val before = Files.readString(envPath)

        val r = c.putConfig("""{"settings":{"CORRAL_EMULATOR_LAUNCHER":"auto"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        val errs = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors
        assertTrue(errs.any { it.contains("CORRAL_EMULATOR_LAUNCHER") && it.contains("systemd") }, errs.toString())
        assertEquals(before, Files.readString(envPath))
    }

    @Test fun putAcceptsEmulatorLauncherValuesAndBlank() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        for (v in listOf("systemd", "direct")) {
            val r = c.putConfig("""{"settings":{"CORRAL_EMULATOR_LAUNCHER":"$v"}}""")
            assertEquals(HttpStatusCode.OK, r.status)
            assertEquals(v, EnvFile.read(DaemonConfig.defaultPath())["CORRAL_EMULATOR_LAUNCHER"])
        }
        val blank = c.putConfig("""{"settings":{"CORRAL_EMULATOR_LAUNCHER":""}}""")
        assertEquals(HttpStatusCode.OK, blank.status)
        assertEquals("", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_EMULATOR_LAUNCHER"])
    }

    @Test fun putRejectsBlankPaths() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_ADB":"  "}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_ADB") })
    }

    @Test fun putRejectsRelativeDbPath() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"settings":{"CORRAL_DB":"relative/x.db"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_DB") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putRejectsUnwritableDbParent() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val file = Files.createTempFile("corral-db-parent", ".file")
        try {
            val r = c.putConfig("""{"settings":{"CORRAL_DB":${jsonStr("$file/child/db")}}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status)
            assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_DB") })
            assertEquals(envBefore, Files.readString(envPath))
            assertEquals(rulesBefore, Files.readString(rulesPath))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun putRejectsDbPathThatIsADirectory() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val dir = createTempDirectory("corral-db-dir")
        try {
            val r = c.putConfig("""{"settings":{"CORRAL_DB":${jsonStr(dir.toString())}}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status)
            assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_DB") })
            assertEquals(envBefore, Files.readString(envPath))
            assertEquals(rulesBefore, Files.readString(rulesPath))
        } finally {
            Files.deleteIfExists(dir)
        }
    }

    @Test fun putRejectsRelativeAdbPath() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"settings":{"CORRAL_ADB":"../x"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_ADB") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putRejectsMissingAdbExecutable() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"settings":{"CORRAL_ADB":"/nonexistent/adb"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_ADB") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putAcceptsValidAbsoluteDbAndAdb() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val db = createTempDirectory("corral-db").resolve("db/corral.db")
        val adb = TestBinaries.noop(createTempDirectory("corral-adb"))

        val r = c.putConfig(
            """{"settings":{"CORRAL_DB":${jsonStr(db.toString())},"CORRAL_ADB":${jsonStr(adb.toString())}}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        val env = EnvFile.read(DaemonConfig.defaultPath())
        assertEquals(db.toString(), env["CORRAL_DB"])
        assertEquals(adb.toString(), env["CORRAL_ADB"])
    }

    @Test fun putWarnsWhenBareAdbIsNotOnPath() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_ADB":"definitely-not-a-real-bin-xyz"}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(Json.decodeFromString<PutConfigResponse>(r.bodyAsText()).warnings.any {
            it.contains("definitely-not-a-real-bin-xyz") && it.contains("not on PATH")
        }, "a bare command not on PATH must warn")
    }

    @Test fun putRejectsPrivilegedPort() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000", "KEEP" to "yes"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"settings":{"CORRAL_PORT":"22"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_PORT") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putRejectsUnknownSettingsKeysAlongsideAKnownOne() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"UNKNOWN":"x","CORRAL_PORT":"9001"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        val err = Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.joinToString(" ")
        assertContains(err, "UNKNOWN")
        assertContains(err, "CORRAL_PORT")
        assertFalse(Files.exists(DaemonConfig.defaultPath()))
    }

    @Test fun putRulesOnlyLeavesEnvFileUntouched() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        val envBefore = Files.readString(envPath)

        val r = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":[]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(setOf("devices"), RulesFile.load(rulesPath).readonly)

        val rulesBefore = Files.readString(rulesPath)
        val s = c.putConfig("""{"settings":{"CORRAL_PORT":"9001"}}""")
        assertEquals(HttpStatusCode.OK, s.status)
        assertEquals(rulesBefore, Files.readString(rulesPath))
        assertEquals("9001", EnvFile.read(envPath)["CORRAL_PORT"])
    }

    @Test fun putRefusesNonHostOnlyReadonly() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("devices"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        for (bad in listOf("install", "exec-in")) {
            val r = c.putConfig("""{"rules":{"readonly":["devices","$bad"],"valueflags":[]}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status, "$bad must be refused")
            assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains(bad) },
                "error must name $bad")
            assertEquals(envBefore, Files.readString(envPath))
            assertEquals(rulesBefore, Files.readString(rulesPath))
        }

        val ok = c.putConfig("""{"rules":{"readonly":["devices","help"],"valueflags":[]}}""")
        assertEquals(HttpStatusCode.OK, ok.status)
    }

    @Test fun putRejectsIdentityListChange() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val shellSkip = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":[],"shell_skip":["python3"]}}""")
        assertEquals(HttpStatusCode.BadRequest, shellSkip.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(shellSkip.bodyAsText()).errors.any { it.contains("shell_skip") })

        val initFloor = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":[],"init_floor":["systemd"]}}""")
        assertEquals(HttpStatusCode.BadRequest, initFloor.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(initFloor.bodyAsText()).errors.any { it.contains("init_floor") })
    }

    @Test fun putRefusesIdentityRevertToDefaults() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices"), setOf("-P"), setOf("python3")), rulesPath)
        val before = Files.readString(rulesPath)

        val revert = c.putConfig("""{"rules":${
            Json.encodeToString(ConfigRules.serializer(), ConfigRules(
                readonly = listOf("devices"), valueflags = listOf("-P"),
                shell_skip = DEFAULT_SHELL_SKIP.toList()))
        }}""")
        assertEquals(HttpStatusCode.BadRequest, revert.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(revert.bodyAsText()).errors.any {
            it.contains("shell_skip") && it.contains("file-only")
        }, "a revert to the defaults must be refused as file-only, got ${revert.bodyAsText()}")
        assertEquals(before, Files.readString(rulesPath), "a refused revert must not touch the file")

        val echo = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":["-P"],"shell_skip":["python3"]}}""")
        assertEquals(HttpStatusCode.OK, echo.status)
        assertEquals(before, Files.readString(rulesPath), "an unchanged echo-back must not rewrite the file")
    }

    @Test fun putAcceptsUnchangedHandEditedReadonly() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices", "exec-in"), setOf("-P")), rulesPath)

        val r = c.putConfig("""{"rules":{"readonly":["devices","exec-in"],"valueflags":["-P"]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue("exec-in" in Files.readString(rulesPath), "an unchanged hand-edited readonly must survive")
    }

    @Test fun putAcceptsUnchangedHandEditedIdentity() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices"), setOf("-P"), setOf("python3")), rulesPath)

        val r = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":["-P"],"shell_skip":["python3"]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue("shell_skip=python3" in Files.readString(rulesPath), "the unchanged identity line must survive")
    }

    @Test fun putRulesEchoBackIsANoop() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        Files.writeString(rulesPath,
            "readonly=devices,exec-in\nvalueflags=-P\nshell_skip=python3,claude\ninit_floor=myinit\n# keep me\n")
        val before = Files.readString(rulesPath)

        val rules = Json.decodeFromString<ConfigResponse>(c.get("/api/config").bodyAsText()).rules
        val r = c.putConfig("""{"rules":${Json.encodeToString(ConfigRules.serializer(), rules)}}""")

        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(Json.decodeFromString<PutConfigResponse>(r.bodyAsText()).warnings.isEmpty())
        assertEquals(before, Files.readString(rulesPath), "an unchanged echo-back must not rewrite the file")
    }

    @Test fun putEmptyRulesListMeansNoChange() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices"), setOf("-P")), rulesPath)
        val before = Files.readString(rulesPath)

        val r = c.putConfig("""{"rules":{"readonly":[]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(setOf("devices"), RulesFile.load(rulesPath).readonly)
        assertEquals(before, Files.readString(rulesPath), "an empty list must not rewrite the file")
    }

    @Test fun putValueflagsRejectsThePin() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices"), setOf("-P")), rulesPath)
        val before = Files.readString(rulesPath)

        for (pin in listOf("-s", "-sdirect")) {
            val r = c.putConfig("""{"rules":{"valueflags":["$pin","-P"]}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status, "$pin must be refused")
            assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("-s is the pin") },
                "the error must name the pin, got ${r.bodyAsText()}")
        }
        assertEquals(before, Files.readString(rulesPath))

        val ok = c.putConfig("""{"rules":{"valueflags":["-P"]}}""")
        assertEquals(HttpStatusCode.OK, ok.status)
    }

    @Test fun putStillRefusesAReadonlyChange() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices"), setOf("-P")), rulesPath)

        val r = c.putConfig("""{"rules":{"readonly":["devices","exec-in"],"valueflags":["-P"]}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("exec-in") })
    }

    @Test fun putOmittedIdentityListsAreLeftUntouched() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        Files.writeString(rulesPath, "readonly=devices\nvalueflags=-P\nshell_skip=python3,claude\ninit_floor=myinit\n# keep me\n")

        val r = c.putConfig("""{"rules":{"readonly":["devices","help"],"valueflags":["-P"]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        val after = Files.readString(rulesPath)
        assertTrue("shell_skip=python3,claude" in after, "identity line must survive verbatim")
        assertTrue("init_floor=myinit" in after, "identity line must survive verbatim")
        assertTrue("# keep me" in after)
        val rules = RulesFile.load(rulesPath)
        assertEquals(setOf("devices", "help"), rules.readonly)
        assertEquals(setOf("-P"), rules.valueFlags)
        assertEquals(setOf("python3", "claude"), rules.shellSkip)
        assertEquals(setOf("myinit"), rules.initFloor)
    }

    @Test fun putRejectsRulesEntryWithComma() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"rules":{"readonly":["version,install"],"valueflags":[],"shell_skip":[],"init_floor":[]}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("readonly='version,install'") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putRejectsRulesEntryWithWhitespace() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"rules":{"readonly":["ver sion"],"valueflags":[],"shell_skip":[],"init_floor":[]}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("readonly='ver sion'") })
    }

    @Test fun putRejectsValueflagsWithoutDash() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":["shell"],"shell_skip":[],"init_floor":[]}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any {
            it.contains("valueflags") && it.contains("'shell'")
        })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putRulesOnlyReportsRulesLiveWithoutRestart() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":[],"shell_skip":[],"init_floor":[]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        val body = Json.decodeFromString<PutConfigResponse>(r.bodyAsText())
        assertTrue(body.rulesLive)
        assertFalse(body.restartRequired)
    }

    @Test fun putSettingsOnlyReportsRestartWithoutRulesLive() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"open"}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        val body = Json.decodeFromString<PutConfigResponse>(r.bodyAsText())
        assertTrue(body.restartRequired)
        assertFalse(body.rulesLive)
    }

    @Test fun putOnlyTheLiveToggleNeedsNoRestart() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val live = c.putConfig("""{"settings":{"CORRAL_UPDATE_CHECK":"off"}}""")
        assertEquals(HttpStatusCode.OK, live.status)
        assertFalse(Json.decodeFromString<PutConfigResponse>(live.bodyAsText()).restartRequired)
        assertEquals("off", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_UPDATE_CHECK"])

        // a restart-bound key still reports true; a mixed write is bound by the restart-bound key
        val shots = c.putConfig("""{"settings":{"CORRAL_SCREENSHOTS":"open"}}""")
        assertTrue(Json.decodeFromString<PutConfigResponse>(shots.bodyAsText()).restartRequired)
        val mixed = c.putConfig("""{"settings":{"CORRAL_UPDATE_CHECK":"on","CORRAL_SCREENSHOTS":"open"}}""")
        assertTrue(Json.decodeFromString<PutConfigResponse>(mixed.bodyAsText()).restartRequired)

        val env = EnvFile.read(DaemonConfig.defaultPath())
        assertEquals("on", env["CORRAL_UPDATE_CHECK"])
        assertEquals("open", env["CORRAL_SCREENSHOTS"])
    }

    @Test fun putRejectsABadUpdateCheckValue() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_UPDATE_CHECK":"maybe"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_UPDATE_CHECK") })
    }

    @Test fun updateUnwiredReportsDisabled() = withApi { c ->
        val info = Json.decodeFromString<UpdateInfo>(c.get("/api/update").bodyAsText())
        assertEquals(UpdateState.DISABLED, info.state)
        assertFalse(info.checksEnabled)
        assertFalse(info.updateAvailable)
    }

    @Test fun updateRouteServesTheCacheAndForceRefreshes() = testApplication {
        var calls = 0
        var body = """{"tag_name":"v2.0.0","html_url":"https://example/2.0.0"}"""
        val check = UpdateCheck(
            feed = { calls++; FeedResult.Body(body) },
            config = { DaemonConfig(fileValues = mapOf("CORRAL_UPDATE_CHECK" to "on"), inherited = emptyMap()) },
            version = "1.0.0")
        application { corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), updateCheck = check)) }
        val c = client

        val forced = Json.decodeFromString<UpdateInfo>(c.get("/api/update?force").bodyAsText())
        assertEquals(1, calls)
        assertEquals(UpdateState.UPDATE_AVAILABLE, forced.state)
        assertTrue(forced.updateAvailable)
        assertEquals("v2.0.0", forced.latestVersion)

        body = """{"tag_name":"v3.0.0","html_url":"https://example/3.0.0"}"""
        val cached = Json.decodeFromString<UpdateInfo>(c.get("/api/update").bodyAsText())
        assertEquals(1, calls, "the cached route must not hit the feed")
        assertEquals("v2.0.0", cached.latestVersion)

        val refreshed = Json.decodeFromString<UpdateInfo>(c.get("/api/update?force").bodyAsText())
        assertEquals(2, calls)
        assertEquals("v3.0.0", refreshed.latestVersion)
    }

    /** Defect 1 + P3 2 at the route: enabling the switch serves a fresh check, no ?force, no restart. */
    @Test fun enablingTheSwitchIsServedLiveWithoutForce() = testApplication {
        val file = createTempDirectory("update").resolve("daemon.env")
        EnvFile.write(file, mapOf("CORRAL_UPDATE_CHECK" to "off"))
        var calls = 0
        val check = UpdateCheck(
            feed = { calls++; FeedResult.Body("""{"tag_name":"v2.0.0","html_url":"https://example/2.0.0"}""") },
            config = { DaemonConfig(EnvFile.read(file), emptyMap()) },
            version = "1.0.0",
            dispatch = { it() })
        application { corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), updateCheck = check)) }

        // a check cycle while disabled caches DISABLED (and never calls the feed)
        val off = Json.decodeFromString<UpdateInfo>(client.get("/api/update?force").bodyAsText())
        assertEquals(UpdateState.DISABLED, off.state)
        assertEquals(0, calls)

        EnvFile.write(file, mapOf("CORRAL_UPDATE_CHECK" to "on"))
        val live = Json.decodeFromString<UpdateInfo>(client.get("/api/update").bodyAsText())
        assertEquals(UpdateState.UPDATE_AVAILABLE, live.state)   // the transition ran the check itself
        assertTrue(live.checksEnabled)
        assertEquals(1, calls)

        client.get("/api/update")
        assertEquals(1, calls)                                   // and it does not re-kick on every poll
    }

    @Test fun putObserversTrimmedAndDeduped() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_SCREENSHOT_OBSERVERS":" a , a, b "}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("a,b", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_SCREENSHOT_OBSERVERS"])
    }

    @Test fun putBlankObserversDisablesObservers() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_SCREENSHOT_OBSERVERS":""}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_SCREENSHOT_OBSERVERS"])
    }

    @Test fun putRejectsNewlineInjection() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val smuggled = c.putConfig("""{"settings":{"CORRAL_GRADLE_TASKS":"a\nCORRAL_ADB=/evil/adb"}}""")
        assertEquals(HttpStatusCode.BadRequest, smuggled.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(smuggled.bodyAsText()).errors.any { it.contains("control") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))

        val rulesInjection = c.putConfig("""{"rules":{"readonly":["a\nCORRAL_ADB=/evil"],"valueflags":[],"shell_skip":[],"init_floor":[]}}""")
        assertEquals(HttpStatusCode.BadRequest, rulesInjection.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(rulesInjection.bodyAsText()).errors.any { it.contains("rules entries") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))

        val ctrl = c.putConfig("""{"settings":{"CORRAL_GRADLE_TASKS":"a\u0007b"}}""")
        assertEquals(HttpStatusCode.BadRequest, ctrl.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(ctrl.bodyAsText()).errors.any { it.contains("control") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun configPutRejectsForeignOrigin() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val body = """{"settings":{"CORRAL_SCREENSHOTS":"open"}}"""

        val foreign = c.put("/api/config") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://evil.example")
            setBody(body)
        }
        assertEquals(HttpStatusCode.Forbidden, foreign.status)

        val sameOrigin = c.put("/api/config") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "http://127.0.0.1:8798")
            header(HttpHeaders.Host, "127.0.0.1:8798")
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, sameOrigin.status)

        val otherPort = c.put("/api/config") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "http://127.0.0.1:3000")
            header(HttpHeaders.Host, "127.0.0.1:8798")
            setBody(body)
        }
        assertEquals(HttpStatusCode.Forbidden, otherPort.status)

        val missing = c.putConfig(body)
        assertEquals(HttpStatusCode.OK, missing.status)
    }

    @Test fun configEmulatorKeyAppearsWithItsDefault() = withConfigApi(
        DaemonConfig(fileValues = mapOf("CORRAL_EMULATOR" to "my-emulator"), inherited = emptyMap())
    ) { c ->
        val body = Json.decodeFromString<ConfigResponse>(c.get("/api/config").bodyAsText())
        val emu = body.settings.first { it.key == "CORRAL_EMULATOR" }
        assertEquals("my-emulator", emu.value)
        assertEquals("", emu.default)
        assertTrue(emu.restartRequired)
    }

    @Test fun putEmulatorAcceptsAPathAndClearsOnBlank() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val emu = TestBinaries.emulator(createTempDirectory("emulator"), avd = TestBinaries.AvdBehavior.EXIT_NOW_0)

        val ok = c.putConfig("""{"settings":{"CORRAL_EMULATOR":${jsonStr(emu.toString())}}}""")
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals(emu.toString(), EnvFile.read(DaemonConfig.defaultPath())["CORRAL_EMULATOR"])

        val blank = c.putConfig("""{"settings":{"CORRAL_EMULATOR":""}}""")
        assertEquals(HttpStatusCode.OK, blank.status)
        assertEquals("", EnvFile.read(DaemonConfig.defaultPath())["CORRAL_EMULATOR"])
    }

    @Test fun putEmulatorRejectsAnInvalidPath() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_EMULATOR":"/no/such/emulator"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_EMULATOR") })
    }

    @Test fun putRejectsTrailingBackslash() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"settings":{"CORRAL_GRADLE_TASKS":"assembleDebug\\"}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_GRADLE_TASKS") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putRejectsQuotedPathValue() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val db = createTempDirectory("corral-db").resolve("db/corral.db")
        val envPath = DaemonConfig.defaultPath()
        val rulesPath = RulesFile.defaultPath()
        EnvFile.write(envPath, mapOf("CORRAL_PORT" to "9000"))
        RulesFile.write(GateRules(setOf("-s"), setOf("-p")), rulesPath)
        val envBefore = Files.readString(envPath)
        val rulesBefore = Files.readString(rulesPath)

        val r = c.putConfig("""{"settings":{"CORRAL_DB":${jsonStr("\"$db\"")}}}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertTrue(Json.decodeFromString<ConfigErrors>(r.bodyAsText()).errors.any { it.contains("CORRAL_DB") })
        assertEquals(envBefore, Files.readString(envPath))
        assertEquals(rulesBefore, Files.readString(rulesPath))
    }

    @Test fun putUnwiredAnswers503() = withApi { c ->
        val r = c.putConfig("""{"settings":{"CORRAL_PORT":"9001"}}""")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status)
        assertTrue(r.bodyAsText().contains("config not wired"))
    }

    @Test fun putNoWarningWhenReadonlyIsSafe() = withConfigApi(DaemonConfig(fileValues = emptyMap())) { c ->
        val r = c.putConfig("""{"rules":{"readonly":["devices"],"valueflags":[],"shell_skip":[],"init_floor":[]}}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(Json.decodeFromString<PutConfigResponse>(r.bodyAsText()).warnings.isEmpty())
    }

    @Test fun devicesListed() = withApi { c ->
        assertEquals(HttpStatusCode.OK, c.get("/api/devices").status)
    }

    @Test fun claimCheckFreeCycle() = withApi { c ->
        val claim = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.OK, claim.status)
        assertTrue(claim.bodyAsText().contains("\"serial\":\"dev1\""))

        val check = c.get("/api/check?serial=dev1&owner=agentA").bodyAsText()
        assertTrue(check.contains("\"allowed\":true"))
        val foreign = c.get("/api/check?serial=dev1&owner=agentB").bodyAsText()
        assertTrue(foreign.contains("\"allowed\":false"))

        assertEquals(HttpStatusCode.OK, c.delete("/api/leases/dev1") {
            contentType(ContentType.Application.Json); setBody("""{"owner":"agentA"}""") }.status)
    }

    @Test fun foreignFreeConflicts() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.Conflict, c.delete("/api/leases/dev1") {
            contentType(ContentType.Application.Json); setBody("""{"owner":"agentB"}""") }.status)
    }

    @Test fun busyClaimConflictsWithOwnerInfo() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA","ttlSeconds":100}""") }
        val r = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentB"}""") }
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertTrue(r.bodyAsText().contains("agentA"))
    }

    @Test fun checkUnknownSerialDenied() = withApi { c ->
        assertTrue(c.get("/api/check?serial=zzz&owner=a").bodyAsText().contains("\"allowed\":false"))
    }

    @Test fun renewExtendsLease() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        val r = c.post("/api/leases/dev1/renew") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentA","ttlSeconds":100}""") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.bodyAsText().contains("\"expiresAt\""))
    }

    /**
     * Row 42 (review 46 §2): a SIGKILLed CLI leaves its command running. The daemon must keep the
     * lease while a pid the CLI registered is alive, so raw JSON on purpose — the field is additive
     * and a daemon that ignores it frees the device while the command drives it.
     */
    @Test fun registeredChildPidKeepsTheLeaseAfterTheCliPidIsGone() = withApi { c ->
        val cli = sleepingProcess(); val child = sleepingProcess()
        try {
            val live = child.pid()
            c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"dev1"},"owner":"agentA","pid":${cli.pid()}}""") }
            val r = c.post("/api/leases/dev1/renew") { contentType(ContentType.Application.Json)
                setBody("""{"owner":"agentA","pids":[$live]}""") }
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.bodyAsText().contains("\"pids\":[$live]"), "carried verbatim: ${r.bodyAsText()}")
            cli.destroyForcibly(); cli.waitFor()          // the CLI's pid alone is gone; the command is not
            // the next claim sweeps first: the CLI's pid is gone, the child's is not, so nothing is freed
            val busy = c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"dev1"},"owner":"agentB"}""") }
            assertEquals(HttpStatusCode.Conflict, busy.status)
        } finally { cli.destroyForcibly(); child.destroyForcibly() }
    }

    @Test fun leaseFreesOnceEveryRegisteredPidIsGone() = withApi { c ->
        val cli = sleepingProcess(); val child = sleepingProcess()
        try {
            c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"dev1"},"owner":"agentA","pid":${cli.pid()}}""") }
            c.post("/api/leases/dev1/renew") { contentType(ContentType.Application.Json)
                setBody("""{"owner":"agentA","pids":[${child.pid()}]}""") }
            cli.destroyForcibly(); child.destroyForcibly(); cli.waitFor(); child.waitFor()
            val r = c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"dev1"},"owner":"agentB"}""") }
            assertEquals(HttpStatusCode.OK, r.status)
        } finally { cli.destroyForcibly(); child.destroyForcibly() }
    }

    /** A process that stays alive until it is killed: real pid liveness, no guessing. */
    private fun sleepingProcess() = ProcessBuilder("sh", "-c", "exec sleep 300").start()

    @Test fun renewRefusesForeigner() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        val r = c.post("/api/leases/dev1/renew") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentB"}""") }
        assertEquals(HttpStatusCode.Conflict, r.status)
    }

    @Test fun mutatingRoutesRejectForeignOrigin() = withApi { c ->
        assertEquals(HttpStatusCode.Forbidden, c.post("/api/leases") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://evil.example")
            setBody("""{"selector":{"serial":"dev1"},"owner":"a"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, c.post("/api/leases/tickets/x/poll") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://evil.example")
            setBody("""{"owner":"a"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, c.delete("/api/leases/tickets/x") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://evil.example")
            setBody("""{"owner":"a"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, c.delete("/api/leases/dev1") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://evil.example")
            setBody("""{"owner":"a"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, c.post("/api/leases/dev1/renew") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://evil.example")
            setBody("""{"owner":"a"}""") }.status)
    }

    @Test fun mutatingRoutesAllowLoopbackOriginAndMissingOrigin() = withApi { c ->
        val same = c.post("/api/leases") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "http://127.0.0.1:8798")
            header(HttpHeaders.Host, "127.0.0.1:8798")
            setBody("""{"selector":{"serial":"dev1"},"owner":"a"}""") }
        assertEquals(HttpStatusCode.OK, same.status)

        val missing = c.post("/api/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev2"},"owner":"a"}""") }
        assertEquals(HttpStatusCode.OK, missing.status)

        val otherPort = c.post("/api/leases") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "http://127.0.0.1:3000")
            header(HttpHeaders.Host, "127.0.0.1:8798")
            setBody("""{"selector":{"serial":"dev1"},"owner":"b"}""") }
        assertEquals(HttpStatusCode.Forbidden, otherPort.status)
    }

    @Test fun emulatorStartRejectsForeignOrigin() = withEmulatorApi(emptyList()) { c ->
        val foreign = c.post("/api/emulators/Pixel6AVD/start") {
            header(HttpHeaders.Origin, "https://evil.example") }
        assertEquals(HttpStatusCode.Forbidden, foreign.status)

        val matched = c.post("/api/emulators/Pixel6AVD/start") {
            header(HttpHeaders.Origin, "http://127.0.0.1:8798")
            header(HttpHeaders.Host, "127.0.0.1:8798") }
        assertEquals(HttpStatusCode.Accepted, matched.status)
    }

    @Test fun statusReportsTheDaemonsAdbPath() {
        testApplication {
            corral(adbPath = "/custom/sdk/platform-tools/adb")
            val r = client.get("/api/status")
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.bodyAsText().contains("\"adb\":\"/custom/sdk/platform-tools/adb\""))
        }
    }

    @Test fun statusCarriesBooted() = withApi(
        listOf(Device("emulator-5554", "device", booted = false), Device("dev1", "device"))
    ) { c ->
        val devices = Json.parseToJsonElement(c.get("/api/status").bodyAsText())
            .jsonObject["devices"]!!.jsonArray
        val emu = devices.first { it.jsonObject["serial"]!!.jsonPrimitive.content == "emulator-5554" }
        assertFalse(emu.jsonObject["booted"]!!.jsonPrimitive.boolean)
    }

    @Test fun doctorReportsThreeLayersAndAdb() {
        val dir = createTempDirectory("doctor")
        val realAdb = dir.resolve("platform-tools/adb.real")
        Files.createDirectories(realAdb.parent)
        Files.writeString(realAdb, "REAL ADB v1")
        realAdb.toFile().setExecutable(true)
        Files.writeString(realAdb.resolveSibling("adb"), "# corral adb wrapper: enforces leasing.\n")

        val rulesPath = RulesFile.defaultPath()
        Files.createDirectories(rulesPath.parent)
        RulesFile.write(GateRules(setOf("devices"), setOf("-P")), rulesPath)

        testApplication {
            application {
                corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), adbPath = realAdb.toString()))
            }
            val r = client.get("/api/doctor")
            assertEquals(HttpStatusCode.OK, r.status)
            val body = Json.decodeFromString<DoctorResponse>(r.bodyAsText())
            assertEquals(listOf("daemon", "sdk-shim", "rules"), body.layers.map { it.layer })
            assertEquals("ok", body.layers.first { it.layer == "daemon" }.status)
            assertEquals("ok", body.layers.first { it.layer == "sdk-shim" }.status)
            assertEquals("ok", body.layers.first { it.layer == "rules" }.status)
            assertEquals(realAdb.toString(), body.adb)
            assertEquals("serving 2 device(s)", body.layers.first { it.layer == "daemon" }.detail,
                "a populated pool must not carry the empty-pool hint")
        }
    }

    /** An empty pool must name the known cause as a possibility and the recovery — never a diagnosis. */
    @Test fun doctorHintsAtTheAdbServerWhenThePoolIsEmpty() = withApi(emptyList()) { c ->
        val daemon = Json.decodeFromString<DoctorResponse>(c.get("/api/doctor").bodyAsText())
            .layers.first { it.layer == "daemon" }
        assertEquals("ok", daemon.status, "an empty pool is not a failure: ${daemon.detail}")
        assertTrue(daemon.detail.contains("serving 0 device(s)"), daemon.detail)
        assertTrue(daemon.detail.contains("an adb reconnect can leave"), "cause must be a possibility: ${daemon.detail}")
        assertTrue(daemon.detail.contains("adb kill-server && adb start-server"), "must give the recovery: ${daemon.detail}")
    }

    @Test fun doctorReportsRulesFailAndShimSkipped() {
        Files.deleteIfExists(RulesFile.defaultPath())

        testApplication {
            application {
                corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), adbPath = null))
            }
            val r = client.get("/api/doctor")
            assertEquals(HttpStatusCode.OK, r.status)
            val body = Json.decodeFromString<DoctorResponse>(r.bodyAsText())
            assertEquals(listOf("daemon", "sdk-shim", "rules"), body.layers.map { it.layer })
            assertEquals("ok", body.layers.first { it.layer == "daemon" }.status)
            assertEquals("skipped", body.layers.first { it.layer == "sdk-shim" }.status)
            assertEquals("fail", body.layers.first { it.layer == "rules" }.status)
        }
    }

    @Test fun doctorRulesFailWhenValueflagsEmpty() {
        // a present rules file with readonly but no valueflags must fail, matching `corral doctor`
        RulesFile.write(GateRules(setOf("devices"), emptySet()), RulesFile.defaultPath())
        testApplication {
            application {
                corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), adbPath = null))
            }
            val body = Json.decodeFromString<DoctorResponse>(client.get("/api/doctor").bodyAsText())
            assertEquals("fail", body.layers.first { it.layer == "rules" }.status)
        }
    }

    @Test fun doctorWarnsOnDeviceTouchingReadonly() {
        RulesFile.write(GateRules(setOf("devices", "exec-in"), setOf("-P")), RulesFile.defaultPath())
        testApplication {
            application {
                corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), adbPath = null))
            }
            val body = Json.decodeFromString<DoctorResponse>(client.get("/api/doctor").bodyAsText())
            val rules = body.layers.first { it.layer == "rules" }
            assertEquals("warn", rules.status)
            assertTrue(rules.detail.contains("exec-in"), "detail must name the non-host-only command: ${rules.detail}")
        }
    }

    @Test fun doctorWarnsOnIdentityListDivergence() {
        RulesFile.write(GateRules(setOf("devices"), setOf("-P"), setOf("bash"), DEFAULT_INIT_FLOOR), RulesFile.defaultPath())
        testApplication {
            application {
                corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), adbPath = null))
            }
            val body = Json.decodeFromString<DoctorResponse>(client.get("/api/doctor").bodyAsText())
            val rules = body.layers.first { it.layer == "rules" }
            assertEquals("warn", rules.status)
            assertTrue(rules.detail.contains("identity"), "detail must mention the identity divergence: ${rules.detail}")
        }
    }

    @Test fun statusListsLeases() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        val r = c.get("/api/status")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.bodyAsText().contains("\"serial\":\"dev1\""))
    }

    @Test fun statusCarriesAVersion() = withApi { c ->
        val body = Json.decodeFromString<StatusResponse>(c.get("/api/status").bodyAsText())
        assertTrue(body.version.isNotBlank(), "the status version must be non-blank")
        assertTrue(Regex("""\d+\.\d+\.\d+.*""").matches(body.version),
            "the status version must be version-shaped, got: ${body.version}")
    }

    @Test fun freeAllOnlyOwned() = withApi(
        listOf(Device("dev1", "device"), Device("dev2", "device"), Device("dev3", "device"))
    ) { c ->
        suspend fun claim(serial: String, owner: String) = c.post("/api/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"$serial"},"owner":"$owner"}""") }
        suspend fun status() = Json.decodeFromString<StatusResponse>(c.get("/api/status").bodyAsText())

        claim("dev1", "agentA"); claim("dev2", "agentA"); claim("dev3", "agentB")

        // mirrors the CLI `free --all` loop: read status, DELETE every serial the caller owns
        val owned = status().devices.filter { it.lease?.owner == "agentA" }.map { it.serial }
        owned.forEach { serial ->
            c.delete("/api/leases/$serial") {
                contentType(ContentType.Application.Json); setBody("""{"owner":"agentA"}""") }
        }

        val after = status()
        assertNull(after.devices.first { it.serial == "dev1" }.lease)
        assertNull(after.devices.first { it.serial == "dev2" }.lease)
        assertEquals("agentB", after.devices.first { it.serial == "dev3" }.lease?.owner)
    }

    @Test fun modelSelectorClaimsMatchingDevice() = withApi { c ->
        val r = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"model":"Pixel_6"},"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.bodyAsText().contains("\"serial\":\"dev1\""))
    }

    @Test fun noMatchSelectorReportsMatchingZero() = withApi { c ->
        val r = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"model":"iPhone"},"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertTrue(r.bodyAsText().contains("\"matching\":0"))
    }

    @Test fun waitEnqueuesTicketAndPollOffers() = withApi { c ->
        val enq = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA","waitSeconds":60}""") }
        assertEquals(HttpStatusCode.Accepted, enq.status)
        assertTrue(enq.bodyAsText().contains("\"retryAfterMs\":1000"))
        val ticket = enq.bodyAsText().ticketOf()
        val poll = c.post("/api/leases/tickets/$ticket/poll") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentA","pid":1234}""") }
        assertEquals(HttpStatusCode.OK, poll.status)
        assertTrue(poll.bodyAsText().contains("\"serial\":\"dev1\""))
        assertTrue(poll.bodyAsText().contains("\"owner\":\"agentA\""))
        assertTrue(poll.bodyAsText().contains("\"pid\":1234"))
    }

    @Test fun claimTicketEchoesClampedClientCadence() = withApi { c ->
        suspend fun enqueue(body: String) = c.post("/api/leases") {
            contentType(ContentType.Application.Json); setBody(body) }

        val small = enqueue("""{"selector":{"serial":"dev1"},"owner":"agentA","waitSeconds":60,"retryAfterMs":500}""")
        assertTrue(small.bodyAsText().contains("\"retryAfterMs\":1000"))
        val big = enqueue("""{"selector":{"serial":"dev1"},"owner":"agentB","waitSeconds":60,"retryAfterMs":999999}""")
        assertTrue(big.bodyAsText().contains("\"retryAfterMs\":10000"))
        val absent = enqueue("""{"selector":{"serial":"dev1"},"owner":"agentC","waitSeconds":60}""")
        assertTrue(absent.bodyAsText().contains("\"retryAfterMs\":1000"))
    }

    @Test fun queuedTicketResolvedByFree() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        val enq = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentB","waitSeconds":60}""") }
        assertEquals(HttpStatusCode.Accepted, enq.status)
        val ticket = enq.bodyAsText().ticketOf()

        val queued = c.post("/api/leases/tickets/$ticket/poll") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentB"}""") }
        assertEquals(HttpStatusCode.Accepted, queued.status)
        assertTrue(queued.bodyAsText().contains("\"state\":\"queued\""))
        assertTrue(queued.bodyAsText().contains("\"retryAfterMs\":1000"))

        c.delete("/api/leases/dev1") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentA"}""") }
        val offered = c.post("/api/leases/tickets/$ticket/poll") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentB"}""") }
        assertEquals(HttpStatusCode.OK, offered.status)
        assertTrue(offered.bodyAsText().contains("\"serial\":\"dev1\""))
        assertTrue(offered.bodyAsText().contains("\"owner\":\"agentB\""))
    }

    @Test fun unknownOrExpiredTicketPollGone() {
        val now = AtomicLong(1500)
        val leases = LeaseManager(testDevices, db = null, clock = { now.get() })
        withApi(leases) { c ->
            val unknown = c.post("/api/leases/tickets/nope/poll") { contentType(ContentType.Application.Json)
                setBody("""{"owner":"agentA"}""") }
            assertEquals(HttpStatusCode.Gone, unknown.status)
            assertTrue(unknown.bodyAsText().contains("ticket expired or unknown"))

            val expiredEnq = c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"dev1"},"owner":"agentA","waitSeconds":5}""") }
            val expiredTicket = expiredEnq.bodyAsText().ticketOf()
            now.addAndGet(6)
            val expired = c.post("/api/leases/tickets/$expiredTicket/poll") { contentType(ContentType.Application.Json)
                setBody("""{"owner":"agentA"}""") }
            assertEquals(HttpStatusCode.Gone, expired.status)
            assertTrue(expired.bodyAsText().contains("ticket deadline expired"))

            val silentEnq = c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"dev1"},"owner":"agentA","waitSeconds":600}""") }
            val silentTicket = silentEnq.bodyAsText().ticketOf()
            now.addAndGet(POLL_SILENCE_S + 1)
            val silent = c.post("/api/leases/tickets/$silentTicket/poll") { contentType(ContentType.Application.Json)
                setBody("""{"owner":"agentA"}""") }
            assertEquals(HttpStatusCode.Gone, silent.status)
            assertTrue(silent.bodyAsText().contains("ticket dropped: not polled in time"))

            val ghostEnq = c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"dev2"},"owner":"ghost","pid":2000000000,"waitSeconds":60}""") }
            val ghostTicket = ghostEnq.bodyAsText().ticketOf()
            val swept = c.post("/api/leases/tickets/$ghostTicket/poll") { contentType(ContentType.Application.Json)
                setBody("""{"owner":"ghost"}""") }
            assertEquals(HttpStatusCode.Gone, swept.status)
            assertTrue(swept.bodyAsText().contains("ticket expired or unknown"))
        }
    }

    @Test fun cancelTicketRemovesIt() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        val enq = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentB","waitSeconds":60}""") }
        val ticket = enq.bodyAsText().ticketOf()

        val cancelled = c.delete("/api/leases/tickets/$ticket") {
            contentType(ContentType.Application.Json); setBody("""{"owner":"agentB"}""") }
        assertEquals(HttpStatusCode.OK, cancelled.status)
        assertTrue(cancelled.bodyAsText().contains("\"cancelled\":true"))
        val gone = c.post("/api/leases/tickets/$ticket/poll") {
            contentType(ContentType.Application.Json); setBody("""{"owner":"agentB"}""") }
        assertEquals(HttpStatusCode.Gone, gone.status)
        assertTrue(gone.bodyAsText().contains("ticket expired or unknown"))
    }

    @Test fun cancelTicketWithWrongOwnerForbidden() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        val enq = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentB","waitSeconds":60}""") }
        val ticket = enq.bodyAsText().ticketOf()

        val r = c.delete("/api/leases/tickets/$ticket") {
            contentType(ContentType.Application.Json); setBody("""{"owner":"agentC"}""") }
        assertEquals(HttpStatusCode.Forbidden, r.status)
    }

    @Test fun cancelUnknownTicketNotFound() = withApi { c ->
        val r = c.delete("/api/leases/tickets/nope") {
            contentType(ContentType.Application.Json); setBody("""{"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.NotFound, r.status)
    }

    @Test fun cancelTicketQueryFallbackStillWorks() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        val enq = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentB","waitSeconds":60}""") }
        val ticket = enq.bodyAsText().ticketOf()

        assertEquals(HttpStatusCode.OK, c.delete("/api/leases/tickets/$ticket?owner=agentB").status)
    }

    @Test fun cancelTicketWithoutOwnerBadRequest() = withApi { c ->
        val r = c.delete("/api/leases/tickets/nope") {
            contentType(ContentType.Application.Json); setBody("""{"notOwner":true}""") }
        assertEquals(HttpStatusCode.BadRequest, r.status)
    }

    @Test fun waitReturnsTicketWithoutParkingWaiter() = withApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"agentA"}""") }
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev2"},"owner":"agentA"}""") }
        val enq = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{},"owner":"waiter","waitSeconds":60}""") }
        assertEquals(HttpStatusCode.Accepted, enq.status)
        assertTrue(c.get("/api/queue").bodyAsText().contains("\"owner\":\"waiter\""))
    }

    @Test fun malformedJsonIsClientError() = withApi { c ->
        val r = c.post("/api/leases") { contentType(ContentType.Application.Json); setBody("{not json") }
        assertTrue(r.status.value in 400..499, "malformed JSON must be a 4xx, got ${r.status}")
    }

    @Test fun unknownSerialClaimFreeRenew() = withApi { c ->
        val claim = c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"zzz"},"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.Conflict, claim.status)
        assertTrue(claim.bodyAsText().contains("\"matching\":0"))

        val free = c.delete("/api/leases/zzz") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.OK, free.status)
        assertTrue(free.bodyAsText().contains("\"freed\":true"))

        val renew = c.post("/api/leases/zzz/renew") { contentType(ContentType.Application.Json)
            setBody("""{"owner":"agentA"}""") }
        assertEquals(HttpStatusCode.Conflict, renew.status)
        assertTrue(renew.bodyAsText().contains("no lease on zzz"))
    }

    @Test fun routeShapesStable() = withApi { c ->
        val devices = Json.parseToJsonElement(c.get("/api/devices").bodyAsText()).jsonArray
        val dev = devices.first().jsonObject
        assertTrue(dev["serial"] is JsonPrimitive && dev["serial"]!!.jsonPrimitive.isString)
        assertTrue(dev["state"] is JsonPrimitive && dev["state"]!!.jsonPrimitive.isString)

        val status = Json.parseToJsonElement(c.get("/api/status").bodyAsText()).jsonObject
        assertTrue(status["devices"] is JsonArray)
        assertTrue(status["adb"] is JsonPrimitive && status["adb"]!!.jsonPrimitive.isString)
        val ds = status["devices"]!!.jsonArray.first().jsonObject
        assertTrue(ds["serial"] is JsonPrimitive && ds["serial"]!!.jsonPrimitive.isString)
        assertTrue(ds.containsKey("lease"))

        // enqueue one ticket so the queue entry shape is pinned, not just "empty array"
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{},"owner":"waiter","waitSeconds":60}""") }
        val queue = Json.parseToJsonElement(c.get("/api/queue").bodyAsText()).jsonArray
        val q = queue.first().jsonObject
        assertTrue(q["position"] is JsonPrimitive && q["position"]!!.jsonPrimitive.content.toLongOrNull() != null)
        assertTrue(q["owner"] is JsonPrimitive && q["owner"]!!.jsonPrimitive.isString)
        assertTrue(q["selector"] is JsonPrimitive && q["selector"]!!.jsonPrimitive.isString)
        assertTrue(q["waitedSeconds"] is JsonPrimitive && q["waitedSeconds"]!!.jsonPrimitive.content.toLongOrNull() != null)
        assertTrue(q["deadlineIn"] is JsonPrimitive && q["deadlineIn"]!!.jsonPrimitive.content.toLongOrNull() != null)

        val check = Json.parseToJsonElement(c.get("/api/check?serial=dev1&owner=nobody").bodyAsText()).jsonObject
        assertEquals("false", check["allowed"]!!.jsonPrimitive.content)
        assertTrue(check["reason"] is JsonPrimitive && check["reason"]!!.jsonPrimitive.isString)
    }

    @Test fun checkIndependentOfQueueState() {
        val leases = LeaseManager(testDevices, db = null)
        withApi(leases) { c ->
            suspend fun post(body: String) = c.post("/api/leases") {
                contentType(ContentType.Application.Json); setBody(body) }
            post("""{"selector":{"serial":"dev1"},"owner":"holder"}""")
            post("""{"selector":{"serial":"dev1"},"owner":"waiter","waitSeconds":60}""")
            c.delete("/api/leases/dev1") { contentType(ContentType.Application.Json)
                setBody("""{"owner":"holder"}""") }

            assertTrue(leases.snapshot["dev1"]!!.pendingAccept)   // the queued ticket holds dev1

            val foreign = Json.parseToJsonElement(
                c.get("/api/check?serial=dev1&owner=someone-else").bodyAsText()).jsonObject
            assertEquals("false", foreign["allowed"]!!.jsonPrimitive.content)
            assertTrue(foreign["reason"]!!.jsonPrimitive.content.contains("waiter"))
            assertTrue(leases.snapshot["dev1"]!!.pendingAccept)   // a foreign check does not touch the offer
        }
    }

    @Test fun screenshotServesPngBytes() = withScreenshotApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"me"}""") }
        val r = c.get("/api/devices/dev1/screenshot?owner=me")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(ContentType.Image.PNG, r.contentType())
        assertEquals("fake-screen", r.bodyAsText())
    }

    @Test fun screenshotUnwiredIs503() = withApi { c ->
        assertEquals(HttpStatusCode.ServiceUnavailable,
            c.get("/api/devices/dev1/screenshot?owner=me").status)
    }

    @Test fun screenshotStrictDeniesStranger() = withScreenshotApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"me"}""") }
        val r = c.get("/api/devices/dev1/screenshot?owner=stranger")
        assertEquals(HttpStatusCode.Forbidden, r.status)
        assertTrue(r.bodyAsText().contains("held by me"))
        assertTrue(r.bodyAsText().contains("CORRAL_SCREENSHOTS=open"))
    }

    @Test fun screenshotStrictAllowsHolder() = withScreenshotApi { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"dev1"},"owner":"me"}""") }
        assertEquals(HttpStatusCode.OK, c.get("/api/devices/dev1/screenshot?owner=me").status)
    }

    @Test fun screenshotStrictAllowsObserver() =
        withScreenshotApi(policy = ScreenshotPolicy("strict", "corral-ui")) { c ->
            assertEquals(HttpStatusCode.OK, c.get("/api/devices/dev1/screenshot?owner=corral-ui").status)
        }

    @Test fun screenshotStrictUnknownSerialIs403Not404() =
        withScreenshotApi(policy = ScreenshotPolicy("strict", null)) { c ->
            val r = c.get("/api/devices/zzz/screenshot?owner=me")
            assertEquals(HttpStatusCode.Forbidden, r.status)          // policy first: no existence leak
            assertTrue(r.bodyAsText().contains("not leased"))
        }

    @Test fun screenshotUnknownSerialIs404() = withScreenshotApi(policy = ScreenshotPolicy("open")) { c ->
        assertEquals(HttpStatusCode.NotFound, c.get("/api/devices/zzz/screenshot?owner=me").status)
    }

    @Test fun screenshotUnusableDeviceIs404() = withScreenshotApi(
        devices = listOf(Device("dev1", "offline")), policy = ScreenshotPolicy("open")
    ) { c ->
        val r = c.get("/api/devices/dev1/screenshot?owner=me")
        assertEquals(HttpStatusCode.NotFound, r.status)
        assertTrue(r.bodyAsText().contains("offline"))
    }

    @Test fun screenshotAdbFailureIs502() =
        withScreenshotApi(policy = ScreenshotPolicy("open"), failAdb = true) { c ->
            assertEquals(HttpStatusCode.BadGateway, c.get("/api/devices/dev1/screenshot?owner=me").status)
        }

    @Test fun emulatorsListsWithRunningSerials() = withEmulatorApi(
        listOf(Device("emulator-5554", "device", avd = "Pixel6AVD"))
    ) { c ->
        val r = c.get("/api/emulators")
        assertEquals(HttpStatusCode.OK, r.status)
        val list = Json.parseToJsonElement(r.bodyAsText()).jsonArray.map { it.jsonObject }
        assertEquals(listOf("Pixel6AVD", "SmallAVD"), list.map { it["avd"]!!.jsonPrimitive.content })
        val running = list.first { it["avd"]!!.jsonPrimitive.content == "Pixel6AVD" }["runningSerials"]!!
        assertEquals(listOf("emulator-5554"), running.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(list.first { it["avd"]!!.jsonPrimitive.content == "SmallAVD" }["runningSerials"]!!
            .jsonArray.isEmpty())
    }

    @Test fun emulatorsReconcileAnOfflineInstanceFromItsLog() {
        val adbLog = createTempDirectory("emu").resolve("invocations")
        withEmulatorApi(listOf(Device("emulator-5554", "offline")), adbLog = adbLog) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "INFO | console emulator-5554\n")
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                val list = Json.parseToJsonElement(c.get("/api/emulators").bodyAsText()).jsonArray.map { it.jsonObject }
                val entry = list.first { it["avd"]!!.jsonPrimitive.content == "Pixel6AVD" }
                assertEquals(listOf("emulator-5554"),
                    entry["runningSerials"]!!.jsonArray.map { it.jsonPrimitive.content })

                val start = c.post("/api/emulators/Pixel6AVD/start")
                assertEquals(HttpStatusCode.OK, start.status, start.bodyAsText())
                assertTrue(start.bodyAsText().contains("\"alreadyRunning\":true"), start.bodyAsText())

                val stop = c.post("/api/emulators/Pixel6AVD/stop") {
                    contentType(ContentType.Application.Json); setBody("{}") }
                assertEquals(HttpStatusCode.OK, stop.status, stop.bodyAsText())
                assertTrue(stop.bodyAsText().contains("\"stopped\":[\"emulator-5554\"]"), stop.bodyAsText())
                assertEquals(listOf("-s emulator-5554 emu kill"), Files.readAllLines(adbLog))
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun startSpawnsUnknown404ListsAvds() = withEmulatorApi(emptyList()) { c ->
        val unknown = c.post("/api/emulators/Nope/start")
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        assertTrue(unknown.bodyAsText().contains("Pixel6AVD"))
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", createTempDirectory("home").toString())
        try {
            val started = c.post("/api/emulators/Pixel6AVD/start")
            assertEquals(HttpStatusCode.Accepted, started.status)
            assertTrue(started.bodyAsText().contains("\"started\":true"))
        } finally {
            System.setProperty("user.home", previous)
        }
    }

    @Test fun startIsIdempotentWhileRunningOrBooting() = withEmulatorApi(
        listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = false))
    ) { c ->
        val r = c.post("/api/emulators/Pixel6AVD/start")
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.bodyAsText().contains("\"alreadyRunning\":true"))
    }

    @Test fun startAnswersAlreadyRunningWhenALiveSpawnIsNotInThePool() {
        val live = object : EmulatorLauncher {
            override fun start(bin: String, avd: String, log: Path) {}
            override fun isRunning(avd: String): Boolean = true
            override fun stop(avd: String): String? = null
            override fun lastExit(avd: String): Int? = null
        }
        withEmulatorApi(emptyList(), launcher = live) { c ->
            val r = c.post("/api/emulators/Pixel6AVD/start")
            assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
            assertTrue(r.bodyAsText().contains("\"alreadyRunning\":true"))
        }
    }

    @Test fun startAnswersAlreadyRunningWhenTheLauncherRaces() {
        val racy = object : EmulatorLauncher {
            override fun start(bin: String, avd: String, log: Path) { throw EmulatorAlreadyRunning() }
            override fun isRunning(avd: String): Boolean = false
            override fun stop(avd: String): String? = null
            override fun lastExit(avd: String): Int? = null
        }
        withEmulatorApi(emptyList(), launcher = racy) { c ->
            val r = c.post("/api/emulators/Pixel6AVD/start")
            assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
            assertTrue(r.bodyAsText().contains("\"alreadyRunning\":true"))
        }
    }

    @Test fun startIsIdempotentWhileASpawnIsLiveButNotYetInThePool() = withEmulatorApi(emptyList()) { c ->
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", createTempDirectory("home").toString())
        try {
            val first = c.post("/api/emulators/Pixel6AVD/start")
            assertEquals(HttpStatusCode.Accepted, first.status)
            assertTrue(first.bodyAsText().contains("\"alreadyRunning\":false"))
            val second = c.post("/api/emulators/Pixel6AVD/start")
            assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
            assertTrue(second.bodyAsText().contains("\"alreadyRunning\":true"), second.bodyAsText())
        } finally {
            System.setProperty("user.home", previous)
        }
    }

    @Test fun startDeadOnArrivalIs502WithTheLogTail() = withEmulatorApi(
        emptyList(), avd = TestBinaries.AvdBehavior.DIE_IMMEDIATELY_1
    ) { c ->
        val previous = System.getProperty("user.home")
        val r = try {
            System.setProperty("user.home", createTempDirectory("home").toString())
            c.post("/api/emulators/Pixel6AVD/start")
        } finally {
            System.setProperty("user.home", previous)
        }
        assertEquals(HttpStatusCode.BadGateway, r.status, r.bodyAsText())
        assertTrue(r.bodyAsText().contains("exited immediately"), r.bodyAsText())
        assertTrue(r.bodyAsText().contains("hardware acceleration"), r.bodyAsText())
    }

    @Test fun stopForceFreesTheLeaseItKills() = withEmulatorApi(
        listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
    ) { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"emulator-5554"},"owner":"a"}""") }
        val r = c.post("/api/emulators/Pixel6AVD/stop") {
            contentType(ContentType.Application.Json); setBody("""{"force":true}""") }
        assertEquals(HttpStatusCode.OK, r.status)
        val status = c.get("/api/status").bodyAsText()
        assertTrue(!status.contains("\"owner\":\"a\""), "lease survived the stop: $status")
    }

    @Test fun stopKillsAllSerialsOfTheAvd() {
        val log = createTempDirectory("emu").resolve("invocations")
        withEmulatorApi(
            listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true)), adbLog = log
        ) { c ->
            val r = c.post("/api/emulators/Pixel6AVD/stop") {
                contentType(ContentType.Application.Json); setBody("{}") }
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.bodyAsText().contains("\"stopped\":[\"emulator-5554\"]"))
            assertEquals(listOf("-s emulator-5554 emu kill"), Files.readAllLines(log))
        }
    }

    @Test fun stopRefusedWhileLeased() = withEmulatorApi(
        listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
    ) { c ->
        c.post("/api/leases") { contentType(ContentType.Application.Json)
            setBody("""{"selector":{"serial":"emulator-5554"},"owner":"a"}""") }
        val r = c.post("/api/emulators/Pixel6AVD/stop") {
            contentType(ContentType.Application.Json); setBody("""{"force":false}""") }
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertTrue(r.bodyAsText().contains("leased by a"))
        assertTrue(r.bodyAsText().contains("force"))
    }

    @Test fun stopForceOverrides() {
        val launcher = RecordingLauncher()
        withEmulatorApi(
            listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true)), launcher = launcher
        ) { c ->
            c.post("/api/leases") { contentType(ContentType.Application.Json)
                setBody("""{"selector":{"serial":"emulator-5554"},"owner":"a"}""") }
            val r = c.post("/api/emulators/Pixel6AVD/stop") {
                contentType(ContentType.Application.Json); setBody("""{"force":true}""") }
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.bodyAsText().contains("\"stopped\":[\"emulator-5554\"]"))
            assertEquals(listOf("Pixel6AVD"), launcher.stopped)
        }
    }

    @Test fun stopEndsTheUnitEvenWhenAdbDoesNotListIt() {
        val launcher = RecordingLauncher()
        withEmulatorApi(emptyList(), launcher = launcher) { c ->
            val r = c.post("/api/emulators/SmallAVD/stop") {
                contentType(ContentType.Application.Json); setBody("{}") }
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.bodyAsText().contains("\"stopped\":[]"), r.bodyAsText())
            assertTrue(r.bodyAsText().contains("\"terminated\":\"unit ${systemdUnitName("SmallAVD")}\""), r.bodyAsText())
            assertEquals(listOf("SmallAVD"), launcher.stopped)
        }
    }

    @Test fun stopDropsTheEmulatorFromThePoolAndKeepsItOutAcrossARepoll() {
        var t = 1_000_000L
        val pool = mutableListOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
        withEmulatorApi(pool, launcher = RecordingLauncher(), now = { t }) { c ->
            assertTrue(c.get("/api/devices").bodyAsText().contains("emulator-5554"))   // BEFORE
            val stop = c.post("/api/emulators/Pixel6AVD/stop") {
                contentType(ContentType.Application.Json); setBody("{}") }
            assertEquals(HttpStatusCode.OK, stop.status, stop.bodyAsText())
            assertFalse(c.get("/api/devices").bodyAsText().contains("emulator-5554"))  // immediately AFTER

            // the monitor's next poll still gets the killed serial from adb: it must not re-add it
            pool.clear(); pool.add(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
            assertFalse(c.get("/api/devices").bodyAsText().contains("emulator-5554"))

            // and it stays out while adb keeps listing it, inside the suppression window
            t += 60_000
            assertFalse(c.get("/api/devices").bodyAsText().contains("emulator-5554"))
        }
    }

    @Test fun repeatStopOfACorralTerminatedAvdIsTruthfulAndNeverSaysWedged() {
        val launched = object : EmulatorLauncher {
            @Volatile var running = true
            override fun start(bin: String, avd: String, log: Path) {}
            override fun isRunning(avd: String): Boolean = running
            override fun stop(avd: String): String? = if (running) { running = false; "pid 34472" } else null
            override fun lastExit(avd: String): Int? = null
        }
        val adbLog = createTempDirectory("emu").resolve("invocations")
        val pool = mutableListOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
        withEmulatorApi(pool, adbLog = adbLog, launcher = launched) { c ->
            val before = c.get("/api/devices").bodyAsText()
            val first = c.post("/api/emulators/Pixel6AVD/stop") {
                contentType(ContentType.Application.Json); setBody("{}") }
            assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
            val after = c.get("/api/devices").bodyAsText()
            pool.clear(); pool.add(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
            val repoll = c.get("/api/devices").bodyAsText()

            val second = c.post("/api/emulators/Pixel6AVD/stop") {
                contentType(ContentType.Application.Json); setBody("{}") }
            assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
            assertFalse(second.bodyAsText().contains("wedged"), second.bodyAsText())
            assertTrue(second.bodyAsText().contains("\"stopped\":[]"), second.bodyAsText())
            assertFalse(second.bodyAsText().contains("\"terminated\""), second.bodyAsText())
            // the second stop must not have tried to kill the already-dead serial again
            assertEquals(listOf("-s emulator-5554 emu kill"), Files.readAllLines(adbLog))
            assertTrue(before.contains("emulator-5554"))
            assertFalse(after.contains("emulator-5554"))    // gone before the monitor's next poll
            assertFalse(repoll.contains("emulator-5554"))   // and not re-added by it
        }
    }

    @Test fun aFailedKillIsStillReportedAndIsNotSuppressedFromThePool() {
        val launcher = RecordingLauncher().apply { running = true }
        val dir = createTempDirectory("emu")
        val adb = TestBinaries.failingAdb(dir, stderr = "no emu", exit = 3)
        val devs = listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
        val emulators = Emulators(adb.toString(), { null }, launcher)
        testApplication {
            application { corralModule(AppEnv({ devs }, LeaseManager({ devs }, db = null), emulators = emulators)) }
            val r = client.post("/api/emulators/Pixel6AVD/stop") {
                contentType(ContentType.Application.Json); setBody("""{"force":true}""") }
            assertEquals(HttpStatusCode.BadGateway, r.status, r.bodyAsText())
            assertTrue(r.bodyAsText().contains("no emu"), r.bodyAsText())
            // the process is still alive, so the pool must still list it
            assertTrue(client.get("/api/devices").bodyAsText().contains("emulator-5554"))
        }
    }

    @Test fun aCorralTerminatedEmulatorNeverSurfacesAWedgeOrDoctorLayer() {
        var t = 1_000_000L
        val launcher = RecordingLauncher()
        val pool = mutableListOf<Device>()
        withEmulatorApi(pool, launcher = launcher, now = { t }) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                assertEquals(HttpStatusCode.Accepted, c.post("/api/emulators/Pixel6AVD/start").status)
                launcher.running = true
                Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "INFO | console emulator-5554\n")
                pool.add(Device("emulator-5554", "offline"))
                t += MAX_WAIT_S * 1000
                assertTrue(c.get("/api/devices").bodyAsText().contains("\"wedged\":true"))   // wedged before the stop

                val stop = c.post("/api/emulators/Pixel6AVD/stop") {
                    contentType(ContentType.Application.Json); setBody("{}") }
                assertEquals(HttpStatusCode.OK, stop.status, stop.bodyAsText())

                // even a monitor re-poll that re-lists the serial shows no wedge flag and no doctor layer
                pool.clear(); pool.add(Device("emulator-5554", "offline"))
                assertFalse(c.get("/api/devices").bodyAsText().contains("\"wedged\":true"))
                assertFalse(Json.decodeFromString<DoctorResponse>(c.get("/api/doctor").bodyAsText())
                    .layers.any { it.layer == "emulators" })
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun emulatorsShowsTheLogTailAfterANonZeroExit() {
        val crashed = exitLauncher(1)
        withEmulatorApi(emptyList(), launcher = crashed) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"),
                "loading\nERROR: x86_64 emulation requires hardware acceleration\n")
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                val body = c.get("/api/emulators").bodyAsText()
                assertTrue(body.contains("\"error\":\"ERROR: x86_64 emulation requires hardware acceleration\""), body)
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun emulatorsHidesTheLogTailAfterACleanSelfExit() {
        withEmulatorApi(emptyList(), launcher = exitLauncher(0)) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"),
                "INFO | Emulator window closed by user\n")
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                assertFalse(c.get("/api/emulators").bodyAsText().contains("\"error\""))
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun emulatorsHidesTheLogTailWithoutAnExitSidecar() {
        withEmulatorApi(emptyList()) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "stale line from an unknown run\n")
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                assertFalse(c.get("/api/emulators").bodyAsText().contains("\"error\""))
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun emulatorsHidesTheLogTailWhileRunning() {
        withEmulatorApi(listOf(Device("emulator-5554", "device", avd = "Pixel6AVD"))) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "ERROR stale\n")
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                val body = c.get("/api/emulators").bodyAsText()
                assertFalse(body.contains("\"error\""), body)
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun stopEndsTheUnitWhenEmuKillFails() {
        val launcher = RecordingLauncher()
        val dir = createTempDirectory("emu")
        val adb = TestBinaries.failingAdb(dir, stderr = "no emu", exit = 3)
        val devs = listOf(Device("emulator-5554", "device", avd = "Pixel6AVD", booted = true))
        val emulators = Emulators(adb.toString(), { null }, launcher)
        testApplication {
            application { corralModule(AppEnv({ devs }, LeaseManager({ devs }, db = null), emulators = emulators)) }
            val r = client.post("/api/emulators/Pixel6AVD/stop") {
                contentType(ContentType.Application.Json); setBody("""{"force":true}""") }
            assertEquals(HttpStatusCode.BadGateway, r.status)
            assertEquals(listOf("Pixel6AVD"), launcher.stopped)   // unit ended despite the failed kill
        }
    }

    @Test fun emulatorsHidesAStaleErrorWhileASpawnIsLive() {
        val live = object : EmulatorLauncher {
            override fun start(bin: String, avd: String, log: Path) {}
            override fun isRunning(avd: String): Boolean = true
            override fun stop(avd: String): String? = null
            override fun lastExit(avd: String): Int? = null
        }
        withEmulatorApi(emptyList(), launcher = live) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "ERROR stale\n")
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                assertFalse(c.get("/api/emulators").bodyAsText().contains("\"error\""))
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    /** The emulator entry of a `/api/devices` body. */
    private fun wedgeOf(body: String) =
        Json.parseToJsonElement(body).jsonArray.map { it.jsonObject }
            .firstOrNull { it["serial"]!!.jsonPrimitive.content.startsWith("emulator-") }

    /**
     * The Windows smoke's H2: the daemon launched the AVD, the process is alive, and the serial
     * never reached device+booted past the boot deadline. Three cases over one virtual clock —
     * wedged, still inside the deadline, and recovered.
     */
    @Test fun wedgedEmulatorIsFlaggedOnlyPastTheBootDeadlineAndUnflaggedOnceItBoots() {
        var t = 1_000_000L
        val launcher = RecordingLauncher()
        val pool = mutableListOf<Device>()
        withEmulatorApi(pool, launcher = launcher, now = { t }) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                // the daemon launches it; adb then lists the console serial, offline, forever
                val started = c.post("/api/emulators/Pixel6AVD/start")
                assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
                launcher.running = true
                Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "INFO | console emulator-5554\n")
                pool.add(Device("emulator-5554", "offline"))

                // inside the deadline: booting is still the honest reading
                t += MAX_WAIT_S * 1000 - 1
                assertFalse(wedgeOf(c.get("/api/devices").bodyAsText())?.get("wedged")?.jsonPrimitive?.boolean
                    ?: false, "flagged inside the boot deadline")

                // past the deadline, alive, never listed as device+booted -> wedged
                t += 1
                val wedged = wedgeOf(c.get("/api/devices").bodyAsText())!!
                assertEquals(true, wedged["wedged"]!!.jsonPrimitive.boolean)
                val reason = wedged["wedgeReason"]!!.jsonPrimitive.content
                assertTrue(reason.contains("without registering"), reason)
                assertTrue(reason.contains("corral avd stop Pixel6AVD"), wedged.toString())
                val doctor = Json.decodeFromString<DoctorResponse>(c.get("/api/doctor").bodyAsText())
                val layer = doctor.layers.single { it.layer == "emulators" }
                assertEquals("fail", layer.status)
                assertTrue(layer.detail.contains("corral avd stop Pixel6AVD"), layer.detail)

                // recovered: now device+booted -> the flag and the doctor entry are gone
                pool.clear(); pool.add(Device("emulator-5554", "device", booted = true))
                assertEquals(false, c.get("/api/devices").bodyAsText().contains("\"wedged\":true"))
                assertFalse(Json.decodeFromString<DoctorResponse>(c.get("/api/doctor").bodyAsText())
                    .layers.any { it.layer == "emulators" })
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun wedgeReasonSaysRegisteredWhenASerialBootedThenDroppedOffline() {
        var t = 1_000_000L
        val launcher = RecordingLauncher()
        val pool = mutableListOf<Device>()
        withEmulatorApi(pool, launcher = launcher, now = { t }) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                c.post("/api/emulators/Pixel6AVD/start")
                launcher.running = true
                Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "INFO | console emulator-5554\n")
                pool.add(Device("emulator-5554", "offline", booted = true))
                t += MAX_WAIT_S * 1000

                val wedged = wedgeOf(c.get("/api/devices").bodyAsText())!!
                assertEquals(true, wedged["wedged"]!!.jsonPrimitive.boolean)
                val reason = wedged["wedgeReason"]!!.jsonPrimitive.content
                assertFalse(reason.contains("without registering"), reason)
                assertTrue(reason.contains("registered"), reason)
                assertTrue(reason.contains("corral avd stop Pixel6AVD"), reason)
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    /**
     * THE GAP: the daemon launched the AVD and it wedged before adb ever listed a serial, so the
     * pool stays empty and no device can carry the wedge flag. The pool-derived CLI path printed
     * nothing while /api/doctor failed; the CLI's derivation now reads the daemon's own layer.
     */
    @Test fun cliDoctorDerivationSurfacesAWedgeWithNoPoolSerial() {
        var t = 1_000_000L
        val launcher = RecordingLauncher()
        withEmulatorApi(emptyList(), launcher = launcher, now = { t }) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                assertEquals(HttpStatusCode.Accepted, c.post("/api/emulators/Pixel6AVD/start").status)
                launcher.running = true
                t += MAX_WAIT_S * 1000   // alive past the deadline, never registered -> wedged

                // the pool cannot know: no serial was ever listed
                assertFalse(c.get("/api/devices").bodyAsText().contains("\"wedged\":true"))
                val lines = emulatorProblems(decodeDoctorResponse(c.get("/api/doctor").bodyAsText()))
                assertEquals(1, lines.size)
                assertTrue(lines.single().contains("Pixel6AVD"), lines.toString())
                assertTrue(lines.single().contains("without registering"), lines.toString())
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    /** A wedge that DOES own a pool serial is still exactly one problem line — no pool/doctor duplicate. */
    @Test fun cliDoctorDerivationReportsAPooledWedgeExactlyOnce() {
        var t = 1_000_000L
        val launcher = RecordingLauncher()
        val pool = mutableListOf<Device>()
        withEmulatorApi(pool, launcher = launcher, now = { t }) { c ->
            val home = createTempDirectory("home")
            Files.createDirectories(home.resolve(".corral"))
            val previous = System.getProperty("user.home")
            System.setProperty("user.home", home.toString())
            try {
                assertEquals(HttpStatusCode.Accepted, c.post("/api/emulators/Pixel6AVD/start").status)
                launcher.running = true
                Files.writeString(home.resolve(".corral/emulator-Pixel6AVD.log"), "INFO | console emulator-5554\n")
                pool.add(Device("emulator-5554", "offline"))
                t += MAX_WAIT_S * 1000

                assertTrue(c.get("/api/devices").bodyAsText().contains("\"wedged\":true"))
                val lines = emulatorProblems(decodeDoctorResponse(c.get("/api/doctor").bodyAsText()))
                assertEquals(1, lines.size)
                assertTrue(lines.single().contains("Pixel6AVD"), lines.toString())
            } finally {
                System.setProperty("user.home", previous)
            }
        }
    }

    @Test fun stopNotRunningIsNoOp() = withEmulatorApi(emptyList()) { c ->
        val r = c.post("/api/emulators/SmallAVD/stop") {
            contentType(ContentType.Application.Json); setBody("{}") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.bodyAsText().contains("\"stopped\":[]"))
        assertFalse(r.bodyAsText().contains("\"terminated\""), r.bodyAsText())
    }

    @Test fun startWithoutBinaryIs502() = withEmulatorApi(emptyList(), binary = false) { c ->
        val r = c.post("/api/emulators/Pixel6AVD/start")
        assertEquals(HttpStatusCode.BadGateway, r.status)
        assertTrue(r.bodyAsText().contains("CORRAL_EMULATOR"))
    }

    @Test fun listWithoutBinaryTeachesInsteadOfEmpty() = withEmulatorApi(emptyList(), binary = false) { c ->
        // a missing binary is 502 + the CORRAL_EMULATOR teaching, never "[]" (the Windows smoke read that lie)
        val r = c.get("/api/emulators")
        assertEquals(HttpStatusCode.BadGateway, r.status)
        assertTrue(r.bodyAsText().contains("CORRAL_EMULATOR"), "body was: ${r.bodyAsText()}")
    }

    @Test fun startWithBrokenBinaryIs502NotUnknown() = withEmulatorApi(
        emptyList(), avds = "", listExit = 3
    ) { c ->
        val r = c.post("/api/emulators/Pixel6AVD/start")
        assertEquals(HttpStatusCode.BadGateway, r.status)
        assertTrue(r.bodyAsText().contains("CORRAL_EMULATOR"))
        assertTrue(!r.bodyAsText().contains("unknown avd"))
    }

    @Test fun startAcceptsASpacedAvdName() = withEmulatorApi(
        emptyList(), avds = "Pixel6AVD\nWide AVD\n"
    ) { c ->
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", createTempDirectory("home").toString())
        try {
            val r = c.post("/api/emulators/Wide%20AVD/start")
            assertEquals(HttpStatusCode.Accepted, r.status, r.bodyAsText())
            assertTrue(r.bodyAsText().contains("\"started\":true"), r.bodyAsText())
        } finally {
            System.setProperty("user.home", previous)
        }
    }

    @Test fun stopAcceptsAFormEncodedSpace() {
        val log = createTempDirectory("emu").resolve("invocations")
        withEmulatorApi(
            listOf(Device("emulator-5554", "device", avd = "Wide AVD", booted = true)), adbLog = log
        ) { c ->
            val r = c.post("/api/emulators/Wide+AVD/stop") {
                contentType(ContentType.Application.Json); setBody("{}") }
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.bodyAsText().contains("\"stopped\":[\"emulator-5554\"]"))
            assertEquals(listOf("-s emulator-5554 emu kill"), Files.readAllLines(log))
        }
    }

    @Test fun startKeepsALiteralPlusInTheAvdName() = withEmulatorApi(
        emptyList(), avds = "a+b\n"
    ) { c ->
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", createTempDirectory("home").toString())
        try {
            val r = c.post("/api/emulators/a%2Bb/start")
            assertEquals(HttpStatusCode.Accepted, r.status)
        } finally {
            System.setProperty("user.home", previous)
        }
    }

    @Test fun wsEventsSendsHelloThenNudges() = testApplication {
        val leases = LeaseManager(testDevices, db = null)
        val eventsScope = CoroutineScope(Job())
        val events = Events(
            { testDevices().map { d -> DeviceStatus(d.serial, leases.snapshot[d.serial]) } },
            { leases.queueSnapshot() },
            eventsScope,
            tickMs = 100,
        )
        corralWithEvents(events, leases)
        events.start()
        delay(500)                                       // let the baseline tick prime before mutating
        try {
            val ws = createClient { install(WebSockets) }
            ws.webSocket("/ws/events") {
                val hello = Json.parseToJsonElement(nextText()).jsonObject
                assertEquals("hello", hello["type"]?.jsonPrimitive?.content)
                assertEquals("devices", hello["resources"]!!.jsonArray.first().jsonPrimitive.content)

                leases.requestClaim(Selector(serial = "dev1"), "me", ttl = 100)
                val changed = Json.parseToJsonElement(nextText()).jsonObject
                assertEquals("state.changed", changed["type"]?.jsonPrimitive?.content)
                assertTrue(changed["resources"]!!.jsonArray.any { it.jsonPrimitive.content == "devices" })

                send(Frame.Text("not a real frame"))
                leases.free("dev1", "me")
                val next = Json.parseToJsonElement(nextText()).jsonObject
                assertEquals("state.changed", next["type"]?.jsonPrimitive?.content)
                assertTrue(next["resources"]!!.jsonArray.any { it.jsonPrimitive.content == "devices" })
            }
        } finally {
            eventsScope.cancel()
        }
    }

    @Test fun wsForeignOriginIsClosed() = testApplication {
        val leases = LeaseManager(testDevices, db = null)
        val events = Events({ emptyList() }, { emptyList() }, CoroutineScope(coroutineContext))
        corralWithEvents(events, leases)

        val ws = createClient { install(WebSockets) }
        val session = ws.webSocketSession("/ws/events") { header(HttpHeaders.Origin, "https://evil.example") }
        val reason: CloseReason? = withTimeout(5000) { session.closeReason.await() }
        assertEquals(CloseReason.Codes.VIOLATED_POLICY, reason?.knownReason)
        assertEquals("corral: local only", reason?.message)
    }

    @Test fun wsIpv6LoopbackOriginIsAccepted() = testApplication {
        val leases = LeaseManager(testDevices, db = null)
        val events = Events({ emptyList() }, { emptyList() }, CoroutineScope(coroutineContext))
        corralWithEvents(events, leases)

        val ws = createClient { install(WebSockets) }
        ws.webSocket("/ws/events", { header(HttpHeaders.Origin, "http://[::1]:3000") }) {
            val hello = Json.parseToJsonElement(nextText()).jsonObject
            assertEquals("hello", hello["type"]?.jsonPrimitive?.content)
        }
    }

    @Test fun wsUnconfiguredEventsIsClosed() = testApplication {
        corral()

        val ws = createClient { install(WebSockets) }
        val session = ws.webSocketSession("/ws/events")
        val reason: CloseReason? = withTimeout(5000) { session.closeReason.await() }
        assertEquals(CloseReason.Codes.VIOLATED_POLICY, reason?.knownReason)
        assertEquals("corral: events not configured", reason?.message)
    }

    // ---- /api/whoami machine identity and machine:admin capability -------------------------

    private val apiRuleToken = "rule-token-aaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val apiMonitorToken = "monitor-token-bbbbbbbbbbbbbbbbbbbbbbbbb"

    private fun apiAccessFile(grants: String? = null): Path {
        val path = createTempDirectory("api-access").resolve("access")
        val lines = buildList {
            add("${AccessFile.RULE_KEY}=$apiRuleToken")
            add("${AccessFile.MONITOR_KEY}=$apiMonitorToken")
            grants?.let { add("${AccessFile.SCREENSHOTS_KEY}=$it") }
        }
        Files.writeString(path, lines.joinToString("\n", postfix = "\n"))
        return path
    }

    private fun fakeProvenance(vararg pairs: Pair<String, String>): BuildProvenance {
        val byPkg = pairs.toMap()
        return BuildProvenance("adb", now = { 1000L }) { argv ->
            val out = byPkg[argv.last()]
            if (out == null) 1 to "error: package not found" else 0 to out
        }
    }

    private suspend fun HttpClient.postInstall(serial: String, body: String, token: String? = null) =
        post("/api/devices/$serial/installs") {
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpClient.getProvenance(serial: String, token: String? = null) =
        get("/api/devices/$serial/build-provenance") {
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }

    // ---- install records and build provenance ---------------------------------------------

    @Test fun installRecordThenProvenanceComputesStatusFromShell() = testApplication {
        val provenance = fakeProvenance(
            "com.example.match" to "versionCode=42 versionName=1.2.3\n",
            "com.example.stale" to "versionCode=41 versionName=1.0.0\n",
        )
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), provenance = provenance))
        }
        val recMatch = """{"packageName":"com.example.match","versionName":"1.2.3","versionCode":"42","installedAt":5,"owner":"agent-a"}"""
        val recStale = """{"packageName":"com.example.stale","versionName":"1.3.0","versionCode":"43","installedAt":6,"owner":"agent-b"}"""
        val post1 = client.postInstall("dev1", recMatch)
        assertEquals(HttpStatusCode.OK, post1.status, post1.bodyAsText())
        assertEquals("""{"recorded":true}""", post1.bodyAsText())
        assertEquals(HttpStatusCode.OK, client.postInstall("dev1", recStale).status)

        val r = client.getProvenance("dev1")
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        val body = Json.decodeFromString<BuildProvenanceResponse>(r.bodyAsText())
        assertEquals("dev1", body.serial)
        assertEquals(1000L, body.checkedAt)
        assertTrue(body.stale)
        assertEquals(2, body.trackedPackages)
        val match = body.packages.single { it.packageName == "com.example.match" }
        assertEquals("match", match.status)
        assertEquals("42", match.installedVersionCode)
        assertEquals("1.2.3", match.installedVersionName)
        assertEquals("agent-a", match.expected?.owner)
        assertEquals(5L, match.expected?.installedAt)
        val stale = body.packages.single { it.packageName == "com.example.stale" }
        assertEquals("stale", stale.status)
        assertEquals("41", stale.installedVersionCode)
        assertEquals("1.0.0", stale.installedVersionName)
        assertEquals("agent-b", stale.expected?.owner)

        val unknown = Json.decodeFromString<BuildProvenanceResponse>(client.getProvenance("dev9").bodyAsText())
        assertEquals(0, unknown.trackedPackages)
        assertFalse(unknown.stale)
    }

    @Test fun provenanceAndInstallsRequireScreenshotGrantForMonitor() = testApplication {
        val access = AccessControl(apiAccessFile(), apiWhitelistDir())
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                access = access, provenance = fakeProvenance()))
        }
        val body = """{"packageName":"com.example.app","versionCode":"1","installedAt":1,"owner":"agent-a"}"""
        val prov = client.getProvenance("dev1", apiMonitorToken)
        assertEquals(HttpStatusCode.Forbidden, prov.status, prov.bodyAsText())
        assertContains(prov.bodyAsText(), "screenshot:read")
        val post = client.postInstall("dev1", body, apiMonitorToken)
        assertEquals(HttpStatusCode.Forbidden, post.status, post.bodyAsText())
        assertContains(post.bodyAsText(), "lease:write")
        // the refused install recorded nothing
        val after = Json.decodeFromString<BuildProvenanceResponse>(client.getProvenance("dev1", apiRuleToken).bodyAsText())
        assertEquals(0, after.trackedPackages)
    }

    @Test fun grantedMonitorReadsProvenanceButCannotPostInstalls() = testApplication {
        val access = AccessControl(apiAccessFile(grants = "dev1"), apiWhitelistDir())
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                access = access, provenance = fakeProvenance()))
        }
        val ok = client.getProvenance("dev1", apiMonitorToken)
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        assertEquals(0, Json.decodeFromString<BuildProvenanceResponse>(ok.bodyAsText()).trackedPackages)
        assertEquals(HttpStatusCode.Forbidden, client.getProvenance("dev2", apiMonitorToken).status)

        val body = """{"packageName":"com.example.app","versionCode":"1","installedAt":1,"owner":"agent-a"}"""
        val post = client.postInstall("dev1", body, apiMonitorToken)
        assertEquals(HttpStatusCode.Forbidden, post.status, post.bodyAsText())
        assertContains(post.bodyAsText(), "lease:write")
    }

    @Test fun provenanceAndInstallsAre401WithoutBearerInTokenMode() = testApplication {
        val access = AccessControl(apiAccessFile(), apiWhitelistDir())
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                access = access, provenance = fakeProvenance()))
        }
        val get = client.getProvenance("dev1")
        assertEquals(HttpStatusCode.Unauthorized, get.status)
        assertEquals(MISSING_TOKEN_BODY, get.bodyAsText())
        val post = client.postInstall("dev1",
            """{"packageName":"com.example.app","versionCode":"1","installedAt":1,"owner":"agent-a"}""")
        assertEquals(HttpStatusCode.Unauthorized, post.status)
        assertEquals(MISSING_TOKEN_BODY, post.bodyAsText())
    }

    @Test fun installValidationRejectsBlankControlCharsAndMalformedWithoutRecording() = testApplication {
        val provenance = fakeProvenance()
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), provenance = provenance))
        }
        for (body in listOf(
            """{"packageName":"   ","versionCode":"1","installedAt":1,"owner":"agent-a"}""",
            """{"packageName":"","versionCode":"1","installedAt":1,"owner":"agent-a"}""",
            """{"packageName":"com.example.app","owner":"bad\u0000owner","installedAt":1}""",
            """{"packageName":"com.example.app","apk":"bad\npath","installedAt":1,"owner":"agent-a"}""",
            """{"packageName":"com.example.app","versionName":"1.0","installedAt":1,"owner":"o\u007f"}""",
            """{"not json"""",
        )) {
            val r = client.postInstall("dev1", body)
            assertEquals(HttpStatusCode.BadRequest, r.status, "expected 400 for $body -> ${r.bodyAsText()}")
        }
        assertEquals(emptyList(), provenance.expected("dev1"))
        val prov = Json.decodeFromString<BuildProvenanceResponse>(client.getProvenance("dev1").bodyAsText())
        assertEquals(0, prov.trackedPackages)
    }

    @Test fun demoAnswersEmptyProvenanceAnd409OnInstalls() = testApplication {
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                demo = true, provenance = null))
        }
        val r = client.getProvenance("dev1")
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        val body = Json.decodeFromString<BuildProvenanceResponse>(r.bodyAsText())
        assertEquals(0, body.trackedPackages)
        assertEquals(emptyList(), body.packages)
        assertFalse(body.stale)
        val post = client.postInstall("dev1",
            """{"packageName":"com.example.app","versionCode":"1","installedAt":1,"owner":"agent-a"}""")
        assertEquals(HttpStatusCode.Conflict, post.status, post.bodyAsText())
        assertEquals("corral: install records are not available in demo", post.bodyAsText())
    }

    @Test fun unknownMethodsOnProvenanceRoutesStayDeniedByDefault() = testApplication {
        val access = AccessControl(apiAccessFile(), apiWhitelistDir())
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                access = access, provenance = fakeProvenance()))
        }
        val body = """{"packageName":"com.example.app","versionCode":"1","installedAt":1,"owner":"agent-a"}"""
        val cases = listOf(
            client.ruleGet("/api/devices/dev1/installs"),
            client.ruleDelete("/api/devices/dev1/installs"),
            client.put("/api/devices/dev1/build-provenance") {
                header(HttpHeaders.Authorization, "Bearer $apiRuleToken")
                contentType(ContentType.Application.Json)
                setBody(body)
            },
            client.rulePost("/api/devices/dev1/build-provenance", body),
        )
        for (r in cases) {
            assertEquals(HttpStatusCode.Forbidden, r.status, r.bodyAsText())
            assertContains(r.bodyAsText(), "unknown route")
        }
    }

    private fun apiWhitelistDir(): Path = createTempDirectory("api-whitelist").resolve("whitelist.d")

    @Test fun legacyLocalWhoamiIsRuleWithNullMachineAndMachineAdmin() = withApi { c ->
        val r = c.get("/api/whoami")
        assertEquals(HttpStatusCode.OK, r.status)
        val raw = Json.parseToJsonElement(r.bodyAsText()).jsonObject
        assertEquals("rule", raw["role"]!!.jsonPrimitive.content)
        assertTrue("machine" in raw, "whoami wire must carry machine: ${r.bodyAsText()}")
        assertEquals(JsonNull, raw["machine"])
        val caps = raw["capabilities"]!!.jsonObject
        assertEquals(true, caps["machine:admin"]!!.jsonPrimitive.boolean)
        assertEquals(true, caps["config:write"]!!.jsonPrimitive.boolean)
    }

    @Test fun bearerWhoamiHasNullMachineAndRoleCapabilities() = testApplication {
        val access = AccessControl(apiAccessFile(), apiWhitelistDir())
        application { corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), access = access)) }

        val ruleRes = client.get("/api/whoami") { header(HttpHeaders.Authorization, "Bearer $apiRuleToken") }
        assertEquals(HttpStatusCode.OK, ruleRes.status)
        val ruleRaw = Json.parseToJsonElement(ruleRes.bodyAsText()).jsonObject
        assertEquals("rule", ruleRaw["role"]!!.jsonPrimitive.content)
        assertTrue("machine" in ruleRaw, "whoami wire must carry machine: ${ruleRes.bodyAsText()}")
        assertEquals(JsonNull, ruleRaw["machine"])
        val ruleCaps = ruleRaw["capabilities"]!!.jsonObject
        assertEquals(true, ruleCaps["machine:admin"]!!.jsonPrimitive.boolean)
        assertEquals(true, ruleCaps["config:write"]!!.jsonPrimitive.boolean)

        val monRes = client.get("/api/whoami") { header(HttpHeaders.Authorization, "Bearer $apiMonitorToken") }
        assertEquals(HttpStatusCode.OK, monRes.status)
        val monRaw = Json.parseToJsonElement(monRes.bodyAsText()).jsonObject
        assertEquals("monitor", monRaw["role"]!!.jsonPrimitive.content)
        assertTrue("machine" in monRaw, "whoami wire must carry machine: ${monRes.bodyAsText()}")
        assertEquals(JsonNull, monRaw["machine"])
        val monCaps = monRaw["capabilities"]!!.jsonObject
        assertEquals(false, monCaps["machine:admin"]!!.jsonPrimitive.boolean)
        assertEquals(true, monCaps["pool:read"]!!.jsonPrimitive.boolean)
    }

    @Test fun whitelistedMachineWhoamiCarriesItsNameRoleAndCapabilities() = testApplication {
        val wl = apiWhitelistDir()
        Whitelist.write(wl, MachineEntry(name = "desk-rule", ip = "100.64.0.10", role = DaemonRole.RULE))
        Whitelist.write(wl, MachineEntry(name = "desk-monitor", ip = "100.64.0.11", role = DaemonRole.MONITOR))
        var source: String? = "100.64.0.10"
        val access = AccessControl(apiAccessFile(), wl, sourceAddressOf = { source })
        application { corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), access = access)) }

        val ruleRes = client.get("/api/whoami")
        assertEquals(HttpStatusCode.OK, ruleRes.status)
        val ruleRaw = Json.parseToJsonElement(ruleRes.bodyAsText()).jsonObject
        assertEquals("rule", ruleRaw["role"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("desk-rule"), ruleRaw["machine"])
        assertEquals(true, ruleRaw["capabilities"]!!.jsonObject["machine:admin"]!!.jsonPrimitive.boolean)

        source = "100.64.0.11"
        val monRes = client.get("/api/whoami")
        assertEquals(HttpStatusCode.OK, monRes.status)
        val monRaw = Json.parseToJsonElement(monRes.bodyAsText()).jsonObject
        assertEquals("monitor", monRaw["role"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("desk-monitor"), monRaw["machine"])
        assertEquals(false, monRaw["capabilities"]!!.jsonObject["machine:admin"]!!.jsonPrimitive.boolean)

        // a valid bearer wins over the whitelisted source and stays machine-less
        source = "100.64.0.10"
        val bearerRes = client.get("/api/whoami") { header(HttpHeaders.Authorization, "Bearer $apiRuleToken") }
        assertEquals(HttpStatusCode.OK, bearerRes.status)
        val bearerRaw = Json.parseToJsonElement(bearerRes.bodyAsText()).jsonObject
        assertEquals("rule", bearerRaw["role"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, bearerRaw["machine"])
    }

    @Test fun whoamiResponseDecodesLegacyPayloadsWithoutMachine() {
        val legacy = Json.decodeFromString<WhoamiResponse>(
            """{"role":"monitor","capabilities":{"pool:read":true}}""")
        assertEquals("monitor", legacy.role)
        assertEquals(mapOf("pool:read" to true), legacy.capabilities)
        assertNull(legacy.machine)
        assertNull(WhoamiResponse("rule", emptyMap()).machine)
    }

    // ---- /api/machines rule-only management API ------------------------------------------

    private fun ApplicationTestBuilder.machinesApp(
        wl: Path,
        source: () -> String? = { null },
        demo: Boolean = false,
        enrollment: Enrollment = Enrollment(),
    ): AccessControl? {
        val access = if (demo) null else AccessControl(apiAccessFile(), wl, sourceAddressOf = { source() })
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                demo = demo, access = access, whitelistDir = wl, enrollment = enrollment))
        }
        return access
    }

    private suspend fun HttpClient.ruleGet(path: String) =
        get(path) { header(HttpHeaders.Authorization, "Bearer $apiRuleToken") }

    private suspend fun HttpClient.rulePost(path: String, body: String = "{}") =
        post(path) {
            header(HttpHeaders.Authorization, "Bearer $apiRuleToken")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpClient.ruleDelete(path: String) =
        delete(path) { header(HttpHeaders.Authorization, "Bearer $apiRuleToken") }

    @Test fun machinesListStartsEmpty() = testApplication {
        val wl = apiWhitelistDir()
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null), whitelistDir = wl))
        }
        val r = client.get("/api/machines")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("[]", r.bodyAsText())
    }

    @Test fun machinesListIsSortedByName() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"zeta","ip":"100.64.0.31"}""").status)
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"alpha","ip":"100.64.0.32"}""").status)
        val r = client.ruleGet("/api/machines")
        assertEquals(HttpStatusCode.OK, r.status)
        val names = Json.parseToJsonElement(r.bodyAsText()).jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("alpha", "zeta"), names)
    }

    @Test fun machinesCreateDefaultsToMonitorAndNormalizesIp() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        val r = client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"FD7A:115C:A1E0:0:0:0:0:1","note":"desk box","extra":"ignored"}""")
        assertEquals(HttpStatusCode.Created, r.status)
        val m = Json.parseToJsonElement(r.bodyAsText()).jsonObject
        val expectedIp = Whitelist.normalizeIp("FD7A:115C:A1E0:0:0:0:0:1")!!
        assertEquals("desk-1", m["name"]!!.jsonPrimitive.content)
        assertEquals(expectedIp, m["ip"]!!.jsonPrimitive.content)
        assertEquals("monitor", m["role"]!!.jsonPrimitive.content)
        assertEquals(true, m["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("desk box", m["note"]!!.jsonPrimitive.content)
        val created = m["created"]!!.jsonPrimitive.content
        assertTrue(created.endsWith("Z") && created.contains("T"), "created must be ISO-8601 UTC: $created")

        val file = wl.resolve("desk-1")
        assertTrue(Files.isRegularFile(file), "entry file must exist at $file")
        val text = Files.readString(file)
        for (key in listOf(Whitelist.NAME_KEY, Whitelist.IP_KEY, Whitelist.ROLE_KEY, Whitelist.ENABLED_KEY))
            assertContains(text, "$key=")
        assertContains(text, "${Whitelist.IP_KEY}=$expectedIp")
        val stored = Whitelist.load(wl).getValue("desk-1")
        assertEquals(expectedIp, stored.ip)
        assertEquals(DaemonRole.MONITOR, stored.role)
        assertTrue(stored.enabled)
    }

    @Test fun machinesCreateAcceptsRuleRole() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        val r = client.rulePost("/api/machines", """{"name":"desk-rule","ip":"100.64.0.33","role":"rule"}""")
        assertEquals(HttpStatusCode.Created, r.status)
        val m = Json.parseToJsonElement(r.bodyAsText()).jsonObject
        assertEquals("rule", m["role"]!!.jsonPrimitive.content)
        assertEquals(DaemonRole.RULE, Whitelist.load(wl).getValue("desk-rule").role)
        assertContains(Files.readString(wl.resolve("desk-rule")), "${Whitelist.ROLE_KEY}=rule")
    }

    @Test fun machinesCreateRejectsInvalidInputWithoutWriting() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        val badBodies = listOf(
            """{"ip":"100.64.0.5"}""",
            """{"name":"","ip":"100.64.0.5"}""",
            """{"name":"../escape","ip":"100.64.0.5"}""",
            """{"name":"Desk","ip":"100.64.0.5"}""",
            """{"name":"desk-1"}""",
            """{"name":"desk-1","ip":"example.com"}""",
            """{"name":"desk-1","ip":"300.1.1.1"}""",
            """{"name":"desk-1","ip":"100.64.0.5","role":"admin"}""",
            """{"name":"desk-1","ip":"100.64.0.5","role":"RULE"}""",
            """{"name":"desk-1","ip":"100.64.0.5","note":"bad\nnote"}""",
        )
        for (body in badBodies) {
            val r = client.rulePost("/api/machines", body)
            assertEquals(HttpStatusCode.BadRequest, r.status, "expected 400 for $body -> ${r.bodyAsText()}")
        }
        assertFalse(Files.exists(wl.resolve("desk-1")), "invalid create must not write an entry file")
        assertFalse(Files.exists(wl), "invalid create must not create the whitelist directory")
        assertTrue(Whitelist.load(wl).isEmpty())
    }

    @Test fun machinesCreateDuplicateIs409AndPreservesExisting() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.5","role":"rule"}""").status)
        val dup = client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.6","role":"monitor"}""")
        assertEquals(HttpStatusCode.Conflict, dup.status)
        val kept = Whitelist.load(wl).getValue("desk-1")
        assertEquals("100.64.0.5", kept.ip)
        assertEquals(DaemonRole.RULE, kept.role)
    }

    @Test fun machinesDisableUpdateRevokesSourceWith401() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = null
        machinesApp(wl, source = { source })
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"desk-rule","ip":"100.64.0.20","role":"rule"}""").status)
        source = "100.64.0.20"
        assertEquals(HttpStatusCode.OK, client.get("/api/machines").status)

        val upd = client.rulePost("/api/machines/desk-rule", """{"enabled":false}""")
        assertEquals(HttpStatusCode.OK, upd.status)
        val m = Json.parseToJsonElement(upd.bodyAsText()).jsonObject
        assertEquals(false, m["enabled"]!!.jsonPrimitive.boolean)
        assertFalse(Whitelist.load(wl).getValue("desk-rule").enabled)

        val after = client.get("/api/machines")
        assertEquals(HttpStatusCode.Unauthorized, after.status)
        assertEquals(MISSING_TOKEN_BODY, after.bodyAsText())
    }

    @Test fun machinesDeleteRemovesEntryAndRevokesSource() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = null
        machinesApp(wl, source = { source })
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"desk-rule","ip":"100.64.0.21","role":"rule"}""").status)
        source = "100.64.0.21"
        assertEquals(HttpStatusCode.OK, client.get("/api/machines").status)

        val del = client.ruleDelete("/api/machines/desk-rule")
        assertEquals(HttpStatusCode.OK, del.status)
        val raw = Json.parseToJsonElement(del.bodyAsText()).jsonObject
        assertEquals(true, raw["removed"]!!.jsonPrimitive.boolean)
        assertFalse(Files.exists(wl.resolve("desk-rule")))

        val after = client.get("/api/machines")
        assertEquals(HttpStatusCode.Unauthorized, after.status)
    }

    @Test fun machinesUpdateIgnoresNameIpAndUnknownFieldsAndDecodesPath() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.22"}""").status)
        val r = client.rulePost("/api/machines/desk%2D1",
            """{"name":"hijack","ip":"100.64.0.99","role":"rule","note":"moved","enabled":false,"unknown":42}""")
        assertEquals(HttpStatusCode.OK, r.status)
        val m = Json.parseToJsonElement(r.bodyAsText()).jsonObject
        assertEquals("desk-1", m["name"]!!.jsonPrimitive.content)
        assertEquals("100.64.0.22", m["ip"]!!.jsonPrimitive.content)
        assertEquals("rule", m["role"]!!.jsonPrimitive.content)
        assertEquals("moved", m["note"]!!.jsonPrimitive.content)
        assertEquals(false, m["enabled"]!!.jsonPrimitive.boolean)
        assertFalse(Files.exists(wl.resolve("hijack")))
        val stored = Whitelist.load(wl).getValue("desk-1")
        assertEquals("100.64.0.22", stored.ip)
        assertEquals(DaemonRole.RULE, stored.role)
        assertEquals("moved", stored.note)
    }

    @Test fun machinesUpdateRejectsInvalidFieldsAnd404sUnknown() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        assertEquals(HttpStatusCode.NotFound,
            client.rulePost("/api/machines/ghost", """{"enabled":false}""").status)
        assertEquals(HttpStatusCode.NotFound, client.ruleDelete("/api/machines/ghost").status)

        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.23"}""").status)
        for (body in listOf(
            """{"role":"admin"}""",
            """{"role":"RULE"}""",
            """{"note":"bad\nnote"}""",
            """{"note":"bad\u0000note"}""",
        )) {
            val r = client.rulePost("/api/machines/desk-1", body)
            assertEquals(HttpStatusCode.BadRequest, r.status, "expected 400 for $body -> ${r.bodyAsText()}")
        }
        val stored = Whitelist.load(wl).getValue("desk-1")
        assertEquals(DaemonRole.MONITOR, stored.role)
        assertEquals("", stored.note)
        assertEquals("100.64.0.23", stored.ip)
    }

    @Test fun machinesCreateRejectsAmbiguousNotesAndTrimsPaddedOnes() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        for (note in listOf("rack #3", "\"desk\"", "'desk'")) {
            val r = client.rulePost("/api/machines",
                """{"name":"desk-bad","ip":"100.64.0.40","note":${jsonStr(note)}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status, "note=$note -> ${r.bodyAsText()}")
        }
        assertFalse(Files.exists(wl.resolve("desk-bad")), "invalid note must not write an entry file")
        assertFalse(Files.exists(wl), "invalid note must not create the whitelist directory")
        assertTrue(Whitelist.load(wl).isEmpty())

        val created = client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.41","note":"  desk  "}""")
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val m = Json.parseToJsonElement(created.bodyAsText()).jsonObject
        assertEquals("desk", m["note"]!!.jsonPrimitive.content)
        assertEquals("desk", Whitelist.load(wl).getValue("desk-1").note)
        val listed = client.ruleGet("/api/machines")
        assertEquals(HttpStatusCode.OK, listed.status)
        val got = Json.parseToJsonElement(listed.bodyAsText()).jsonArray
            .map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "desk-1" }
        assertEquals("desk", got["note"]!!.jsonPrimitive.content)
    }

    @Test fun machinesCreateRoundTripsNoteWithInnerSpacesAndQuotes() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        val note = "desk A \"left\""
        val created = client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.42","note":${jsonStr(note)}}""")
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val m = Json.parseToJsonElement(created.bodyAsText()).jsonObject
        assertEquals(note, m["note"]!!.jsonPrimitive.content)
        assertEquals(note, Whitelist.load(wl).getValue("desk-1").note)
        val listed = client.ruleGet("/api/machines")
        assertEquals(HttpStatusCode.OK, listed.status)
        val got = Json.parseToJsonElement(listed.bodyAsText()).jsonArray
            .map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "desk-1" }
        assertEquals(note, got["note"]!!.jsonPrimitive.content)
    }

    @Test fun machinesUpdateRejectsAmbiguousNotesAndTrimsPaddedOnes() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.43","note":"initial"}""").status)
        for (note in listOf("rack #3", "\"desk\"", "'desk'")) {
            val r = client.rulePost("/api/machines/desk-1", """{"note":${jsonStr(note)}}""")
            assertEquals(HttpStatusCode.BadRequest, r.status, "note=$note -> ${r.bodyAsText()}")
        }
        assertEquals("initial", Whitelist.load(wl).getValue("desk-1").note)

        val updated = client.rulePost("/api/machines/desk-1", """{"note":"  desk  "}""")
        assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
        val m = Json.parseToJsonElement(updated.bodyAsText()).jsonObject
        assertEquals("desk", m["note"]!!.jsonPrimitive.content)
        assertEquals("desk", Whitelist.load(wl).getValue("desk-1").note)
        val listed = client.ruleGet("/api/machines")
        val got = Json.parseToJsonElement(listed.bodyAsText()).jsonArray
            .map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "desk-1" }
        assertEquals("desk", got["note"]!!.jsonPrimitive.content)
    }

    @Test fun machinesRoutesForbidMonitorToken() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"desk-1","ip":"100.64.0.24"}""").status)
        suspend fun io.ktor.client.statement.HttpResponse.assertMonitorForbidden() {
            assertEquals(HttpStatusCode.Forbidden, status, bodyAsText())
            assertContains(bodyAsText(), "machine:admin")
        }
        client.get("/api/machines") {
            header(HttpHeaders.Authorization, "Bearer $apiMonitorToken")
        }.assertMonitorForbidden()
        client.post("/api/machines") {
            header(HttpHeaders.Authorization, "Bearer $apiMonitorToken")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"x","ip":"100.64.0.25"}""")
        }.assertMonitorForbidden()
        client.post("/api/machines/desk-1") {
            header(HttpHeaders.Authorization, "Bearer $apiMonitorToken")
            contentType(ContentType.Application.Json)
            setBody("""{"enabled":false}""")
        }.assertMonitorForbidden()
        client.delete("/api/machines/desk-1") {
            header(HttpHeaders.Authorization, "Bearer $apiMonitorToken")
        }.assertMonitorForbidden()
        assertEquals(setOf("desk-1"), Whitelist.load(wl).keys)
        assertTrue(Whitelist.load(wl).getValue("desk-1").enabled)
    }

    @Test fun machinesUnknownRouteShapesStayDenied() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl)
        val cases = listOf(
            client.ruleGet("/api/machines/a/b"),
            client.rulePost("/api/machines/a/b", """{"enabled":false}"""),
            client.ruleGet("/api/machines/desk-1"),
            client.rulePost("/api/machines/desk-1/enable", """{}"""),
            client.put("/api/machines") {
                header(HttpHeaders.Authorization, "Bearer $apiRuleToken")
                contentType(ContentType.Application.Json)
                setBody("""{"name":"x","ip":"100.64.0.25"}""")
            },
            client.ruleDelete("/api/machines"),
        )
        for (r in cases) {
            assertEquals(HttpStatusCode.Forbidden, r.status, r.bodyAsText())
            assertContains(r.bodyAsText(), "unknown route")
        }
    }

    @Test fun machinesRoutesRefuseInDemoModeWith409() = testApplication {
        val wl = apiWhitelistDir()
        machinesApp(wl, demo = true)
        val expected = "corral: machine management is not available in demo"
        val responses = listOf(
            client.get("/api/machines"),
            client.post("/api/machines") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"desk-1","ip":"100.64.0.26"}""")
            },
            client.post("/api/machines/desk-1") {
                contentType(ContentType.Application.Json)
                setBody("""{"enabled":false}""")
            },
            client.delete("/api/machines/desk-1"),
        )
        for (r in responses) {
            assertEquals(HttpStatusCode.Conflict, r.status, r.bodyAsText())
            assertEquals(expected, r.bodyAsText())
        }
        assertFalse(Files.exists(wl.resolve("desk-1")))
    }

    // ---- /api/enroll credential-free enrollment routes -------------------------------------

    private val forbiddenSecretFieldNames = setOf("token", "otp", "credential", "secret")

    private suspend fun HttpClient.enrollPost(
        path: String,
        body: String? = null,
        ct: ContentType? = ContentType.Application.Json,
        bearer: String? = null,
        origin: String? = null,
        xff: String? = null,
    ): HttpResponse = post(path) {
        bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        origin?.let { header(HttpHeaders.Origin, it) }
        xff?.let { header("X-Forwarded-For", it) }
        if (ct != null) contentType(ct)
        if (body != null) setBody(body)
    }

    private suspend fun HttpClient.enrollGet(path: String, bearer: String? = null): HttpResponse =
        get(path) { bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") } }

    private fun assertNoSecretFields(body: String) {
        assertFalse(body.contains(apiRuleToken), "response leaked the rule fixture bearer: $body")
        assertFalse(body.contains(apiMonitorToken), "response leaked the monitor fixture bearer: $body")
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> for ((k, v) in node) {
                    assertFalse(k.lowercase() in forbiddenSecretFieldNames, "forbidden key '$k' in $body")
                    walk(v)
                }
                is JsonArray -> node.forEach { walk(it) }
                else -> Unit
            }
        }
        val trimmed = body.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) walk(Json.parseToJsonElement(trimmed))
        for (key in forbiddenSecretFieldNames) {
            assertFalse(body.contains("\"$key\"", ignoreCase = true), "forbidden field \"$key\" in $body")
        }
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
    private fun JsonObject.strOrNull(key: String): String? =
        get(key)?.takeIf { it != JsonNull }?.jsonPrimitive?.content

    @Test fun enrollmentTokenlessCreateIs201WhileListApproveRejectRequireMachineAdmin() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = "100.64.0.100"
        machinesApp(wl, source = { source })

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/whoami").status)
        val create = client.enrollPost(
            "/api/enroll/requests",
            """{"name":"desk-1","hostname":"desk-1.lan","role":"monitor","note":"front desk","token":"echo-me-not"}""",
            xff = "203.0.113.250",
        )
        assertEquals(HttpStatusCode.Created, create.status, create.bodyAsText())
        assertNoSecretFields(create.bodyAsText())
        assertFalse(create.bodyAsText().contains("echo-me-not"), "unknown request fields must never echo")
        val createdObj = Json.parseToJsonElement(create.bodyAsText()).jsonObject
        val id = createdObj.str("requestId")
        assertTrue(id.matches(Regex("[0-9a-f]{32}")), "requestId must be 32 lowercase hex chars: $id")
        assertEquals("pending", createdObj.str("status"))
        assertTrue(createdObj.str("pendingExpiresAt").endsWith("Z"))
        assertTrue(Instant.parse(createdObj.str("pendingExpiresAt")).isAfter(Instant.now()))

        for (r in listOf(
            client.enrollGet("/api/enroll/requests"),
            client.enrollPost("/api/enroll/requests/$id/approve", "{}"),
            client.enrollPost("/api/enroll/requests/$id/approve", null, ct = null),
            client.enrollPost("/api/enroll/requests/$id/reject", "{}"),
            client.enrollPost("/api/enroll/requests/$id/reject", null, ct = null),
        )) {
            assertEquals(HttpStatusCode.Unauthorized, r.status, r.bodyAsText())
            assertEquals(MISSING_TOKEN_BODY, r.bodyAsText())
            assertNoSecretFields(r.bodyAsText())
        }

        for (r in listOf(
            client.enrollGet("/api/enroll/requests", apiMonitorToken),
            client.enrollPost("/api/enroll/requests/$id/approve", "{}", bearer = apiMonitorToken),
            client.enrollPost("/api/enroll/requests/$id/approve", null, ct = null, bearer = apiMonitorToken),
            client.enrollPost("/api/enroll/requests/$id/reject", "{}", bearer = apiMonitorToken),
            client.enrollPost("/api/enroll/requests/$id/reject", null, ct = null, bearer = apiMonitorToken),
        )) {
            assertEquals(HttpStatusCode.Forbidden, r.status, r.bodyAsText())
            assertContains(r.bodyAsText(), "machine:admin")
            assertNoSecretFields(r.bodyAsText())
        }

        val listed = client.enrollGet("/api/enroll/requests", apiRuleToken)
        assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
        assertNoSecretFields(listed.bodyAsText())
        assertEquals(1, Json.parseToJsonElement(listed.bodyAsText()).jsonArray.size)

        val poll = client.enrollGet("/api/enroll/requests/$id")
        assertEquals(HttpStatusCode.OK, poll.status)
        assertEquals("pending", Json.parseToJsonElement(poll.bodyAsText()).jsonObject.str("status"))
        assertTrue(Whitelist.load(wl).isEmpty(), "monitor/tokenless refusals must not approve anything")

        // The request ID is an opaque handle, never a bearer credential for any daemon route.
        assertEquals(HttpStatusCode.Unauthorized, client.enrollGet("/api/devices", id).status)
        assertEquals(HttpStatusCode.Unauthorized, client.enrollGet("/api/enroll/requests", id).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/whoami") {
            header(HttpHeaders.Authorization, "Bearer $id")
        }.status)
    }

    @Test fun enrollmentRequestedRuleApprovesWithEmptyObjectAsMonitorWithSocketIdentity() = testApplication {
        val wl = apiWhitelistDir()
        val start = 1_700_000_000_000L
        var clock = start
        val enrollment = Enrollment(now = { clock })
        var source: String? = "100.64.0.101"
        machinesApp(wl, source = { source }, enrollment = enrollment)

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/whoami").status)
        val create = client.enrollPost(
            "/api/enroll/requests",
            """{"name":"desk-a","hostname":"desk-a.lan","role":"rule","note":"shop fitter","ip":"203.0.113.66"}""",
            xff = "198.51.100.99",
        )
        assertEquals(HttpStatusCode.Created, create.status, create.bodyAsText())
        val created = Json.parseToJsonElement(create.bodyAsText()).jsonObject
        val id = created.str("requestId")
        assertEquals("pending", created.str("status"))
        assertEquals(Instant.ofEpochMilli(start + Enrollment.PENDING_TTL_MS).toString(),
            created.str("pendingExpiresAt"))

        clock = start + 65_000L
        val listed = client.enrollGet("/api/enroll/requests", apiRuleToken)
        assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
        assertFalse(listed.bodyAsText().contains("203.0.113.66"), "body ip must never be used or stored")
        assertFalse(listed.bodyAsText().contains("198.51.100.99"), "X-Forwarded-For must never be used or stored")
        val rows = Json.parseToJsonElement(listed.bodyAsText()).jsonArray.map { it.jsonObject }
        assertEquals(1, rows.size)
        val card = rows.single()
        assertEquals(id, card.str("requestId"))
        assertEquals("desk-a", card.str("name"))
        assertEquals("desk-a.lan", card.str("hostname"))
        assertEquals("rule", card.str("role"), "list row role is the requested role")
        assertEquals("shop fitter", card.str("note"))
        assertEquals("100.64.0.101", card.str("sourceIp"))
        assertEquals(65L, card.str("ageSeconds").toLong())
        assertEquals(Instant.ofEpochMilli(start + Enrollment.PENDING_TTL_MS).toString(),
            card.str("pendingExpiresAt"))
        assertNoSecretFields(listed.bodyAsText())

        // clock skew never produces a negative age
        clock = start - 10_000L
        val skewed = client.enrollGet("/api/enroll/requests", apiRuleToken)
        assertEquals(0L, Json.parseToJsonElement(skewed.bodyAsText()).jsonArray[0]
            .jsonObject.str("ageSeconds").toLong())
        clock = start + 65_000L

        val approve = client.enrollPost("/api/enroll/requests/$id/approve", "{}", bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, approve.status, approve.bodyAsText())
        assertEquals("""{"status":"approved","name":"desk-a","role":"monitor"}""", approve.bodyAsText())
        assertNoSecretFields(approve.bodyAsText())

        assertTrue(Files.exists(wl.resolve("desk-a")), "approval must write the whitelist file")
        val stored = Whitelist.load(wl).getValue("desk-a")
        assertEquals("desk-a", stored.name)
        assertEquals("100.64.0.101", stored.ip)
        assertEquals(DaemonRole.MONITOR, stored.role, "empty {} approval defaults to monitor even for rule")
        assertTrue(stored.enabled)
        assertEquals("desk-a.lan", stored.hostname)
        assertEquals("shop fitter", stored.note)
        assertTrue(stored.created.endsWith("Z") && Instant.parse(stored.created).toEpochMilli() > 0)
        val fileText = Files.readString(wl.resolve("desk-a"))
        assertFalse(fileText.contains("203.0.113.66") || fileText.contains("198.51.100.99"))
        assertEquals(Instant.ofEpochMilli(clock).epochSecond, Instant.parse(stored.created).epochSecond)

        // Public poll works even with no source principal at all.
        source = null
        val poll = client.enrollGet("/api/enroll/requests/$id")
        assertEquals(HttpStatusCode.OK, poll.status, poll.bodyAsText())
        assertEquals("""{"status":"approved","name":"desk-a","role":"monitor"}""", poll.bodyAsText())
        assertNoSecretFields(poll.bodyAsText())

        // The approved socket source now authenticates as the new monitor machine.
        source = "100.64.0.101"
        val who = client.get("/api/whoami")
        assertEquals(HttpStatusCode.OK, who.status, who.bodyAsText())
        val whoObj = Json.parseToJsonElement(who.bodyAsText()).jsonObject
        assertEquals("monitor", whoObj.str("role"))
        assertEquals("desk-a", whoObj.str("machine"))
    }

    @Test fun enrollmentExplicitRuleApprovalCreatesRuleAndEmptyBodiesDefaultToMonitor() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = "100.64.0.102"
        machinesApp(wl, source = { source })

        suspend fun createReq(name: String, role: String?, octet: Int): String {
            source = "100.64.0.$octet"
            val rolePart = role?.let { ""","role":${jsonStr(it)}""" } ?: ""
            val r = client.enrollPost("/api/enroll/requests",
                """{"name":${jsonStr(name)},"hostname":"${name}.lan"$rolePart}""")
            assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
            return Json.parseToJsonElement(r.bodyAsText()).jsonObject.str("requestId")
        }

        // Requested monitor, explicitly approved as rule -> RULE entry and rule principal.
        val ruleId = createReq("desk-r", "monitor", 161)
        val ruleApprove = client.enrollPost("/api/enroll/requests/$ruleId/approve", """{"role":"rule"}""",
            bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, ruleApprove.status, ruleApprove.bodyAsText())
        assertEquals("""{"status":"approved","name":"desk-r","role":"rule"}""", ruleApprove.bodyAsText())
        assertEquals(DaemonRole.RULE, Whitelist.load(wl).getValue("desk-r").role)
        val rulePoll = client.enrollGet("/api/enroll/requests/$ruleId")
        assertEquals("""{"status":"approved","name":"desk-r","role":"rule"}""", rulePoll.bodyAsText())

        source = "100.64.0.161"
        val who = client.get("/api/whoami")
        assertEquals(HttpStatusCode.OK, who.status)
        assertEquals("rule", Json.parseToJsonElement(who.bodyAsText()).jsonObject.str("role"))
        assertEquals("desk-r", Json.parseToJsonElement(who.bodyAsText()).jsonObject.str("machine"))
        // A whitelisted rule machine's socket address carries machine:admin.
        assertEquals(HttpStatusCode.OK, client.enrollGet("/api/enroll/requests").status)

        // Empty body with no Content-Type defaults to monitor; so does {"role":null}.
        val emptyId = createReq("desk-empty", "rule", 162)
        val emptyApprove = client.enrollPost("/api/enroll/requests/$emptyId/approve", null,
            ct = null, bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, emptyApprove.status, emptyApprove.bodyAsText())
        assertEquals("monitor", Json.parseToJsonElement(emptyApprove.bodyAsText()).jsonObject.str("role"))
        assertEquals(DaemonRole.MONITOR, Whitelist.load(wl).getValue("desk-empty").role)

        val nullRoleId = createReq("desk-null", null, 163)
        val nullApprove = client.enrollPost("/api/enroll/requests/$nullRoleId/approve", """{"role":null}""",
            bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, nullApprove.status, nullApprove.bodyAsText())
        assertEquals("monitor", Json.parseToJsonElement(nullApprove.bodyAsText()).jsonObject.str("role"))

        // Unrecognized approve role -> 400 and leaves the request pending with no entry.
        val badRoleId = createReq("desk-badrole", "rule", 164)
        for (body in listOf("""{"role":"admin"}""", """{"role":"RULE"}""", """{"role":""}""")) {
            val bad = client.enrollPost("/api/enroll/requests/$badRoleId/approve", body, bearer = apiRuleToken)
            assertEquals(HttpStatusCode.BadRequest, bad.status, bad.bodyAsText())
        }
        assertFalse(Files.exists(wl.resolve("desk-badrole")))
        assertEquals("pending", Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests/$badRoleId").bodyAsText()).jsonObject.str("status"))
    }

    @Test fun enrollmentRejectWritesNoFileAndPollsRejected() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = "100.64.0.103"
        machinesApp(wl, source = { source })

        val c1 = client.enrollPost("/api/enroll/requests",
            """{"name":"rej-a","hostname":"rej-a.lan","role":"rule"}""")
        assertEquals(HttpStatusCode.Created, c1.status)
        val id1 = Json.parseToJsonElement(c1.bodyAsText()).jsonObject.str("requestId")

        val rej1 = client.enrollPost("/api/enroll/requests/$id1/reject", "{}", bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, rej1.status, rej1.bodyAsText())
        assertEquals("""{"status":"rejected","name":"rej-a","role":"rule"}""", rej1.bodyAsText())
        assertFalse(Files.exists(wl.resolve("rej-a")))
        val poll1 = client.enrollGet("/api/enroll/requests/$id1")
        assertEquals(HttpStatusCode.OK, poll1.status)
        assertEquals("""{"status":"rejected","name":"rej-a","role":"rule"}""", poll1.bodyAsText())

        source = "100.64.0.104"
        val c2 = client.enrollPost("/api/enroll/requests",
            """{"name":"rej-b","hostname":"rej-b.lan"}""")
        val id2 = Json.parseToJsonElement(c2.bodyAsText()).jsonObject.str("requestId")
        val rej2 = client.enrollPost("/api/enroll/requests/$id2/reject", null, ct = null, bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, rej2.status, rej2.bodyAsText())
        assertEquals("rejected", Json.parseToJsonElement(rej2.bodyAsText()).jsonObject.str("status"))
        assertEquals("monitor", Json.parseToJsonElement(rej2.bodyAsText()).jsonObject.str("role"))
        assertFalse(Files.exists(wl.resolve("rej-b")))

        assertEquals("[]", client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText())
        assertTrue(Whitelist.load(wl).isEmpty())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/whoami").status)

        // Non-pending action IDs are 404.
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$id1/approve", "{}", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$id1/reject", "{}", bearer = apiRuleToken).status)
        assertFalse(Files.exists(wl.resolve("rej-a")))
    }

    @Test fun enrollmentUnknownExpiredPurgedPollsByteIdentical404AndTerminalActions404() = testApplication {
        val wl = apiWhitelistDir()
        val start = 1_700_000_000_000L
        var clock = start
        val enrollment = Enrollment(now = { clock })
        var source: String? = "100.64.0.105"
        machinesApp(wl, source = { source }, enrollment = enrollment)

        suspend fun newReq(name: String, octet: Int): String {
            source = "100.64.0.$octet"
            val r = client.enrollPost("/api/enroll/requests",
                """{"name":${jsonStr(name)},"hostname":"$name.lan"}""")
            assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
            return Json.parseToJsonElement(r.bodyAsText()).jsonObject.str("requestId")
        }

        val unknownId = "0000000000000000000000000000dead"
        val unknownPoll = client.enrollGet("/api/enroll/requests/$unknownId")
        assertEquals(HttpStatusCode.NotFound, unknownPoll.status)
        val expiredBody = """{"status":"expired","name":null,"role":null}"""
        assertEquals(expiredBody, unknownPoll.bodyAsText())
        val shortUnknown = client.enrollGet("/api/enroll/requests/nope")
        assertEquals(HttpStatusCode.NotFound, shortUnknown.status)
        assertEquals(expiredBody, shortUnknown.bodyAsText())
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$unknownId/approve", "{}", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$unknownId/reject", "{}", bearer = apiRuleToken).status)

        val expId = newReq("exp-item", 106)
        val rejId = newReq("rej-item", 107)
        val appId = newReq("app-item", 108)
        assertEquals(HttpStatusCode.OK, client.enrollPost("/api/enroll/requests/$rejId/reject", "{}", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.OK, client.enrollPost("/api/enroll/requests/$appId/approve", "{}", bearer = apiRuleToken).status)

        // Retained terminal states poll 200 just before retention expires.
        clock = start + Enrollment.PENDING_TTL_MS - 1
        assertEquals("rejected", Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests/$rejId").bodyAsText()).jsonObject.str("status"))
        assertEquals("approved", Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests/$appId").bodyAsText()).jsonObject.str("status"))

        // Already-terminal actions are 404 and never rewrite the approved entry.
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$appId/approve", """{"role":"rule"}""", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$appId/reject", "{}", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$rejId/approve", "{}", bearer = apiRuleToken).status)
        assertEquals(DaemonRole.MONITOR, Whitelist.load(wl).getValue("app-item").role)

        clock = start + Enrollment.PENDING_TTL_MS
        for (id in listOf(expId, rejId)) {
            val r = client.enrollGet("/api/enroll/requests/$id")
            assertEquals(HttpStatusCode.NotFound, r.status)
            assertEquals(expiredBody, r.bodyAsText())
            assertEquals(HttpStatusCode.NotFound,
                client.enrollPost("/api/enroll/requests/$id/approve", "{}", bearer = apiRuleToken).status)
            assertEquals(HttpStatusCode.NotFound,
                client.enrollPost("/api/enroll/requests/$id/reject", "{}", bearer = apiRuleToken).status)
        }
        assertFalse(Files.exists(wl.resolve("exp-item")))
        assertFalse(Files.exists(wl.resolve("rej-item")))
        assertEquals("[]", client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText())

        // Purged approved record answers the exact same 404 bytes.
        clock = start + Enrollment.PENDING_TTL_MS + Enrollment.TERMINAL_TTL_MS
        val purgedPoll = client.enrollGet("/api/enroll/requests/$appId")
        assertEquals(HttpStatusCode.NotFound, purgedPoll.status)
        assertEquals(expiredBody, purgedPoll.bodyAsText())
        assertEquals(HttpStatusCode.NotFound,
            client.enrollPost("/api/enroll/requests/$appId/approve", "{}", bearer = apiRuleToken).status)
    }

    @Test fun enrollmentRejectsInvalidMetadataLoopbackAndUntrustedSources() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = "100.64.0.110"
        machinesApp(wl, source = { source })

        for (loop in listOf("127.0.0.1", "127.200.10.9", "::1", "0:0:0:0:0:0:0:1")) {
            source = loop
            val r = client.enrollPost("/api/enroll/requests",
                """{"name":"loop-desk","hostname":"loop.lan","ip":"100.64.0.200"}""",
                xff = "100.64.0.201")
            assertEquals(HttpStatusCode.BadRequest, r.status, "loopback $loop must be 400: ${r.bodyAsText()}")
        }
        for (badSource in listOf<String?>(null, "", "not-an-ip", "example.com", "100.64.0.999")) {
            source = badSource
            val r = client.enrollPost("/api/enroll/requests",
                """{"name":"src-desk","hostname":"src.lan"}""")
            assertEquals(HttpStatusCode.BadRequest, r.status, "source=$badSource must be 400: ${r.bodyAsText()}")
        }

        source = "100.64.0.110"
        val badBodies = listOf(
            "{}",
            """{"hostname":"host-1"}""",
            """{"name":"","hostname":"host-1"}""",
            """{"name":"   ","hostname":"host-1"}""",
            """{"name":"Desk","hostname":"host-1"}""",
            """{"name":"../desk","hostname":"host-1"}""",
            """{"name":"${"a".repeat(64)}","hostname":"host-1"}""",
            """{"name":"desk-1"}""",
            """{"name":"desk-1","hostname":""}""",
            """{"name":"desk-1","hostname":"  "}""",
            """{"name":"desk-1","hostname":"bad#host"}""",
            """{"name":"desk-1","hostname":"\"quoted\""}""",
            """{"name":"desk-1","hostname":"${"h".repeat(254)}"}""",
            """{"name":"desk-1","hostname":"host-1","role":"admin"}""",
            """{"name":"desk-1","hostname":"host-1","role":"RULE"}""",
            """{"name":"desk-1","hostname":"host-1","role":""}""",
            """{"name":"desk-1","hostname":"host-1","note":"rack #3"}""",
            """{"name":"desk-1","hostname":"host-1","note":"bad\nnote"}""",
            """{"name":123,"hostname":"host-1"}""",
        )
        for (body in badBodies) {
            val r = client.enrollPost("/api/enroll/requests", body)
            assertEquals(HttpStatusCode.BadRequest, r.status, "expected 400 for $body -> ${r.bodyAsText()}")
            assertContains(Json.parseToJsonElement(r.bodyAsText()).jsonObject.keys, "error")
            assertNoSecretFields(r.bodyAsText())
        }
        assertTrue(Whitelist.load(wl).isEmpty())
        assertFalse(Files.exists(wl))
        assertEquals("[]", client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText())

        // Absent role and note default to monitor and "".
        val minimal = client.enrollPost("/api/enroll/requests", """{"name":"desk-min","hostname":"host-min"}""")
        assertEquals(HttpStatusCode.Created, minimal.status, minimal.bodyAsText())
        val row = Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText()).jsonArray.single().jsonObject
        assertEquals("monitor", row.str("role"))
        assertEquals("", row.str("note"))
    }

    @Test fun enrollmentMalformedJsonIs400AndWrongContentTypeIs415() = testApplication {
        val wl = apiWhitelistDir()
        val source: String? = "100.64.0.111"
        machinesApp(wl, source = { source })

        for (body in listOf("{not json", """{"name":""")) {
            val r = client.enrollPost("/api/enroll/requests", body)
            assertEquals(HttpStatusCode.BadRequest, r.status, "malformed create -> ${r.bodyAsText()}")
            assertContains(r.bodyAsText(), "error")
        }
        val goodBody = """{"name":"ct-desk","hostname":"ct.lan"}"""
        for (ct in listOf(null, ContentType.Text.Plain, ContentType.Application.Xml, ContentType.Text.Html)) {
            val r = client.enrollPost("/api/enroll/requests", goodBody, ct = ct)
            assertEquals(HttpStatusCode.UnsupportedMediaType, r.status, "ct=$ct -> ${r.bodyAsText()}")
        }
        // Charset parameter on application/json is still JSON.
        val withCharset = client.enrollPost("/api/enroll/requests", goodBody,
            ct = ContentType.parse("application/json; charset=UTF-8"))
        assertEquals(HttpStatusCode.Created, withCharset.status, withCharset.bodyAsText())
        val id = Json.parseToJsonElement(withCharset.bodyAsText()).jsonObject.str("requestId")

        assertEquals(HttpStatusCode.BadRequest,
            client.enrollPost("/api/enroll/requests/$id/approve", "{not json", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.BadRequest,
            client.enrollPost("/api/enroll/requests/$id/approve", """{"role":123}""", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.UnsupportedMediaType,
            client.enrollPost("/api/enroll/requests/$id/approve", "{}", ct = ContentType.Text.Plain, bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.UnsupportedMediaType,
            client.enrollPost("/api/enroll/requests/$id/approve", "{}", ct = null, bearer = apiRuleToken).status)

        assertEquals(HttpStatusCode.BadRequest,
            client.enrollPost("/api/enroll/requests/$id/reject", "{not json", bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.UnsupportedMediaType,
            client.enrollPost("/api/enroll/requests/$id/reject", "{}", ct = ContentType.Text.Plain, bearer = apiRuleToken).status)
        assertEquals(HttpStatusCode.UnsupportedMediaType,
            client.enrollPost("/api/enroll/requests/$id/reject", "{}", ct = null, bearer = apiRuleToken).status)

        assertEquals("pending", Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests/$id").bodyAsText()).jsonObject.str("status"))
        assertTrue(Whitelist.load(wl).isEmpty())
    }

    private suspend fun assertEnrollment413(r: HttpResponse) {
        val text = r.bodyAsText()
        assertEquals(HttpStatusCode.PayloadTooLarge, r.status, "expected 413: $text")
        assertEquals(ContentType.Application.Json, r.contentType()?.withoutParameters())
        assertNoSecretFields(text)
        val lower = text.lowercase()
        for (word in forbiddenSecretFieldNames) {
            assertFalse(word in lower, "413 body must not mention '$word': $text")
        }
    }

    @Test fun enrollmentOversizedCreateIs413WithoutPendingCardOrWhitelistFile() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = "100.64.0.160"
        machinesApp(wl, source = { source })
        val cap = MAX_ENROLL_BODY_BYTES

        val padded = """{"name":"oversize-desk","hostname":"oversize.lan"}""" + " ".repeat(cap)
        assertEnrollment413(client.enrollPost("/api/enroll/requests", padded))

        // Absent Content-Length (chunked/streamed channel) must hit the same actual-byte cap.
        source = "100.64.0.161"
        val streamed = client.post("/api/enroll/requests") {
            setBody(object : OutgoingContent.ReadChannelContent() {
                override val contentType: ContentType = ContentType.Application.Json
                override val contentLength: Long? = null
                override fun readFrom(): ByteReadChannel = ByteReadChannel(padded)
            })
        }
        assertEnrollment413(streamed)

        // Size is refused before Content-Type (415) or JSON syntax (400) checks and before rate/pending state.
        assertEnrollment413(client.enrollPost("/api/enroll/requests", padded, ct = ContentType.Text.Plain))
        assertEnrollment413(client.enrollPost("/api/enroll/requests", "{".repeat(cap + 1)))

        assertEquals("[]", client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText())
        assertTrue(Whitelist.load(wl).isEmpty())
        assertFalse(Files.exists(wl), "oversized create refusals must write no whitelist file or directory")

        // Exactly at the cap (valid JSON padded with spaces) still follows the normal 201 path.
        source = "100.64.0.162"
        val exactBase = """{"name":"cap-edge","hostname":"cap-edge.lan"}"""
        val exactBody = exactBase + " ".repeat(cap - exactBase.length)
        assertEquals(cap, exactBody.toByteArray().size)
        val ok = client.enrollPost("/api/enroll/requests", exactBody)
        assertEquals(HttpStatusCode.Created, ok.status, ok.bodyAsText())
        assertNoSecretFields(ok.bodyAsText())

        val rows = Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText()).jsonArray
        assertEquals(1, rows.size)
        assertEquals("cap-edge", rows.single().jsonObject.str("name"))
        assertFalse(Files.exists(wl))
    }

    @Test fun enrollmentOversizedApproveAndRejectAre413AndKeepRequestPending() = testApplication {
        val wl = apiWhitelistDir()
        val source: String? = "100.64.0.163"
        machinesApp(wl, source = { source })
        val cap = MAX_ENROLL_BODY_BYTES

        val c1 = client.enrollPost("/api/enroll/requests",
            """{"name":"pend-big-a","hostname":"pend-big-a.lan"}""")
        assertEquals(HttpStatusCode.Created, c1.status, c1.bodyAsText())
        val id1 = Json.parseToJsonElement(c1.bodyAsText()).jsonObject.str("requestId")
        val c2 = client.enrollPost("/api/enroll/requests",
            """{"name":"pend-big-b","hostname":"pend-big-b.lan"}""")
        assertEquals(HttpStatusCode.Created, c2.status, c2.bodyAsText())
        val id2 = Json.parseToJsonElement(c2.bodyAsText()).jsonObject.str("requestId")

        val oversized = listOf(
            "{}" to ContentType.Application.Json,
            "{\"role\":\"rule\"}" to ContentType.Application.Json,
            "{not json" to ContentType.Application.Json,
            "{}" to ContentType.Text.Plain,
        ).map { (prefix, ct) -> Triple(prefix + " ".repeat(cap), ct, prefix.length + cap) }

        for ((body, ct, size) in oversized) {
            assertTrue(size > cap)
            assertEnrollment413(client.enrollPost(
                "/api/enroll/requests/$id1/approve", body, ct = ct, bearer = apiRuleToken))
            assertEquals("pending", Json.parseToJsonElement(
                client.enrollGet("/api/enroll/requests/$id1").bodyAsText()).jsonObject.str("status"))
            assertFalse(Files.exists(wl.resolve("pend-big-a")))

            assertEnrollment413(client.enrollPost(
                "/api/enroll/requests/$id1/reject", body, ct = ct, bearer = apiRuleToken))
            assertEquals("pending", Json.parseToJsonElement(
                client.enrollGet("/api/enroll/requests/$id1").bodyAsText()).jsonObject.str("status"))
            assertFalse(Files.exists(wl))
        }

        // Both requests are still pending cards after the refusals, and nothing touched whitelist.d.
        val cards = Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText()).jsonArray
        assertEquals(listOf("pend-big-a", "pend-big-b"), cards.map { it.jsonObject.str("name") })
        assertTrue(Whitelist.load(wl).isEmpty())
        assertFalse(Files.exists(wl))

        // Normal valid bodies still work after the 413s: approve writes one file, reject writes none.
        val approve = client.enrollPost("/api/enroll/requests/$id1/approve", "{}", bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, approve.status, approve.bodyAsText())
        assertEquals("approved", Json.parseToJsonElement(approve.bodyAsText()).jsonObject.str("status"))
        val reject = client.enrollPost("/api/enroll/requests/$id2/reject", "{}", bearer = apiRuleToken)
        assertEquals(HttpStatusCode.OK, reject.status, reject.bodyAsText())
        assertEquals("rejected", Json.parseToJsonElement(reject.bodyAsText()).jsonObject.str("status"))
        assertEquals(setOf("pend-big-a"), Whitelist.load(wl).keys)
        assertFalse(Files.exists(wl.resolve("pend-big-b")))
    }

    @Test fun enrollmentMutationsRefuseForeignOriginWithoutSideEffects() = testApplication {
        val wl = apiWhitelistDir()
        val source: String? = "100.64.0.112"
        machinesApp(wl, source = { source })

        val foreign = "https://evil.example"
        val badCreate = client.enrollPost("/api/enroll/requests",
            """{"name":"evil-desk","hostname":"evil.lan"}""", origin = foreign)
        assertEquals(HttpStatusCode.Forbidden, badCreate.status, badCreate.bodyAsText())

        val ok = client.enrollPost("/api/enroll/requests", """{"name":"good-desk","hostname":"good.lan"}""")
        assertEquals(HttpStatusCode.Created, ok.status)
        val id = Json.parseToJsonElement(ok.bodyAsText()).jsonObject.str("requestId")

        assertEquals(HttpStatusCode.Forbidden,
            client.enrollPost("/api/enroll/requests/$id/approve", "{}", bearer = apiRuleToken, origin = foreign).status)
        assertEquals(HttpStatusCode.Forbidden,
            client.enrollPost("/api/enroll/requests/$id/reject", "{}", bearer = apiRuleToken, origin = foreign).status)

        // Port-mismatched loopback Origin against the request Host is foreign too.
        val portMismatch = client.post("/api/enroll/requests/$id/approve") {
            header(HttpHeaders.Authorization, "Bearer $apiRuleToken")
            header(HttpHeaders.Host, "localhost:8798")
            header(HttpHeaders.Origin, "http://localhost:9999")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Forbidden, portMismatch.status, portMismatch.bodyAsText())

        assertEquals("pending", Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests/$id").bodyAsText()).jsonObject.str("status"))
        assertTrue(Whitelist.load(wl).isEmpty())
        assertEquals(1, Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText()).jsonArray.size)
    }

    @Test fun enrollmentDuplicatesAgainstPendingAndWhitelistNameOrIpAre409() = testApplication {
        val wl = apiWhitelistDir()
        Whitelist.write(wl, MachineEntry(name = "taken-on", ip = "100.64.0.121",
            role = DaemonRole.MONITOR, enabled = true))
        Whitelist.write(wl, MachineEntry(name = "taken-off", ip = "100.64.0.122",
            role = DaemonRole.RULE, enabled = false))
        var source: String? = "100.64.0.123"
        machinesApp(wl, source = { source })

        suspend fun expect409(body: String, from: String) {
            source = from
            val r = client.enrollPost("/api/enroll/requests", body)
            assertEquals(HttpStatusCode.Conflict, r.status, "expected 409 for $body from $from -> ${r.bodyAsText()}")
            assertTrue(Json.parseToJsonElement(r.bodyAsText()).jsonObject.str("error").isNotBlank())
            assertNoSecretFields(r.bodyAsText())
        }

        val first = client.enrollPost("/api/enroll/requests", """{"name":"pend-dup","hostname":"h1"}""")
        assertEquals(HttpStatusCode.Created, first.status)
        expect409("""{"name":"pend-dup","hostname":"h2"}""", "100.64.0.124")
        expect409("""{"name":"taken-on","hostname":"h3"}""", "100.64.0.125")
        expect409("""{"name":"taken-off","hostname":"h4"}""", "100.64.0.126")
        expect409("""{"name":"fresh-ip-a","hostname":"h5"}""", "100.64.0.121")
        expect409("""{"name":"fresh-ip-b","hostname":"h6"}""", "100.64.0.122")

        // Enabled/disabled flags on existing entries never change their IP/role.
        assertEquals("100.64.0.121", Whitelist.load(wl).getValue("taken-on").ip)
        assertEquals(DaemonRole.RULE, Whitelist.load(wl).getValue("taken-off").role)
        assertEquals(1, Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText()).jsonArray.size)
    }

    @Test fun enrollmentApprovalTimeConflictPreservesExistingWhitelistAndStaysPending() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = "100.64.0.130"
        machinesApp(wl, source = { source })

        val c1 = client.enrollPost("/api/enroll/requests",
            """{"name":"race-name","hostname":"race.lan","role":"rule","note":"requested"}""")
        assertEquals(HttpStatusCode.Created, c1.status)
        val id1 = Json.parseToJsonElement(c1.bodyAsText()).jsonObject.str("requestId")

        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"race-name","ip":"100.64.0.199","role":"rule","note":"keeper"}""").status)
        val race1 = client.enrollPost("/api/enroll/requests/$id1/approve", "{}", bearer = apiRuleToken)
        assertEquals(HttpStatusCode.Conflict, race1.status, race1.bodyAsText())
        assertNoSecretFields(race1.bodyAsText())
        val kept = Whitelist.load(wl).getValue("race-name")
        assertEquals("100.64.0.199", kept.ip)
        assertEquals(DaemonRole.RULE, kept.role)
        assertEquals("keeper", kept.note)
        assertEquals("pending", Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests/$id1").bodyAsText()).jsonObject.str("status"))

        source = "100.64.0.131"
        val c2 = client.enrollPost("/api/enroll/requests",
            """{"name":"race-ip","hostname":"race2.lan"}""")
        val id2 = Json.parseToJsonElement(c2.bodyAsText()).jsonObject.str("requestId")
        assertEquals(HttpStatusCode.Created, client.rulePost("/api/machines",
            """{"name":"other-holder","ip":"100.64.0.131","role":"monitor"}""").status)
        val race2 = client.enrollPost("/api/enroll/requests/$id2/approve", "{}", bearer = apiRuleToken)
        assertEquals(HttpStatusCode.Conflict, race2.status, race2.bodyAsText())
        assertFalse(Files.exists(wl.resolve("race-ip")))
        assertEquals("100.64.0.131", Whitelist.load(wl).getValue("other-holder").ip)
        assertEquals("pending", Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests/$id2").bodyAsText()).jsonObject.str("status"))
    }

    @Test fun enrollmentRateLimitedReturns429WithRetryAfterHeaderAndBody() = testApplication {
        val wl = apiWhitelistDir()
        val start = 1_700_000_000_000L
        val enrollment = Enrollment(now = { start })
        val source: String? = "100.64.0.140"
        machinesApp(wl, source = { source }, enrollment = enrollment)

        for (i in 0 until Enrollment.MAX_PENDING_PER_SOURCE) {
            val r = client.enrollPost("/api/enroll/requests",
                """{"name":"cap-$i","hostname":"cap-$i.lan"}""")
            assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
            assertNoSecretFields(r.bodyAsText())
        }
        val refused = client.enrollPost("/api/enroll/requests", """{"name":"cap-over","hostname":"cap-over.lan"}""")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status, refused.bodyAsText())
        assertEquals(ContentType.Application.Json, refused.contentType()?.withoutParameters())
        val headerVal = refused.headers[HttpHeaders.RetryAfter]
        assertNotNull(headerVal, "429 must carry Retry-After")
        assertTrue(headerVal!!.all { it.isDigit() }, "Retry-After must be integer seconds: $headerVal")
        val bodyObj = Json.parseToJsonElement(refused.bodyAsText()).jsonObject
        assertEquals(headerVal.toLong(), bodyObj.str("retryAfterSeconds").toLong())
        assertTrue(bodyObj.str("error").isNotBlank())
        assertNoSecretFields(refused.bodyAsText())

        val rows = Json.parseToJsonElement(
            client.enrollGet("/api/enroll/requests", apiRuleToken).bodyAsText()).jsonArray
        assertEquals(Enrollment.MAX_PENDING_PER_SOURCE, rows.size)
        assertEquals(listOf("cap-0", "cap-1", "cap-2"), rows.map { it.jsonObject.str("name") })
        assertEquals(0L, rows.first().jsonObject.str("ageSeconds").toLong())
    }

    private suspend fun assertAllEnrollmentRoutes409(client: HttpClient, label: String, adminBearer: String?) {
        val id = "0123456789abcdef0123456789abcdef"
        val responses = listOf(
            client.enrollPost("/api/enroll/requests", """{"name":"mode-desk","hostname":"mode.lan"}"""),
            client.enrollGet("/api/enroll/requests/$id"),
            client.enrollGet("/api/enroll/requests", adminBearer),
            client.enrollPost("/api/enroll/requests/$id/approve", "{}", bearer = adminBearer),
            client.enrollPost("/api/enroll/requests/$id/reject", "{}", bearer = adminBearer),
            client.enrollPost("/api/enroll/requests/$id/approve", null, ct = null, bearer = adminBearer),
            client.enrollPost("/api/enroll/requests/$id/reject", null, ct = null, bearer = adminBearer),
        )
        for (r in responses) {
            assertEquals(HttpStatusCode.Conflict, r.status, "$label -> ${r.status}: ${r.bodyAsText()}")
            assertNoSecretFields(r.bodyAsText())
        }
    }

    @Test fun enrollmentLegacyLocalNullAccessAnswers409OnEveryRoute() = testApplication {
        val wl = apiWhitelistDir()
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                access = null, whitelistDir = wl))
        }
        assertAllEnrollmentRoutes409(client, "legacy-local access=null tokenless", null)
        assertAllEnrollmentRoutes409(client, "legacy-local access=null bearer", apiRuleToken)
        assertTrue(Whitelist.load(wl).isEmpty())
    }

    @Test fun enrollmentLegacyLocalNonTokenAccessAnswers409AndStaysNonToken() = testApplication {
        val wl = apiWhitelistDir()
        val access = AccessControl(apiAccessFile().resolveSibling("absent-access"), wl)
        assertFalse(access.tokenMode)
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                access = access, whitelistDir = wl))
        }
        assertAllEnrollmentRoutes409(client, "legacy-local tokenMode=false tokenless", null)
        assertAllEnrollmentRoutes409(client, "legacy-local tokenMode=false bearer", apiRuleToken)
        assertFalse(access.tokenMode, "enrollment routes must not latch token mode on")
        assertTrue(Whitelist.load(wl).isEmpty())
    }

    @Test fun enrollmentDemoWithoutAccessAnswers409OnEveryRoute() = testApplication {
        val wl = apiWhitelistDir()
        val access = machinesApp(wl, demo = true)
        assertNull(access)
        assertAllEnrollmentRoutes409(client, "demo access=null tokenless", null)
        assertAllEnrollmentRoutes409(client, "demo access=null bearer", apiRuleToken)
        assertTrue(Whitelist.load(wl).isEmpty())
    }

    @Test fun enrollmentDemoWithTokenAccessAnswers409AndKeepsTokenModeLatched() = testApplication {
        val wl = apiWhitelistDir()
        val source: String? = "100.64.0.150"
        val access = AccessControl(apiAccessFile(), wl, sourceAddressOf = { source })
        assertTrue(access.tokenMode)
        application {
            corralModule(AppEnv(testDevices, LeaseManager(testDevices, db = null),
                demo = true, access = access, whitelistDir = wl))
        }
        assertAllEnrollmentRoutes409(client, "demo with token access (bearer)", apiRuleToken)
        // Public routes bypass the gate, reach the demo check tokenless and answer 409.
        assertEquals(HttpStatusCode.Conflict,
            client.enrollPost("/api/enroll/requests", """{"name":"mode-desk","hostname":"mode.lan"}""").status)
        assertEquals(HttpStatusCode.Conflict,
            client.enrollGet("/api/enroll/requests/0123456789abcdef0123456789abcdef").status)
        assertTrue(access.tokenMode, "demo refusal must not change the latched token mode")
        assertTrue(Whitelist.load(wl).isEmpty())
    }

    @Test fun enrollmentResponsesNeverContainBearerTokensOrSecretFields() = testApplication {
        val wl = apiWhitelistDir()
        var source: String? = "100.64.0.151"
        machinesApp(wl, source = { source })
        val bodies = mutableListOf<String>()

        suspend fun collect(r: HttpResponse): HttpResponse { bodies += r.bodyAsText(); return r }

        val c1 = collect(client.enrollPost("/api/enroll/requests",
            """{"name":"sec-a","hostname":"sec-a.lan","role":"rule","note":"n"}"""))
        assertEquals(HttpStatusCode.Created, c1.status)
        val id1 = Json.parseToJsonElement(c1.bodyAsText()).jsonObject.str("requestId")
        val c2 = collect(client.enrollPost("/api/enroll/requests",
            """{"name":"sec-b","hostname":"sec-b.lan"}"""))
        val id2 = Json.parseToJsonElement(c2.bodyAsText()).jsonObject.str("requestId")

        collect(client.enrollGet("/api/enroll/requests/$id1"))
        collect(client.enrollGet("/api/enroll/requests", apiRuleToken))
        collect(client.enrollPost("/api/enroll/requests/$id1/approve", "{}", bearer = apiRuleToken))
        collect(client.enrollGet("/api/enroll/requests/$id1"))
        collect(client.enrollPost("/api/enroll/requests/$id2/reject", "{}", bearer = apiRuleToken))
        collect(client.enrollGet("/api/enroll/requests/$id2"))
        collect(client.enrollGet("/api/enroll/requests/does-not-exist"))
        collect(client.enrollPost("/api/enroll/requests/does-not-exist/approve", "{}", bearer = apiRuleToken))
        collect(client.enrollPost("/api/enroll/requests", "{}"))
        collect(client.enrollPost("/api/enroll/requests", "{not json"))
        collect(client.enrollPost("/api/enroll/requests", "{}", ct = ContentType.Text.Plain))
        collect(client.enrollGet("/api/enroll/requests"))
        collect(client.enrollGet("/api/enroll/requests", apiMonitorToken))
        collect(client.enrollPost("/api/enroll/requests/$id2/approve", "{}", bearer = apiMonitorToken))

        // Fill pending up to the per-source cap from an IP that is not already whitelisted.
        source = "100.64.0.152"
        for (i in 0 until Enrollment.MAX_PENDING_PER_SOURCE) {
            assertEquals(HttpStatusCode.Created,
                collect(client.enrollPost("/api/enroll/requests",
                    """{"name":"sec-cap-$i","hostname":"sec-cap-$i.lan"}""")).status)
        }
        assertEquals(HttpStatusCode.TooManyRequests,
            collect(client.enrollPost("/api/enroll/requests",
                """{"name":"sec-cap-over","hostname":"sec-cap-over.lan"}""")).status)

        assertTrue(bodies.isNotEmpty())
        bodies.forEach { assertNoSecretFields(it) }
    }

    private suspend fun WebSocketSession.nextText() =
        withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }

    private fun String.ticketOf() = substringAfter("\"ticket\":\"").substringBefore("\"")
}
