package dev.corral

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Task 5: `corral screenshot` writes the build-provenance sidecar next to the PNG. */
class CorralCliScreenshotTest {
    private data class CliResult(val rc: Int, val out: String, val err: String)

    /** println emits CRLF on Windows; compare stdout with line endings normalized to LF. */
    private fun lf(text: String) = text.replace("\r\n", "\n")

    private fun runCli(home: Path, url: String, args: List<String>): CliResult {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val pb = ProcessBuilder(listOf(
            java, "-Duser.home=$home", "-cp", System.getProperty("java.class.path"),
            "dev.corral.CorralCli",
        ) + args)
        val pbEnv = pb.environment()
        pbEnv.remove("CORRAL_URL")
        pbEnv.remove("ADB_SERVER_SOCKET")
        pbEnv["CORRAL_OWNER"] = "screenshot-test"
        pbEnv["CORRAL_URL"] = url
        val p = pb.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        val err = p.errorStream.bufferedReader().use { it.readText() }
        assertTrue(p.waitFor(20, TimeUnit.SECONDS), "CLI hung for $args")
        return CliResult(p.exitValue(), out, err)
    }

    private fun withDaemon(
        png: ByteArray,
        provenanceStatus: Int,
        provenanceBody: String,
        provenanceDelayMs: Long = 0,
        block: (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            val path = exchange.requestURI.path
            if (path.endsWith("/screenshot")) {
                exchange.responseHeaders.add("Content-Type", "image/png")
                exchange.sendResponseHeaders(200, png.size.toLong())
                exchange.responseBody.use { it.write(png) }
            } else if (path.endsWith("/build-provenance")) {
                if (provenanceDelayMs > 0) Thread.sleep(provenanceDelayMs)
                val bytes = provenanceBody.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(provenanceStatus, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10)

    private val provenanceJson = """
        {"serial":"dev1","checkedAt":1767000000000,"stale":true,"trackedPackages":1,"packages":[
        {"packageName":"com.example.app",
        "expected":{"packageName":"com.example.app","versionName":"1.2.3","versionCode":"42","installedAt":1766999000000,"owner":"tester","source":"adb-wrapper","apk":"app.apk"},
        "installedVersionName":"1.2.4","installedVersionCode":"43","status":"stale","detail":"versionCode expected 42 infos 43"}]}
    """.trimIndent()

    @Test fun screenshotWritesPngAndProvenanceSidecar() {
        val home = createTempDirectory("cli-screenshot-sidecar")
        val out = home.resolve("x.png")
        withDaemon(png, 200, provenanceJson) { url ->
            val r = runCli(home, url, listOf("screenshot", "dev1", "--out", out.toString()))
            assertEquals(0, r.rc, "screenshot rc; stdout=${r.out} stderr=${r.err}")
            assertEquals("${out} (${png.size} bytes)\n", lf(r.out), "stdout must stay the single screenshot line")
            assertContentEquals(png, Files.readAllBytes(out), "PNG bytes")
            val sidecar = Path.of(out.toString() + ".provenance.json")
            assertTrue(Files.exists(sidecar), "sidecar must exist at $sidecar")
            val body = Files.readString(sidecar)
            assertEquals(provenanceJson, body, "sidecar must carry the response body verbatim")
            assertTrue("\"1.2.3\"" in body && "\"1.2.4\"" in body, "sidecar must carry expected and installed versions: $body")
            assertTrue("\"42\"" in body && "\"43\"" in body, "sidecar must carry expected and installed codes: $body")
        }
    }

    @Test fun slowProvenanceWithinWorstCaseStillWritesComparisonSidecar() {
        val home = createTempDirectory("cli-screenshot-prov-slow")
        val out = home.resolve("x.png")
        // One 3 s dumpsys per tracked package, up to 4 packages: 6 s is past the old 5 s bound
        // and well inside the new 17 s one.
        withDaemon(png, 200, provenanceJson, provenanceDelayMs = 6000) { url ->
            val r = runCli(home, url, listOf("screenshot", "dev1", "--out", out.toString()))
            assertEquals(0, r.rc, "screenshot rc; stdout=${r.out} stderr=${r.err}")
            assertContentEquals(png, Files.readAllBytes(out), "PNG bytes")
            val sidecar = Path.of(out.toString() + ".provenance.json")
            assertTrue(Files.exists(sidecar), "sidecar must exist at $sidecar")
            val body = Files.readString(sidecar)
            assertTrue("\"error\"" !in body, "slow provenance must not degrade to an error sidecar: $body")
            assertEquals(provenanceJson, body, "sidecar must carry the slow response body verbatim")
        }
    }

    @Test fun provenance500StillExitsZeroWithErrorSidecarAndOneWarning() {
        val home = createTempDirectory("cli-screenshot-prov-500")
        val out = home.resolve("x.png")
        withDaemon(png, 500, "corral: provenance exploded") { url ->
            val r = runCli(home, url, listOf("screenshot", "dev1", "--out", out.toString()))
            assertEquals(0, r.rc, "screenshot rc; stdout=${r.out} stderr=${r.err}")
            assertEquals("${out} (${png.size} bytes)\n", lf(r.out), "stdout must stay the single screenshot line")
            assertContentEquals(png, Files.readAllBytes(out), "PNG bytes")
            val sidecar = Path.of(out.toString() + ".provenance.json")
            assertTrue(Files.exists(sidecar), "error sidecar must exist at $sidecar")
            val body = Files.readString(sidecar)
            assertTrue("\"error\"" in body, "sidecar must carry an error field: $body")
            assertTrue("\"serial\":\"dev1\"" in body, "sidecar must carry the serial: $body")
            assertTrue("\"checkedAt\":" in body, "sidecar must carry checkedAt: $body")
            val warnings = r.err.trim().lines()
            assertEquals(1, warnings.size, "expected exactly one stderr warning line, got: ${r.err}")
            assertTrue("provenance" in warnings.single().lowercase(), "warning must name the failure: ${r.err}")
        }
    }
}
