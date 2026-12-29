package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessFileTest {
    private val dir: Path = createTempDirectory("access-file")
    private fun file(content: String): Path =
        dir.resolve("access").also { Files.writeString(it, content) }

    @Test fun parsesBothTokensWithTolerantGrammar() {
        val t = AccessFile.load(file("# comment\r\nCORRAL_RULE_TOKEN = aa \r\nCORRAL_MONITOR_TOKEN=bb\r\n"))!!
        assertEquals("aa", t.ruleToken)
        assertEquals("bb", t.monitorToken)
    }

    @Test fun missingFileIsNotTokenMode() {
        assertNull(AccessFile.load(dir.resolve("absent")))
    }

    @Test fun malformedLinesAreIgnored() {
        val t = AccessFile.load(file("this line has no equals\n=orphan\nCORRAL_RULE_TOKEN=aa\n"))!!
        assertEquals("aa", t.ruleToken)
        assertNull(t.monitorToken)
    }

    @Test fun oneTokenLineLeavesTheOtherPrincipalUnmatched() {
        val t = AccessFile.load(file("CORRAL_RULE_TOKEN=aa\n"))!!
        assertEquals(DaemonRole.RULE, t.principalFor("aa")?.role)
        assertNull(t.principalFor("bb"))
        assertNull(t.principalFor(""))
        assertNull(t.principalFor(null))
    }

    @Test fun principalForMatchesOnlyTheExactToken() {
        val t = AccessFile.load(file("CORRAL_RULE_TOKEN=aa\nCORRAL_MONITOR_TOKEN=bb\n"))!!
        assertEquals(DaemonRole.RULE, t.principalFor("aa")?.role)
        assertEquals(DaemonRole.MONITOR, t.principalFor("bb")?.role)
        assertNull(t.principalFor("cc"))
        assertNull(t.principalFor(""))
        assertNull(t.principalFor(null))
        assertNull(t.principalFor("aa "))
    }

    @Test fun blankTokenLinesNeverMatch() {
        val t = AccessFile.load(file("CORRAL_RULE_TOKEN=\nCORRAL_MONITOR_TOKEN=   \n"))!!
        assertNull(t.principalFor(""))
        assertNull(t.principalFor("   "))
        assertNull(t.principalFor("CORRAL_RULE_TOKEN="))
    }

    @Test fun duplicateTokenLinesResolveByLastOccurrence() {
        val t = AccessFile.load(file(
            "CORRAL_RULE_TOKEN=rule-old\nCORRAL_RULE_TOKEN=rule-new\n" +
                "CORRAL_MONITOR_TOKEN=mon-old\nCORRAL_MONITOR_TOKEN=mon-new\n"))!!
        assertEquals("rule-new", t.ruleToken)
        assertEquals("mon-new", t.monitorToken)
        assertEquals(DaemonRole.RULE, t.principalFor("rule-new")?.role)
        assertEquals(DaemonRole.MONITOR, t.principalFor("mon-new")?.role)
        assertNull(t.principalFor("rule-old"))
        assertNull(t.principalFor("mon-old"))
    }

    @Test fun grantsAreExactSerialsAndStarMeansAll() {
        val listed = AccessFile.load(file(
            "CORRAL_RULE_TOKEN=aa\nCORRAL_MONITOR_TOKEN=bb\nCORRAL_MONITOR_SCREENSHOTS=ser-1, ser-2\n"))!!
        val monitor = listed.principalFor("bb")!!
        assertTrue(listed.grantFor(monitor, "ser-1"))
        assertTrue(listed.grantFor(monitor, "ser-2"))
        assertFalse(listed.grantFor(monitor, "ser-3"))
        assertFalse(listed.grantFor(monitor, "ser-"))

        val all = AccessFile.load(file(
            "CORRAL_MONITOR_TOKEN=bb\nCORRAL_MONITOR_SCREENSHOTS=*\n"))!!
        assertTrue(all.grantFor(all.principalFor("bb")!!, "anything"))

        val none = AccessFile.load(file("CORRAL_MONITOR_TOKEN=bb\n"))!!
        assertFalse(none.grantFor(none.principalFor("bb")!!, "ser-1"))

        val blank = AccessFile.load(file(
            "CORRAL_MONITOR_TOKEN=bb\nCORRAL_MONITOR_SCREENSHOTS=  \n"))!!
        assertFalse(blank.grantFor(blank.principalFor("bb")!!, "ser-1"))
    }

    @Test fun rulePrincipalNeverCarriesScreenshotGrants() {
        val t = AccessFile.load(file(
            "CORRAL_RULE_TOKEN=aa\nCORRAL_MONITOR_SCREENSHOTS=*\n"))!!
        assertFalse(t.grantFor(t.principalFor("aa")!!, "ser-1"))
    }

    @Test fun generatedTokensAreUrlSafe32BytesAndDistinct() {
        val a = AccessFile.generate()
        val b = AccessFile.generate()
        assertEquals(43, a.length)
        assertNotEquals(a, b)
        assertEquals(32, Base64.getUrlDecoder().decode(a).size)
        assertTrue(a.all { it.isLetterOrDigit() || it == '-' || it == '_' }, a)
        assertEquals(43, b.length)
    }

    @Test fun upsertCreatesTheFileWithOnlyTheTargetedRole() {
        val path = dir.resolve("nested/access")
        AccessFile.upsert(path, DaemonRole.RULE, "rule-one")
        val t = AccessFile.load(path)!!
        assertEquals("rule-one", t.ruleToken)
        assertNull(t.monitorToken)
    }

    @Test fun upsertReplacesOnlyTheTargetedLineAndKeepsTheOtherTokenByteForByte() {
        val path = file("# keep me\nCORRAL_RULE_TOKEN=rule-old\nCORRAL_MONITOR_TOKEN=monitor-keep\n")
        AccessFile.upsert(path, DaemonRole.RULE, "rule-new")
        val text = Files.readString(path)
        assertTrue(text.contains("# keep me"))
        assertTrue(text.contains("CORRAL_RULE_TOKEN=rule-new"))
        assertTrue(text.contains("CORRAL_MONITOR_TOKEN=monitor-keep"))
        assertFalse(text.contains("rule-old"))
        val t = AccessFile.load(path)!!
        assertEquals("rule-new", t.ruleToken)
        assertEquals("monitor-keep", t.monitorToken)
        assertEquals(DaemonRole.MONITOR, t.principalFor("monitor-keep")?.role)
    }

    @Test fun fingerprintChangesAfterUpsert() {
        val path = file("CORRAL_RULE_TOKEN=rule-one\nCORRAL_MONITOR_TOKEN=monitor-one\n")
        val before = AccessFile.load(path)!!.fingerprint()
        Thread.sleep(10)
        AccessFile.upsert(path, DaemonRole.MONITOR, "monitor-two")
        assertNotEquals(before, AccessFile.load(path)!!.fingerprint())
    }

    @Test fun writtenFileIsOwnerReadWriteOnlyOnPosix() {
        val path = dir.resolve("nested/access")
        AccessFile.upsert(path, DaemonRole.MONITOR, "monitor-one")
        val posix = runCatching { Files.getPosixFilePermissions(path) }.getOrNull() ?: return
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            posix,
        )
    }

    @Test fun defaultPathIsTheDocumentedHomeFile() {
        val previous = System.getProperty("corral.access.file")
        try {
            System.clearProperty("corral.access.file")
            assertEquals(
                Path.of(System.getProperty("user.home"), ".config", "corral", "access"),
                AccessFile.defaultPath(),
            )
            System.setProperty("corral.access.file", "/tmp/test-access")
            assertEquals(Path.of("/tmp/test-access"), AccessFile.defaultPath())
        } finally {
            if (previous == null) System.clearProperty("corral.access.file")
            else System.setProperty("corral.access.file", previous)
        }
    }
}
