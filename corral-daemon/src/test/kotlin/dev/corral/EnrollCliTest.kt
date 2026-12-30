package dev.corral

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EnrollCliTest {
    private data class Result(val code: Int, val out: String, val err: String)
    private data class Recorded(val method: String, val url: String, val body: String?)

    /** Scripted responses; running past the script throws an Error so spinning can never pass. */
    private class ScriptedHttp(private val script: MutableList<Any>) : EnrollHttp {
        val calls = mutableListOf<Recorded>()

        override fun request(method: String, url: String, body: String?): EnrollHttpResponse {
            calls += Recorded(method, url, body)
            if (script.isEmpty()) throw AssertionError("unexpected extra HTTP call: $method $url")
            val next = script.removeAt(0)
            if (next is Throwable) throw next
            return next as EnrollHttpResponse
        }
    }

    private fun newHome(): Path = createTempDirectory("enroll-cli-home")

    /** Full recursive snapshot: relative path -> (isDirectory, content-or-empty). */
    private fun snapshotTree(root: Path): Map<String, Pair<Boolean, String>> {
        if (!Files.exists(root)) return emptyMap()
        return Files.walk(root).use { stream ->
            stream.sorted().toList().associate { p ->
                val rel = root.relativize(p).toString()
                val isDir = Files.isDirectory(p)
                val content = if (isDir) "" else Base64.getEncoder().encodeToString(Files.readAllBytes(p))
                rel to (isDir to content)
            }
        }
    }

    private fun lf(text: String): String = text.replace("\r\n", "\n")

    private fun capture(block: () -> Int): Result {
        val outBuffer = ByteArrayOutputStream()
        val errBuffer = ByteArrayOutputStream()
        val prevOut = System.out
        val prevErr = System.err
        System.setOut(PrintStream(outBuffer, true, Charsets.UTF_8))
        System.setErr(PrintStream(errBuffer, true, Charsets.UTF_8))
        val code = try {
            block()
        } finally {
            System.out.flush()
            System.err.flush()
            System.setOut(prevOut)
            System.setErr(prevErr)
        }
        return Result(code, outBuffer.toString(Charsets.UTF_8), errBuffer.toString(Charsets.UTF_8))
    }

    /** Runs [block] asserting the entire temp home (files, dirs, bytes) is untouched afterwards. */
    private fun checked(home: Path, block: () -> Int): Result {
        val before = snapshotTree(home)
        val r = capture(block)
        assertEquals(before, snapshotTree(home), "enroll must not create, modify or delete anything under $home")
        return r
    }

    private fun runEnroll(
        home: Path,
        args: List<String>,
        env: Map<String, String> = emptyMap(),
        recordPath: Path? = home.resolve(".config/corral/url"),
        hostname: String = "detected-host.example",
        script: List<Any>,
        sleeps: MutableList<Long> = mutableListOf(),
    ): Pair<Result, ScriptedHttp> {
        val http = ScriptedHttp(script.toMutableList())
        val r = checked(home) {
            enrollCommand(args, env, recordPath, hostname, { ms -> sleeps.add(ms) }, http)
        }
        return r to http
    }

    private fun createdJson(id: String = "0123456789abcdef0123456789abcdef") =
        """{"requestId":"$id","status":"pending","pendingExpiresAt":"2026-12-30T01:00:00Z"}"""

    private fun statusJson(status: String, name: String? = "lab", role: String? = "monitor"): String {
        val n = name?.let { "\"$it\"" } ?: "null"
        val r = role?.let { "\"$it\"" } ?: "null"
        return """{"status":"$status","name":$n,"role":$r}"""
    }

    private fun jsonBody(raw: String?) = Json.parseToJsonElement(raw ?: error("expected JSON body")).jsonObject

    @Test fun usageTextMatchesPlanSpelling() {
        assertEquals("enroll [--url URL] [--name N] [--role monitor|rule] [--note T]", ENROLL_USAGE)
    }

    @Test fun bothFlagFormsDefaultMonitorAndExplicitRule() {
        val home = newHome()
        val sleeps = mutableListOf<Long>()

        // Space-separated form, explicit rule, note trimmed.
        val spaceScript = listOf<Any>(
            EnrollHttpResponse(201, createdJson("req-space")),
            EnrollHttpResponse(200, statusJson("approved", name = "custom-name", role = "rule")),
        )
        val (r1, h1) = runEnroll(
            home,
            listOf("--url", "http://one.test:9000", "--name", "custom-name", "--role", "rule", "--note", "  office box  "),
            hostname = "WIN-LAB",
            script = spaceScript,
            sleeps = sleeps,
        )
        assertEquals(0, r1.code, "stderr: ${r1.err}")
        assertEquals("enrolled as custom-name (rule) - this machine is authorized by its tailnet IP", lf(r1.out).trimEnd('\n'))
        assertEquals(2, h1.calls.size)
        assertEquals("POST", h1.calls[0].method)
        assertEquals("http://one.test:9000/api/enroll/requests", h1.calls[0].url)
        val b1 = jsonBody(h1.calls[0].body)
        assertEquals("custom-name", b1["name"]?.jsonPrimitive?.content)
        assertEquals("rule", b1["role"]?.jsonPrimitive?.content)
        assertEquals("office box", b1["note"]?.jsonPrimitive?.content)
        assertEquals(listOf(2000L), sleeps)

        // Equals form, default role monitor and default note empty.
        val eqScript = listOf<Any>(
            EnrollHttpResponse(201, createdJson("req-eq")),
            EnrollHttpResponse(200, statusJson("approved", name = "eq-name", role = "monitor")),
        )
        val sleeps2 = mutableListOf<Long>()
        val (r2, h2) = runEnroll(
            home,
            listOf("--url=http://two.test:9000", "--name=eq-name", "--note=desk"),
            hostname = "WIN-LAB",
            script = eqScript,
            sleeps = sleeps2,
        )
        assertEquals(0, r2.code, "stderr: ${r2.err}")
        val b2 = jsonBody(h2.calls[0].body)
        assertEquals("monitor", b2["role"]?.jsonPrimitive?.content, "default role must be monitor")
        assertEquals("eq-name", b2["name"]?.jsonPrimitive?.content)
        assertEquals("desk", b2["note"]?.jsonPrimitive?.content)

        // Omitted note defaults to empty string, --role=rule equals form.
        val sleeps3 = mutableListOf<Long>()
        val (r3, h3) = runEnroll(
            home,
            listOf("--url=http://three.test:9000", "--role=rule"),
            hostname = "Lab.ts.net",
            script = listOf(
                EnrollHttpResponse(201, createdJson("req-three")),
                EnrollHttpResponse(200, statusJson("approved", name = "lab", role = "rule")),
            ),
            sleeps = sleeps3,
        )
        assertEquals(0, r3.code, "stderr: ${r3.err}")
        val b3 = jsonBody(h3.calls[0].body)
        assertEquals("rule", b3["role"]?.jsonPrimitive?.content)
        assertEquals("", b3["note"]?.jsonPrimitive?.content)
        assertEquals("lab", b3["name"]?.jsonPrimitive?.content)
    }

    @Test fun urlPrecedenceAndBareHostNormalization() {
        val home = newHome()
        val record = home.resolve(".config/corral/url")
        Files.createDirectories(record.parent)
        Files.writeString(record, "# record\nCORRAL_URL=record-host:3333\n")

        fun createTargetUrl(args: List<String>, env: Map<String, String>, recordPath: Path? = record): String {
            val (r, http) = runEnroll(
                home, args, env, recordPath,
                script = listOf(
                    EnrollHttpResponse(201, createdJson()),
                    EnrollHttpResponse(200, statusJson("approved")),
                ),
            )
            assertEquals(0, r.code, "stderr: ${r.err}")
            assertEquals(2, http.calls.size)
            return http.calls[0].url
        }

        // Explicit --url (bare host:port) beats env and record; trailing slash trimmed.
        assertEquals(
            "http://explicit:1111/api/enroll/requests",
            createTargetUrl(listOf("--url", "explicit:1111/"), mapOf("CORRAL_URL" to "http://env-host:2222")),
        )
        // Non-blank env (bare host:port) beats record.
        assertEquals(
            "http://env-host:2222/api/enroll/requests",
            createTargetUrl(emptyList(), mapOf("CORRAL_URL" to "env-host:2222")),
        )
        // Blank env falls through to record (bare host:port from record gains http://).
        assertEquals(
            "http://record-host:3333/api/enroll/requests",
            createTargetUrl(emptyList(), mapOf("CORRAL_URL" to "   ")),
        )
        assertEquals(
            "http://record-host:3333/api/enroll/requests",
            createTargetUrl(emptyList(), emptyMap()),
        )
        // No --url, no env, no record -> local default.
        assertEquals(
            "http://127.0.0.1:8798/api/enroll/requests",
            createTargetUrl(emptyList(), emptyMap(), home.resolve(".config/corral/absent")),
        )
    }

    @Test fun invalidWinningUrlExits2WithNoHttp() {
        val home = newHome()
        val record = home.resolve(".config/corral/url")
        Files.createDirectories(record.parent)
        Files.writeString(record, "CORRAL_URL=http://record-host:3333\n")

        for (bad in listOf("fd00::5:8798", "http://", "", "   ", "not a url")) {
            val sleeps = mutableListOf<Long>()
            val (r, http) = runEnroll(
                home, listOf("--url", bad), mapOf("CORRAL_URL" to "http://env-host:2222"), record,
                script = emptyList(), sleeps = sleeps,
            )
            assertEquals(2, r.code, "bad explicit --url '$bad' must exit 2; stderr=${r.err}")
            assertTrue(http.calls.isEmpty(), "no HTTP allowed for unusable --url '$bad'")
            assertTrue(sleeps.isEmpty())
            assertTrue(r.err.isNotBlank(), "expected one clear stderr line for '$bad'")
        }

        // Unusable env wins over a usable record and must be refused rather than skipped.
        val (rEnv, hEnv) = runEnroll(
            home, emptyList(), mapOf("CORRAL_URL" to "fd00::5:8798"), record, script = emptyList(),
        )
        assertEquals(2, rEnv.code, "unusable winning CORRAL_URL must exit 2, not fall back to record")
        assertTrue(hEnv.calls.isEmpty())

        // A valid explicit --url wins even when inherited CORRAL_URL is unusable.
        val (rOk, hOk) = runEnroll(
            home, listOf("--url", "http://good:1234"), mapOf("CORRAL_URL" to "fd00::5:8798"), record,
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                EnrollHttpResponse(200, statusJson("approved")),
            ),
        )
        assertEquals(0, rOk.code, "stderr: ${rOk.err}")
        assertEquals("http://good:1234/api/enroll/requests", hOk.calls.first().url)
    }

    @Test fun argumentErrorsExit2WithUsageHintAndNoHttp() {
        val home = newHome()
        val badArgs = listOf(
            listOf("--bogus"),
            listOf("--hostname", "some-host"),
            listOf("--replace"),
            listOf("--url"),
            listOf("--name"),
            listOf("--role"),
            listOf("--note"),
            listOf("--url", "http://a.test", "--url", "http://b.test"),
            listOf("--name", "one", "--name=two"),
            listOf("--role", "monitor", "--role=rule"),
            listOf("--note", "a", "--note", "b"),
            listOf("extra"),
            listOf("--name", "ok-name", "extra"),
            listOf("--role", "admin"),
            listOf("--role", "MONITOR"),
            listOf("--role", ""),
        )
        for (args in badArgs) {
            val sleeps = mutableListOf<Long>()
            val (r, http) = runEnroll(home, args, script = emptyList(), sleeps = sleeps)
            assertEquals(2, r.code, "args $args must exit 2; stderr=${r.err}")
            assertTrue(http.calls.isEmpty(), "no HTTP allowed for bad args $args")
            assertTrue(sleeps.isEmpty(), "no sleeps allowed for bad args $args")
            assertTrue(ENROLL_USAGE in r.err, "usage hint expected on stderr for $args, got: ${r.err}")
        }
    }

    @Test fun invalidNameAndNoteExit2BeforeAnyHttp() {
        val home = newHome()
        val badNames = listOf("UPPER", "-leading", ".dot", "bad name", "a".repeat(64), "")
        for (name in badNames) {
            for (args in listOf(listOf("--name", name), listOf("--name=$name"))) {
                val (r, http) = runEnroll(home, listOf("--url", "http://ok.test") + args, script = emptyList())
                assertEquals(2, r.code, "name '$name' must be refused; stderr=${r.err}")
                assertTrue(http.calls.isEmpty(), "no HTTP for invalid name '$name'")
            }
        }
        val badNotes = listOf("a#b", "\"wrapped\"", "'wrapped'", "line\nbreak", "bell\u0007char", "x".repeat(513))
        for (note in badNotes) {
            for (args in listOf(listOf("--note", note), listOf("--note=$note"))) {
                val (r, http) = runEnroll(home, listOf("--url", "http://ok.test") + args, script = emptyList())
                assertEquals(2, r.code, "note must be refused; stderr=${r.err}")
                assertTrue(http.calls.isEmpty(), "no HTTP for invalid note")
                assertTrue(r.err.isNotBlank())
            }
        }
    }

    @Test fun defaultEnrollmentNameRules() {
        assertEquals("win-lab", defaultEnrollmentName("WIN-LAB"))
        assertEquals("lab", defaultEnrollmentName("Lab.ts.net"))
        assertEquals("win-lab", defaultEnrollmentName("WIN-LAB.corp.example"))
        assertEquals("lab_1", defaultEnrollmentName("@@lab_1"))
        assertEquals("lab_1-", defaultEnrollmentName("!!lab_1!"))
        assertEquals("machine", defaultEnrollmentName("---"))
        assertEquals("machine", defaultEnrollmentName("--...__"))
        assertEquals("machine", defaultEnrollmentName("..."))
        assertEquals("machine", defaultEnrollmentName(".leadingdot"))
        assertEquals("machine", defaultEnrollmentName("   "))
        assertEquals("machine", defaultEnrollmentName(""))
        assertEquals("a".repeat(63), defaultEnrollmentName("a".repeat(80)))
        for (h in listOf("WIN-LAB", "Lab.ts.net", "---", "", "a".repeat(80), ".hidden")) {
            assertTrue(Whitelist.validName(defaultEnrollmentName(h)), "derived name for '$h' must pass validName")
        }
    }

    @Test fun requestJsonCarriesHostnameDefaultNameAndNoIpOrToken() {
        val home = newHome()
        // Default hostname parameter uses machineHostNames(env) ladder: COMPUTERNAME comes first.
        val sleeps = mutableListOf<Long>()
        val http = ScriptedHttp(mutableListOf(
            EnrollHttpResponse(201, createdJson()),
            EnrollHttpResponse(200, statusJson("approved", name = "ladder-pc", role = "monitor")),
        ))
        val r = checked(home) {
            enrollCommand(
                args = listOf("--url", "http://127.0.0.1:9999"),
                env = mapOf("COMPUTERNAME" to "Ladder-PC", "HOSTNAME" to "ignored-host"),
                recordPath = home.resolve(".config/corral/url"),
                sleep = { ms -> sleeps.add(ms) },
                http = http,
            )
        }
        assertEquals(0, r.code, "stderr: ${r.err}")
        assertEquals(2, http.calls.size)
        val raw = http.calls[0].body!!
        val obj = jsonBody(raw)
        assertEquals(setOf("name", "hostname", "role", "note"), obj.keys, "create JSON fields: $raw")
        assertEquals("Ladder-PC", obj["hostname"]?.jsonPrimitive?.content)
        assertEquals("ladder-pc", obj["name"]?.jsonPrimitive?.content)
        assertEquals("monitor", obj["role"]?.jsonPrimitive?.content)
        assertFalse("127.0.0.1" in raw, "create body must not carry a source IP: $raw")

        // Explicit hostname parameter is sent verbatim while punctuation name falls back to machine.
        val (r2, h2) = runEnroll(
            home, listOf("--url", "http://ok.test"), hostname = "...",
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                EnrollHttpResponse(200, statusJson("approved", name = "machine")),
            ),
        )
        assertEquals(0, r2.code, "stderr: ${r2.err}")
        val obj2 = jsonBody(h2.calls[0].body)
        assertEquals("...", obj2["hostname"]?.jsonPrimitive?.content)
        assertEquals("machine", obj2["name"]?.jsonPrimitive?.content)
    }

    @Test fun pendingPollsSleepTwoSecondsEachAndPrintExactSuccessLine() {
        val home = newHome()
        val id = "fedcba9876543210fedcba9876543210"
        val sleeps = mutableListOf<Long>()
        val (r, http) = runEnroll(
            home, listOf("--url", "http://daemon.test:8798", "--name", "lab"),
            script = listOf(
                EnrollHttpResponse(201, createdJson(id)),
                EnrollHttpResponse(200, statusJson("pending", name = "lab", role = "monitor")),
                EnrollHttpResponse(200, statusJson("approved", name = "lab", role = "monitor")),
            ),
            sleeps = sleeps,
        )
        assertEquals(0, r.code, "stderr: ${r.err}")
        assertEquals(listOf(2000L, 2000L), sleeps, "expected exactly two sleep(2000) calls")
        assertEquals(3, http.calls.size)
        assertEquals("POST", http.calls[0].method)
        assertEquals("http://daemon.test:8798/api/enroll/requests", http.calls[0].url)
        assertEquals("GET", http.calls[1].method)
        assertEquals("http://daemon.test:8798/api/enroll/requests/$id", http.calls[1].url)
        assertNull(http.calls[1].body)
        assertEquals("GET", http.calls[2].method)
        assertEquals("http://daemon.test:8798/api/enroll/requests/$id", http.calls[2].url)
        assertNull(http.calls[2].body)
        assertEquals(
            "enrolled as lab (monitor) - this machine is authorized by its tailnet IP",
            lf(r.out).trimEnd('\n'),
        )
        assertEquals("", r.err)
    }

    @Test fun approvedUsesNameAndRoleFromStatusResponse() {
        val home = newHome()
        val (r, http) = runEnroll(
            home, listOf("--url", "http://d.test", "--name", "asked-name", "--role", "rule"),
            script = listOf(
                EnrollHttpResponse(201, createdJson("id-1")),
                EnrollHttpResponse(200, statusJson("approved", name = "granted-name", role = "monitor")),
            ),
        )
        assertEquals(0, r.code, "stderr: ${r.err}")
        assertEquals(2, http.calls.size)
        assertEquals(
            "enrolled as granted-name (monitor) - this machine is authorized by its tailnet IP",
            lf(r.out).trimEnd('\n'),
        )
    }

    @Test fun rejectedStopsPollingAndExits1() {
        val home = newHome()
        val sleeps = mutableListOf<Long>()
        val (r, http) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(
                EnrollHttpResponse(201, createdJson("id-rej")),
                EnrollHttpResponse(200, statusJson("rejected", name = "lab", role = "monitor")),
            ),
            sleeps = sleeps,
        )
        assertEquals(1, r.code)
        assertEquals(2, http.calls.size, "must not poll again after rejection")
        assertTrue((r.out + r.err).lowercase().contains("rejected"), "expected rejection outcome line: $r")
        assertFalse("enrolled as" in r.out)
    }

    @Test fun expired404AndExpired200StopPollingAndExit1() {
        val home = newHome()
        for (expiredResponse in listOf(
            EnrollHttpResponse(404, statusJson("expired", name = null, role = null)),
            EnrollHttpResponse(200, statusJson("expired", name = null, role = null)),
        )) {
            val (r, http) = runEnroll(
                home, listOf("--url", "http://d.test"),
                script = listOf(EnrollHttpResponse(201, createdJson("id-exp")), expiredResponse),
            )
            assertEquals(1, r.code, "expired must exit 1")
            assertEquals(2, http.calls.size, "must not poll again after expiry")
            assertTrue((r.out + r.err).lowercase().contains("expired"), "expected expiry outcome line: $r")
            assertFalse("enrolled as" in r.out)
        }
    }

    @Test fun initialCreateFailuresUseHttpFailureLineAndRetryAfterWithoutPolling() {
        val home = newHome()
        val cases = listOf(
            EnrollHttpResponse(409, """{"error":"name already exists"}"""),
            EnrollHttpResponse(429, """{"error":"rate limit","retryAfterSeconds":37}""", retryAfterSeconds = 37L),
            EnrollHttpResponse(400, """{"error":"invalid metadata"}"""),
            EnrollHttpResponse(503, """{"error":"service unavailable"}"""),
        )
        for (resp in cases) {
            val sleeps = mutableListOf<Long>()
            val (r, http) = runEnroll(
                home, listOf("--url", "http://d.test"),
                script = listOf(resp), sleeps = sleeps,
            )
            assertEquals(1, r.code, "create ${resp.status} must exit 1")
            assertEquals(1, http.calls.size, "no polling after create ${resp.status}")
            assertTrue(sleeps.isEmpty(), "no sleep after create ${resp.status}")
            assertTrue(daemonHttpFailureLine(resp.status, resp.body) in r.err, "stderr must carry daemonHttpFailureLine: ${r.err}")
            if (resp.status == 429) {
                assertTrue("retry after 37s" in r.err, "stderr must include Retry-After: ${r.err}")
            }
        }
    }

    @Test fun malformedCreateSuccessJsonExits1WithoutSpinning() {
        val home = newHome()
        for (body in listOf("not json at all", "{}", """{"status":"pending"}""")) {
            val sleeps = mutableListOf<Long>()
            val (r, http) = runEnroll(
                home, listOf("--url", "http://d.test"),
                script = listOf(EnrollHttpResponse(201, body)), sleeps = sleeps,
            )
            assertEquals(1, r.code, "malformed 201 body '$body' must exit 1")
            assertEquals(1, http.calls.size, "no poll after malformed 201")
            assertTrue(sleeps.isEmpty(), "no sleep after malformed 201")
            assertTrue(r.err.isNotBlank())
        }
    }

    @Test fun pollFailuresExit1WithoutSpinning() {
        val home = newHome()
        // Non-200 poll status.
        val (r1, h1) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                EnrollHttpResponse(503, """{"error":"down"}"""),
            ),
        )
        assertEquals(1, r1.code)
        assertEquals(2, h1.calls.size, "failed poll must not be retried in a spin")
        assertTrue(daemonHttpFailureLine(503, """{"error":"down"}""") in r1.err)

        // 429 on poll carries Retry-After.
        val (r2, h2) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                EnrollHttpResponse(429, """{"error":"slow down"}""", retryAfterSeconds = 12L),
            ),
        )
        assertEquals(1, r2.code)
        assertEquals(2, h2.calls.size)
        assertTrue(daemonHttpFailureLine(429, """{"error":"slow down"}""") in r2.err)
        assertTrue("retry after 12s" in r2.err)

        // Malformed JSON on a 200 poll.
        val (r3, h3) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                EnrollHttpResponse(200, "garbage{"),
            ),
        )
        assertEquals(1, r3.code)
        assertEquals(2, h3.calls.size)

        // IO failure on poll and on create.
        val (r4, h4) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                IOException("connection reset"),
            ),
        )
        assertEquals(1, r4.code)
        assertEquals(2, h4.calls.size)
        assertTrue(r4.err.isNotBlank())

        val sleeps5 = mutableListOf<Long>()
        val (r5, h5) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(IOException("connection refused")), sleeps = sleeps5,
        )
        assertEquals(1, r5.code)
        assertEquals(1, h5.calls.size)
        assertTrue(sleeps5.isEmpty())
        assertTrue(r5.err.isNotBlank())
    }

    @Test fun credentialFilesAreNeverSentOrModifiedOnAnyPath() {
        val home = newHome()
        val hostId = home.resolve(".corral/host-id")
        val access = home.resolve(".config/corral/access")
        Files.createDirectories(hostId.parent)
        Files.createDirectories(access.parent)
        Files.writeString(hostId, "machine-secret-host-id-123")
        Files.writeString(access, "CORRAL_RULE_TOKEN=rule-secret-xyz\nCORRAL_MONITOR_TOKEN=mon-secret-abc\n")

        val secrets = listOf("machine-secret-host-id-123", "rule-secret-xyz", "mon-secret-abc")

        fun assertClean(r: Result, http: ScriptedHttp) {
            val allText = buildString {
                append(r.out).append(r.err)
                http.calls.forEach { append(it.url).append(' ').append(it.body.orEmpty()) }
            }
            for (s in secrets) assertFalse(s in allText, "credential leaked: $s")
        }

        val (ok, hOk) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                EnrollHttpResponse(200, statusJson("approved")),
            ),
        )
        assertClean(ok, hOk)

        val (rej, hRej) = runEnroll(
            home, listOf("--url", "http://d.test"),
            script = listOf(
                EnrollHttpResponse(201, createdJson()),
                EnrollHttpResponse(200, statusJson("rejected")),
            ),
        )
        assertClean(rej, hRej)

        val (bad, hBad) = runEnroll(home, listOf("--name", "BAD"), script = emptyList())
        assertClean(bad, hBad)

        assertTrue(Files.exists(hostId) && Files.exists(access))
    }

    private fun runCliProcess(home: Path, extraEnv: Map<String, String>, args: List<String>): Result {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val pb = ProcessBuilder(listOf(
            java, "-Duser.home=$home", "-cp", System.getProperty("java.class.path"),
            "dev.corral.CorralCli",
        ) + args).apply { directory(home.toFile()) }
        val env = pb.environment()
        env.remove("CORRAL_URL")
        env.remove("COMPUTERNAME")
        env.remove("USERDNSDOMAIN")
        env["HOSTNAME"] = "fallback-host"
        env.putAll(extraEnv)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        val err = p.errorStream.bufferedReader().use { it.readText() }
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "CLI process hung for $args: $out$err")
        return Result(p.exitValue(), out, err)
    }

    @Test fun processLevelDispatchSendsNoAuthorizationAndHonoursRecordAndUrlOverride() {
        data class Seen(
            val method: String,
            val path: String,
            val hasAuthorization: Boolean,
            val contentType: String?,
            val body: String,
        )
        val seen = CopyOnWriteArrayList<Seen>()
        val lastName = AtomicReference("unknown")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                seen += Seen(
                    method = exchange.requestMethod,
                    path = exchange.requestURI.path,
                    hasAuthorization = exchange.requestHeaders.keys.any { it.equals("Authorization", ignoreCase = true) },
                    contentType = exchange.requestHeaders.getFirst("Content-Type"),
                    body = body,
                )
                val (code, text) = when {
                    exchange.requestMethod == "POST" && exchange.requestURI.path == "/api/enroll/requests" -> {
                        lastName.set(jsonBody(body)["name"]?.jsonPrimitive?.content ?: "fallback")
                        201 to """{"requestId":"loop123","status":"pending","pendingExpiresAt":"2026-12-30T01:00:00Z"}"""
                    }
                    exchange.requestMethod == "GET" && exchange.requestURI.path == "/api/enroll/requests/loop123" ->
                        200 to """{"status":"approved","name":"${lastName.get()}","role":"monitor"}"""
                    else -> 404 to """{"status":"expired","name":null,"role":null}"""
                }
                val bytes = text.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } catch (_: Throwable) {
                runCatching { exchange.sendResponseHeaders(500, -1) }
                exchange.close()
            }
        }
        server.start()
        try {
            val home = newHome()
            val record = home.resolve(".config/corral/url")
            val access = home.resolve(".config/corral/access")
            val hostId = home.resolve(".corral/host-id")
            Files.createDirectories(record.parent)
            Files.createDirectories(hostId.parent)
            Files.writeString(record, "CORRAL_URL=127.0.0.1:${server.address.port}\n") // bare host:port in record
            Files.writeString(access, "CORRAL_RULE_TOKEN=do-not-send-this-rule-token\n")
            Files.writeString(hostId, "do-not-send-this-host-id")
            val before = snapshotTree(home)

            // 1. No --url and no CORRAL_URL: record URL is honoured; default name from COMPUTERNAME.
            val r1 = runCliProcess(
                home,
                mapOf("COMPUTERNAME" to "Proc-Box", "HOSTNAME" to "ignored"),
                listOf("enroll", "--note", "from-record"),
            )
            assertEquals(0, r1.code, "record-based enroll failed: out=${r1.out} err=${r1.err}")
            assertEquals(
                "enrolled as proc-box (monitor) - this machine is authorized by its tailnet IP",
                lf(r1.out).trimEnd('\n'),
            )
            assertEquals(before, snapshotTree(home), "process-level enroll must leave home untouched")

            // 2. --url overrides an unusable CORRAL_URL and a record pointing at a dead port.
            Files.writeString(record, "CORRAL_URL=http://127.0.0.1:1\n")
            val before2 = snapshotTree(home)
            val r2 = runCliProcess(
                home,
                mapOf("CORRAL_URL" to "fd00::5:8798"),
                listOf("enroll", "--url=127.0.0.1:${server.address.port}", "--name", "explicit-box", "--role=rule"),
            )
            assertEquals(0, r2.code, "explicit --url must override bad CORRAL_URL: out=${r2.out} err=${r2.err}")
            assertEquals(
                "enrolled as explicit-box (monitor) - this machine is authorized by its tailnet IP",
                lf(r2.out).trimEnd('\n'),
            )
            assertEquals(before2, snapshotTree(home))

            // Every HTTP request hit our loopback server, carried no Authorization, and leaked no secret.
            assertEquals(4, seen.size, "expected 2 POSTs and 2 GETs total, got: $seen")
            assertEquals(2, seen.count { it.method == "POST" && it.path == "/api/enroll/requests" })
            assertEquals(2, seen.count { it.method == "GET" && it.path == "/api/enroll/requests/loop123" })
            for (s in seen) {
                assertFalse(s.hasAuthorization, "Authorization header must never be sent: $s")
                assertFalse("do-not-send" in s.body, "credential file content leaked into body: ${s.body}")
            }
            val posts = seen.filter { it.method == "POST" }
            assertTrue(posts.all { it.contentType.orEmpty().startsWith("application/json") }, "POST Content-Type: $posts")
            val b1 = jsonBody(posts[0].body)
            assertEquals("Proc-Box", b1["hostname"]?.jsonPrimitive?.content)
            assertEquals("proc-box", b1["name"]?.jsonPrimitive?.content)
            assertEquals("monitor", b1["role"]?.jsonPrimitive?.content)
            assertEquals("from-record", b1["note"]?.jsonPrimitive?.content)
            val b2 = jsonBody(posts[1].body)
            assertEquals("explicit-box", b2["name"]?.jsonPrimitive?.content)
            assertEquals("rule", b2["role"]?.jsonPrimitive?.content)
        } finally {
            server.stop(0)
        }
    }
}
