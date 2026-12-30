package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WhitelistTest {
    private val dir: Path = createTempDirectory("whitelist").resolve("whitelist.d")
    private fun entry(
        name: String = "agent-1",
        ip: String = "100.64.0.1",
        role: DaemonRole = DaemonRole.MONITOR,
        enabled: Boolean = true,
        created: String = "2026-12-29T00:00:00Z",
        hostname: String = "agent-1.tailnet",
        note: String = "desk box",
    ) = MachineEntry(name, ip, role, enabled, created, hostname, note)

    @Test fun toleratesCommentsCrlfQuotesAndMalformedLines() {
        Files.createDirectories(dir)
        Files.writeString(
            dir.resolve("agent-1"),
            "# a comment\r\n" +
                "CORRAL_MACHINE_NAME = \"agent-1\"\r\n" +
                "CORRAL_MACHINE_IP='100.64.0.1' # trailing\r\n" +
                "CORRAL_MACHINE_ROLE=monitor\r\n" +
                "malformed line without equals\r\n" +
                "=orphan\r\n" +
                "CORRAL_MACHINE_ENABLED=false\r\n" +
                "CORRAL_MACHINE_CREATED=2026-12-29T00:00:00Z\r\n" +
                "CORRAL_MACHINE_HOSTNAME=agent-1.tailnet\r\n" +
                "CORRAL_MACHINE_NOTE=desk box\r\n" +
                "CORRAL_MACHINE_UNKNOWN=keep-me\r\n",
        )
        val loaded = Whitelist.load(dir)
        assertEquals(1, loaded.size)
        val e = loaded.getValue("agent-1")
        assertEquals("agent-1", e.name)
        assertEquals("100.64.0.1", e.ip)
        assertEquals(DaemonRole.MONITOR, e.role)
        assertFalse(e.enabled)
        assertEquals("2026-12-29T00:00:00Z", e.created)
        assertEquals("agent-1.tailnet", e.hostname)
        assertEquals("desk box", e.note)
    }

    @Test fun unknownKeysCommentsAndMalformedLinesSurviveRewrite() {
        Files.createDirectories(dir)
        val file = dir.resolve("agent-1")
        Files.writeString(
            file,
            "# keep this comment\n" +
                "CORRAL_MACHINE_NAME=agent-1\n" +
                "CORRAL_MACHINE_IP=100.64.0.1\n" +
                "CORRAL_MACHINE_ROLE=monitor\n" +
                "CORRAL_MACHINE_ENABLED=true\n" +
                "this line is malformed\n" +
                "CORRAL_MACHINE_UNKNOWN=keep-me\n",
        )
        assertTrue(Whitelist.setEnabled(dir, "agent-1", false))
        val text = Files.readString(file)
        assertTrue(text.contains("# keep this comment"), text)
        assertTrue(text.contains("this line is malformed"), text)
        assertTrue(text.contains("CORRAL_MACHINE_UNKNOWN=keep-me"), text)
        assertTrue(text.contains("CORRAL_MACHINE_ENABLED=false"), text)
        assertFalse(text.contains("CORRAL_MACHINE_ENABLED=true"), text)

        Files.writeString(
            file,
            "# keep this comment\n" +
                "CORRAL_MACHINE_NAME=agent-1\n" +
                "CORRAL_MACHINE_IP=100.64.0.1\n" +
                "CORRAL_MACHINE_ROLE=monitor\n" +
                "CORRAL_MACHINE_ENABLED=true\n" +
                "this line is malformed\n" +
                "CORRAL_MACHINE_UNKNOWN=keep-me\n",
        )
        Whitelist.write(dir, entry(name = "agent-1", note = "updated"))
        val after = Files.readString(file)
        assertTrue(after.contains("# keep this comment"), after)
        assertTrue(after.contains("this line is malformed"), after)
        assertTrue(after.contains("CORRAL_MACHINE_UNKNOWN=keep-me"), after)
        assertEquals("updated", Whitelist.load(dir).getValue("agent-1").note)
    }

    @Test fun validNameAcceptsAndRejects() {
        assertTrue(Whitelist.validName("agent-1"))
        assertTrue(Whitelist.validName("a"))
        assertTrue(Whitelist.validName("a".repeat(63)))
        assertFalse(Whitelist.validName("A"))
        assertFalse(Whitelist.validName("../x"))
        assertFalse(Whitelist.validName(""))
        assertFalse(Whitelist.validName("a".repeat(64)))
        assertFalse(Whitelist.validName("."))
        assertFalse(Whitelist.validName(".."))
        assertFalse(Whitelist.validName("a/b"))
        assertFalse(Whitelist.validName("a\\b"))
        assertFalse(Whitelist.validName("-a"))
    }

    @Test fun normalizeIpAcceptsOnlyLiteralsAndNormalizes() {
        assertEquals("100.64.0.1", Whitelist.normalizeIp("100.64.0.1"))
        assertEquals("100.64.0.1", Whitelist.normalizeIp(" 100.64.0.1 "))
        val v6 = Whitelist.normalizeIp("fd7a:115c:a1e0::1")
        assertNotNull(v6)
        assertEquals(v6, Whitelist.normalizeIp("FD7A:115C:A1E0:0:0:0:0:1"))
        assertTrue(v6.contains(":"), v6)
        assertNull(Whitelist.normalizeIp("example.com"))
        assertNull(Whitelist.normalizeIp("100.64.0.0/24"))
        assertNull(Whitelist.normalizeIp(""))
        assertNull(Whitelist.normalizeIp("   "))
        assertNull(Whitelist.normalizeIp("not-an-ip"))
        assertNull(Whitelist.normalizeIp("999.1.1.1"))
        assertNull(Whitelist.normalizeIp("fe80::1%eth0"))
    }

    @Test fun writeThenLoadRoundTripsAndLeavesForeignFileByteIdentical() {
        Files.createDirectories(dir)
        val foreign = dir.resolve("README.txt")
        val foreignBytes = "# foreign file\r\nnot a machine\r\n".toByteArray()
        Files.write(foreign, foreignBytes)

        val e = entry()
        Whitelist.write(dir, e)

        val loaded = Whitelist.load(dir)
        assertEquals(setOf("agent-1"), loaded.keys)
        assertEquals(e, loaded.getValue("agent-1"))
        assertTrue(foreignBytes.contentEquals(Files.readAllBytes(foreign)))
        assertTrue(Files.isRegularFile(dir.resolve("agent-1")))
    }

    @Test fun writtenFileIsOwnerReadWriteOnlyOnPosix() {
        Whitelist.write(dir, entry())
        val posix = runCatching { Files.getPosixFilePermissions(dir.resolve("agent-1")) }.getOrNull() ?: return
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            posix,
        )
    }

    @Test fun loadSkipsInvalidOrIncompleteEntries() {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("no-ip"), "CORRAL_MACHINE_NAME=no-ip\nCORRAL_MACHINE_ROLE=monitor\n")
        Files.writeString(dir.resolve("bad-ip"), "CORRAL_MACHINE_NAME=bad-ip\nCORRAL_MACHINE_IP=example.com\nCORRAL_MACHINE_ROLE=monitor\n")
        Files.writeString(dir.resolve("bad-role"), "CORRAL_MACHINE_NAME=bad-role\nCORRAL_MACHINE_IP=100.64.0.2\nCORRAL_MACHINE_ROLE=admin\n")
        Files.writeString(dir.resolve("mismatch"), "CORRAL_MACHINE_NAME=other\nCORRAL_MACHINE_IP=100.64.0.3\nCORRAL_MACHINE_ROLE=rule\n")
        Files.writeString(dir.resolve("README.txt"), "CORRAL_MACHINE_NAME=README.txt\nCORRAL_MACHINE_IP=100.64.0.4\nCORRAL_MACHINE_ROLE=rule\n")
        Whitelist.write(dir, entry(name = "good", ip = "100.64.0.5", role = DaemonRole.RULE))
        val loaded = Whitelist.load(dir)
        assertEquals(setOf("good"), loaded.keys)
        assertEquals(DaemonRole.RULE, loaded.getValue("good").role)
    }

    @Test fun absentDirLoadsEmptyAndFingerprintIsZero() {
        assertTrue(Whitelist.load(dir).isEmpty())
        assertEquals(0L, Whitelist.fingerprintOf(dir))
    }

    @Test fun setEnabledFlipsOnlyTheEnabledLine() {
        Whitelist.write(dir, entry(enabled = true))
        val file = dir.resolve("agent-1")
        val before = Files.readAllLines(file)
        assertTrue(Whitelist.setEnabled(dir, "agent-1", false))
        val after = Files.readAllLines(file)
        assertFalse(Whitelist.load(dir).getValue("agent-1").enabled)
        assertEquals(before.size, after.size)
        for (i in before.indices) {
            if (before[i].startsWith("CORRAL_MACHINE_ENABLED=")) {
                assertEquals("CORRAL_MACHINE_ENABLED=false", after[i])
            } else {
                assertEquals(before[i], after[i])
            }
        }
        assertTrue(Whitelist.setEnabled(dir, "agent-1", true))
        assertTrue(Whitelist.load(dir).getValue("agent-1").enabled)
        assertFalse(Whitelist.setEnabled(dir, "missing", true))
        assertFalse(Whitelist.setEnabled(dir, "../x", true))
    }

    @Test fun removeDeletesOnlyNamedFile() {
        Whitelist.write(dir, entry(name = "agent-1"))
        Whitelist.write(dir, entry(name = "agent-2", ip = "100.64.0.2"))
        val foreign = dir.resolve("README.txt")
        Files.writeString(foreign, "keep\n")
        assertTrue(Whitelist.remove(dir, "agent-1"))
        assertFalse(Files.exists(dir.resolve("agent-1")))
        assertTrue(Files.exists(dir.resolve("agent-2")))
        assertTrue(Files.exists(foreign))
        assertFalse(Whitelist.remove(dir, "agent-1"))
        assertFalse(Whitelist.remove(dir, "../x"))
        assertEquals(setOf("agent-2"), Whitelist.load(dir).keys)
    }

    @Test fun matchReturnsEnabledExactIpEntryOnly() {
        Whitelist.write(dir, entry(name = "agent-1", ip = "100.64.0.1", enabled = true))
        Whitelist.write(dir, entry(name = "agent-2", ip = "100.64.0.2", enabled = false))
        Whitelist.write(dir, entry(name = "agent-6", ip = "fd7a:115c:a1e0::1", role = DaemonRole.RULE))

        assertEquals("agent-1", Whitelist.match(dir, "100.64.0.1")?.name)
        assertNull(Whitelist.match(dir, "100.64.0.2"))
        assertNull(Whitelist.match(dir, "100.64.0.9"))
        assertNull(Whitelist.match(dir, "not-an-ip"))
        assertEquals("agent-6", Whitelist.match(dir, "FD7A:115C:A1E0:0:0:0:0:1")?.name)
        assertEquals(DaemonRole.RULE, Whitelist.match(dir, "fd7a:115c:a1e0::1")?.role)
        assertNull(Whitelist.match(dir.resolve("absent"), "100.64.0.1"))
    }

    @Test fun fingerprintChangesOnWriteRemoveAndEnable() {
        assertEquals(0L, Whitelist.fingerprintOf(dir))
        Thread.sleep(10)
        Whitelist.write(dir, entry(name = "agent-1"))
        val afterWrite = Whitelist.fingerprintOf(dir)
        assertNotEquals(0L, afterWrite)
        Thread.sleep(10)
        Whitelist.setEnabled(dir, "agent-1", false)
        val afterEnable = Whitelist.fingerprintOf(dir)
        assertNotEquals(afterWrite, afterEnable)
        Thread.sleep(10)
        Whitelist.write(dir, entry(name = "agent-2", ip = "100.64.0.2"))
        val afterSecond = Whitelist.fingerprintOf(dir)
        assertNotEquals(afterEnable, afterSecond)
        Thread.sleep(10)
        Whitelist.remove(dir, "agent-2")
        val afterRemove = Whitelist.fingerprintOf(dir)
        assertNotEquals(afterSecond, afterRemove)
    }

    @Test fun hostnameErrorRejectsAmbiguousTextAndNormalizeTrims() {
        assertNull(Whitelist.hostnameError("agent-1.tailnet"))
        assertNull(Whitelist.hostnameError(" agent-1.tailnet "))
        assertNull(Whitelist.hostnameError("h".repeat(253)))
        assertNull(Whitelist.hostnameError("\"host"))
        assertNull(Whitelist.hostnameError("host'"))
        assertEquals("agent-1.tailnet", Whitelist.normalizeHostname(" agent-1.tailnet "))
        assertEquals("agent-1.tailnet", Whitelist.normalizeHostname("agent-1.tailnet"))
        assertNotNull(Whitelist.hostnameError(""))
        assertNotNull(Whitelist.hostnameError("   "))
        assertEquals(
            "hostname must not be blank",
            Whitelist.hostnameError("   "),
        )
        assertEquals("hostname must be at most 253 characters", Whitelist.hostnameError("h".repeat(254)))
        assertEquals("hostname must not contain control characters", Whitelist.hostnameError("host\nname"))
        assertEquals("hostname must not contain control characters", Whitelist.hostnameError("ho\u007Fst"))
        assertEquals("hostname must not contain '#'", Whitelist.hostnameError("host#tag"))
        assertEquals("hostname must not contain '#'", Whitelist.hostnameError("#host"))
        assertEquals("hostname must not be wrapped in matching quotes", Whitelist.hostnameError("\"host\""))
        assertEquals("hostname must not be wrapped in matching quotes", Whitelist.hostnameError("'host'"))
        assertNull(Whitelist.normalizeHostname("host#tag"))
    }

    @Test fun writtenHostnameRoundTripsThroughReload() {
        Whitelist.write(dir, entry(hostname = "agent-1.tailnet"))
        assertEquals("agent-1.tailnet", Whitelist.load(dir).getValue("agent-1").hostname)
    }

    @Test fun defaultDirHonorsSystemPropertyOverride() {
        val previous = System.getProperty("corral.whitelist.dir")
        try {
            System.clearProperty("corral.whitelist.dir")
            assertEquals(
                Path.of(System.getProperty("user.home"), ".config", "corral", "whitelist.d"),
                Whitelist.defaultDir(),
            )
            System.setProperty("corral.whitelist.dir", "/tmp/test-whitelist.d")
            assertEquals(Path.of("/tmp/test-whitelist.d"), Whitelist.defaultDir())
        } finally {
            if (previous == null) System.clearProperty("corral.whitelist.dir")
            else System.setProperty("corral.whitelist.dir", previous)
        }
    }
}
