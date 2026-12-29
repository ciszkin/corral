package dev.corral

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Review 59: 401/403 must read as auth answers, not as an unreachable daemon, on every CLI verb.
 * Review 60: every other daemon HTTP failure must report `daemon answered HTTP <code>: <body>`,
 * never "unreachable" or "no free device".
 */
class CorralCliAuthTest {
    private data class CliResult(val rc: Int, val out: String, val err: String)

    private fun runCli(
        home: Path,
        url: String?,
        args: List<String>,
        deviceHost: Boolean = false,
        env: Map<String, String> = emptyMap(),
    ): CliResult {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        if (deviceHost && url != null) {
            val cfg = home.resolve(".config/corral")
            Files.createDirectories(cfg)
            Files.writeString(cfg.resolve("url"), "CORRAL_URL=$url\n")
        }
        val pb = ProcessBuilder(listOf(
            java, "-Duser.home=$home", "-cp", System.getProperty("java.class.path"),
            "dev.corral.CorralCli",
        ) + args)
        val pbEnv = pb.environment()
        pbEnv.remove("CORRAL_URL")
        pbEnv.remove("ADB_SERVER_SOCKET")
        pbEnv["CORRAL_OWNER"] = "auth-test"
        for ((k, v) in env) pbEnv[k] = v
        if (!deviceHost && url != null) pbEnv["CORRAL_URL"] = url
        val p = pb.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        val err = p.errorStream.bufferedReader().use { it.readText() }
        assertTrue(p.waitFor(20, TimeUnit.SECONDS), "CLI hung for $args")
        return CliResult(p.exitValue(), out, err)
    }

    private fun withStub(status: Int, body: String, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    @Test fun everyAuthPathMaps401ToTheMissingTokenMessage() {
        val home = createTempDirectory("cli-auth-401")
        val screenshot = listOf("screenshot", "dev1", "--out", home.resolve("dev1.png").toString())
        val cases = listOf(
            listOf("status"),
            listOf("devices"),
            listOf("free", "dev1"),
            listOf("claim"),
            listOf("claim", "--all"),
            listOf("lease", "--", "true"),
            listOf("lease", "--all", "--", "true"),
            screenshot,
        )
        withStub(401, MISSING_TOKEN_BODY) { url ->
            for (args in cases) {
                val r = runCli(home, url, args)
                assertEquals(1, r.rc, "$args rc; stdout=${r.out} stderr=${r.err}")
                assertEquals(MISSING_ACCESS_TOKEN_MESSAGE, r.err.trim(), "$args stderr")
                assertFalse("daemon unreachable" in r.err, "$args still called 401 unreachable: ${r.err}")
                assertFalse("no free device" in r.err, "$args turned 401 into a busy answer: ${r.err}")
            }
        }
    }

    @Test fun forbidden403MapsToTheRoleMessageOrTheDaemonBodyForClaimLeaseAndFree() {
        val home = createTempDirectory("cli-auth-403")
        val daemonBody = "corral: monitor cannot lease:write"
        withStub(403, daemonBody) { url ->
            for (args in listOf(listOf("status"), listOf("devices"))) {
                val r = runCli(home, url, args)
                assertEquals(1, r.rc, "$args rc")
                assertEquals(ROLE_FORBIDDEN_MESSAGE, r.err.trim(), "$args stderr")
                assertFalse("daemon unreachable" in r.err, "$args still called 403 unreachable: ${r.err}")
            }
            for (args in listOf(
                listOf("free", "dev1"),
                listOf("claim"),
                listOf("claim", "--all"),
                listOf("lease", "--", "true"),
                listOf("lease", "--all", "--", "true"),
                listOf("screenshot", "dev1", "--out", home.resolve("dev1.png").toString()),
            )) {
                val r = runCli(home, url, args)
                assertEquals(1, r.rc, "$args rc; stdout=${r.out} stderr=${r.err}")
                assertEquals(daemonBody, r.err.trim(), "$args must pass through the daemon's 403 body")
                assertFalse("no free device" in r.err, "$args turned 403 into a busy answer: ${r.err}")
                assertFalse("daemon unreachable" in r.err, "$args still called 403 unreachable: ${r.err}")
            }
        }
    }

    @Test fun doctorNames401And403InsteadOfUnreachableAndKeepsTheDeviceHostHint() {
        val hostHome = createTempDirectory("cli-auth-doctor-host")
        val devHome = createTempDirectory("cli-auth-doctor-device")
        withStub(401, MISSING_TOKEN_BODY) { url ->
            val host = runCli(hostHome, url, listOf("doctor"))
            val hostLine = doctorAuthFailureLine(401, url, deviceHost = false)
            assertTrue(hostLine in host.out, "host doctor missing auth line: ${host.out}")
            assertFalse("daemon: FAIL - unreachable" in host.out, "host doctor called 401 unreachable: ${host.out}")
            assertTrue("~/.config/corral/access" in host.out, host.out)

            val device = runCli(devHome, url, listOf("doctor"), deviceHost = true)
            val devLine = doctorAuthFailureLine(401, url, deviceHost = true)
            assertTrue(devLine in device.out, "device doctor missing auth line: ${device.out}")
            assertTrue("CORRAL_RULE_TOKEN" in device.out, "device hint must name the daemon host's token: ${device.out}")
            assertFalse("daemon: FAIL - unreachable" in device.out, "device doctor called 401 unreachable: ${device.out}")
        }
    }

    @Test fun httpFailureMapsToDaemonAnsweredLineAcrossCliVerbs() {
        val home = createTempDirectory("cli-http-503")
        val body = "corral: pool exploded"
        val expected = "daemon answered HTTP 503: $body"
        val screenshot = listOf("screenshot", "dev1", "--out", home.resolve("dev1.png").toString())
        val cases = listOf(
            listOf("status"),
            listOf("devices"),
            listOf("queue"),
            listOf("free", "dev1"),
            listOf("renew", "dev1"),
            listOf("claim"),
            listOf("claim", "--all"),
            listOf("lease", "--", "true"),
            listOf("lease", "--all", "--", "true"),
            listOf("lease", "--timeout", "5", "--", "true"),
            listOf("wait", "--timeout", "5"),
            screenshot,
        )
        withStub(503, body) { url ->
            for (args in cases) {
                val r = runCli(home, url, args)
                assertEquals(1, r.rc, "$args rc; stdout=${r.out} stderr=${r.err}")
                assertEquals(expected, r.err.trim(), "$args stderr")
                assertFalse("daemon unreachable" in r.err, "$args still called 503 unreachable: ${r.err}")
                assertFalse("no free device" in r.err, "$args turned 503 into a busy answer: ${r.err}")
                assertFalse("no connected device" in r.err, "$args turned 503 into a busy answer: ${r.err}")
            }
        }
    }

    @Test fun doctorReportsHttpFailureInsteadOfUnreachable() {
        val hostHome = createTempDirectory("cli-http-doctor-host")
        val devHome = createTempDirectory("cli-http-doctor-device")
        val body = "corral: pool exploded"
        withStub(503, body) { url ->
            val expected = daemonHttpFailureLine(503, body)
            val host = runCli(hostHome, url, listOf("doctor"))
            assertTrue(expected in host.out, "host doctor missing HTTP line: ${host.out}")
            assertFalse("daemon: FAIL - unreachable" in host.out, "host doctor called 503 unreachable: ${host.out}")
            assertFalse("is it running?" in host.out, "host doctor advised starting the daemon: ${host.out}")

            val device = runCli(devHome, url, listOf("doctor"), deviceHost = true)
            assertTrue(expected in device.out, "device doctor missing HTTP line: ${device.out}")
            assertFalse("daemon: FAIL - unreachable" in device.out, "device doctor called 503 unreachable: ${device.out}")
        }
    }

    /** Review 61: `screenshot` is a daemon HTTP path too and uses the same 401/5xx mapping. */
    @Test fun screenshotUsesTheSameAuthAndHttpFailureMapping() {
        val home = createTempDirectory("cli-screenshot-errors")
        val png = home.resolve("dev1.png")
        val args = listOf("screenshot", "dev1", "--out", png.toString())
        withStub(401, MISSING_TOKEN_BODY) { url ->
            val r = runCli(home, url, args)
            assertEquals(1, r.rc, "screenshot 401 rc; stdout=${r.out} stderr=${r.err}")
            assertEquals(MISSING_ACCESS_TOKEN_MESSAGE, r.err.trim())
            assertFalse(Files.exists(png), "a refused screenshot must not write the output file")
        }
        val body = "corral: pool exploded"
        withStub(503, body) { url ->
            val r = runCli(home, url, args)
            assertEquals(1, r.rc, "screenshot 503 rc; stdout=${r.out} stderr=${r.err}")
            assertEquals("daemon answered HTTP 503: $body", r.err.trim())
            assertFalse(Files.exists(png), "a failed screenshot must not write the output file")
        }
    }

    /** The Windows .bat wrapper delegates its gate to `corral gate`, so this is its error mapping. */
    @Test fun gateReportsHttpFailureForTheWindowsWrapperDelegate() {
        val home = createTempDirectory("cli-http-gate")
        val rules = home.resolve("rules")
        Files.writeString(rules, "readonly=devices,version\nvalueflags=-P\n")
        withStub(503, "corral: pool exploded") { url ->
            val r = runCli(
                home, url, listOf("gate", "--", "-s", "dev1", "shell", "ls"),
                env = mapOf("CORRAL_RULES" to rules.toString()),
            )
            assertEquals(1, r.rc, "gate rc; stdout=${r.out} stderr=${r.err}")
            assertEquals("daemon answered HTTP 503: corral: pool exploded", r.err.trim())
            assertFalse("daemon unreachable" in r.err, "gate still called 503 unreachable: ${r.err}")
        }
    }
}
