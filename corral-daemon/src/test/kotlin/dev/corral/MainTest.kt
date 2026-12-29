package dev.corral

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainTest {
    @Test fun parsePortAcceptsTheBindableRange() {
        assertEquals(8798, parsePort("8798"))
        assertEquals(1024, parsePort("1024"))
        assertEquals(65535, parsePort("65535"))
    }

    @Test fun parsePortRejectsOutOfRangeAndGarbage() {
        assertNull(parsePort("0")); assertNull(parsePort("1")); assertNull(parsePort("22"))
        assertNull(parsePort("1023")); assertNull(parsePort("65536"))
        assertNull(parsePort("")); assertNull(parsePort("not-a-number"))
    }

    @Test fun resolvePortFallsBackToEnvThenDefault() {
        fun cfg(file: String, inherited: String) = DaemonConfig(
            fileValues = mapOf("CORRAL_PORT" to file),
            inherited = mapOf("CORRAL_PORT" to inherited))
        assertEquals(9000, resolvePort(cfg("abc", "9000")))   // env wins over the bad file value
        assertEquals(9000, resolvePort(cfg("22", "9000")))    // a privileged file port is skipped too
        assertEquals(8798, resolvePort(cfg("abc", "0")))      // env also bad -> built-in default
        assertEquals(9001, resolvePort(cfg("9001", "9000")))  // good file value is kept
    }

    @Test fun resolveDbPathFallsBackWhenTheFileValueIsUnusable() {
        val dir = createTempDirectory("db")
        val f = Files.createFile(dir.resolve("f"))                 // nearest existing ancestor is a file
        val good = dir.resolve("nested/corral.db").toString()      // nearest existing ancestor is a writable dir
        val cfg = DaemonConfig(
            fileValues = mapOf("CORRAL_DB" to "$f/child/corral.db"),
            inherited = mapOf("CORRAL_DB" to good))
        assertEquals(Path.of(good), resolveDbPath(cfg))

        val bothBad = DaemonConfig(
            fileValues = mapOf("CORRAL_DB" to "$f/child/corral.db"),
            inherited = mapOf("CORRAL_DB" to "relative/db"))
        assertEquals(Path.of(System.getProperty("user.home"), ".corral", "corral.db"), resolveDbPath(bothBad))
    }

    @Test fun resolveAdbFallsBackWhenPathShapedButNotExecutable() {
        val bad = DaemonConfig(
            fileValues = mapOf("CORRAL_ADB" to "../x"),
            inherited = mapOf("CORRAL_ADB" to "adb"))
        assertEquals("adb", resolveAdb(bad))

        val exe = Files.createTempFile("adb", "").also { it.toFile().setExecutable(true) }
        assertEquals(exe.toAbsolutePath().toString(),
            resolveAdb(DaemonConfig(fileValues = mapOf("CORRAL_ADB" to exe.toAbsolutePath().toString()))))

        assertEquals("adb", resolveAdb(DaemonConfig(fileValues = mapOf("CORRAL_ADB" to "adb"))))
    }

    @Test fun resolveAdbKeepsAnEnvProvidedPathSoDoctorCanSurfaceIt() {
        val envOnly = DaemonConfig(fileValues = emptyMap(), inherited = mapOf("CORRAL_ADB" to "/gone/adb.real"))
        assertEquals("/gone/adb.real", resolveAdb(envOnly))   // bad value came from env, not the file
    }

    @Test fun dbPathUsableRejectsParentlessRelativeAndDirectoryPaths() {
        assertFalse(dbPathUsable("/"))                     // parentless path is a directory, not a DB
        assertFalse(dbPathUsable("relative/x"))            // not absolute
        val dir = createTempDirectory("db")
        assertFalse(dbPathUsable(dir.toString()))          // existing directory, not a DB file
        assertTrue(dbPathUsable(dir.resolve("nested/corral.db").toString()))
    }

    @Test fun stdioIsOptInOnly() {
        assertFalse(stdioMode(emptyArray()))
        assertFalse(stdioMode(arrayOf("--port=9000")))
        assertTrue(stdioMode(arrayOf("--stdio")))
    }

    /** The shipped default: with CORRAL_BIND unset the HTTP listener is loopback-only. */
    @Test fun defaultServerBindsLoopbackOnAnEphemeralPort() = runBlocking {
        val env = AppEnv({ emptyList() }, LeaseManager({ emptyList() }, null))
        val server = daemonServer(0, env).start(wait = false)
        try {
            val connectors = server.engine.resolvedConnectors()
            assertEquals(listOf("127.0.0.1"), connectors.map { it.host }.distinct())
            assertTrue(connectors.all { it.port > 0 })
        } finally {
            server.stop(0, 0)
        }
    }

    @Test fun listenerPlanKeepsLoopbackForSpecificBindAndIsSingleForLoopbackOrWildcard() {
        assertEquals(listOf("127.0.0.1"), ListenerPlan(8798).tcpHosts)
        assertEquals(null, ListenerPlan(8798).extraHost)

        val specific = ListenerPlan(8798, bindHost = "100.64.24.55")
        assertEquals(listOf("127.0.0.1", "100.64.24.55"), specific.tcpHosts)
        assertEquals("100.64.24.55", specific.extraHost)

        listOf("0.0.0.0", "::", "localhost", "LOCALHOST", "localhost.", "127.0.0.1").forEach { bind ->
            val plan = ListenerPlan(8798, bindHost = bind)
            assertEquals(listOf(bind), plan.tcpHosts, "single connector for canonical/$bind")
            assertEquals(null, plan.extraHost)
        }
        listOf("127.0.0.2", "127.1.2.3", "::1").forEach { bind ->
            val plan = ListenerPlan(8798, bindHost = bind)
            assertEquals(listOf("127.0.0.1", bind), plan.tcpHosts,
                "loopback alias $bind uses the dual-connector rule")
            assertEquals(bind, plan.extraHost)
        }
    }

    /**
     * Finding 4: an unavailable specific bind does not take the loopback listener down. The extra
     * connector logs one ASCII retry line (no stack trace) while loopback serves immediately.
     */
    @Test fun unavailableExtraBindKeepsLoopbackServingAndLogsRetry() = runBlocking {
        val err = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        try {
            val env = AppEnv({ emptyList() }, LeaseManager({ emptyList() }, null))
            val server = daemonServer(0, env, ListenerPlan(0, bindHost = "192.0.2.1")).start(wait = false)
            try {
                val connectors = server.engine.resolvedConnectors()
                assertEquals(listOf("127.0.0.1"), connectors.map { it.host }.distinct(),
                    "loopback is the primary listener and is up immediately")
                assertTrue(connectors.all { it.port > 0 })
                val deadline = System.nanoTime() + 15_000_000_000L
                while (System.nanoTime() < deadline && !err.toString(Charsets.UTF_8).contains("not available yet"))
                    delay(50)
                val logs = err.toString(Charsets.UTF_8)
                assertTrue(logs.contains("corral: CORRAL_BIND 192.0.2.1 not available yet"), "retry line missing: $logs")
                assertTrue(logs.contains("- retrying; loopback stays up"), logs)
                assertFalse(logs.contains("\tat "), "no stack trace may reach stderr: $logs")
                assertTrue(logs.all { it.code < 128 }, "stderr log must be ASCII: $logs")
            } finally {
                server.stop(0, 0)
            }
        } finally {
            System.setErr(original)
        }
    }

    /** The extra-listener engine path itself starts and stops cleanly on an available address. */
    @Test fun extraListenerEngineStartsOnAnAvailableAddress() = runBlocking {
        val env = AppEnv({ emptyList() }, LeaseManager({ emptyList() }, null))
        val server = extraListener("127.0.0.1", 0, env, HostAllowList.loopbackOnly)
        try {
            val connectors = server.engine.resolvedConnectors()
            assertEquals(listOf("127.0.0.1"), connectors.map { it.host }.distinct())
            assertTrue(connectors.all { it.port > 0 })
        } finally {
            server.stop(0, 0)
        }
    }
}
