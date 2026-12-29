package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessCliTest {
    private val dir: Path = createTempDirectory("access-cli")
    private val path: Path get() = dir.resolve("access")

    @Test fun bearerHeaderComesFromTheRuleToken() {
        AccessFile.upsert(path, DaemonRole.RULE, "rule-one")
        assertEquals("rule-one", accessRuleToken(path))
        assertEquals("Bearer rule-one", bearerAuthorization(accessRuleToken(path)))
    }

    @Test fun noAccessFileMeansNoBearerHeader() {
        assertNull(accessRuleToken(dir.resolve("absent")))
        assertNull(bearerAuthorization(null))
    }

    @Test fun aMonitorOnlyFileGivesTheCliNoRuleToken() {
        AccessFile.upsert(path, DaemonRole.MONITOR, "monitor-one")
        assertNull(accessRuleToken(path))
        assertNull(bearerAuthorization(accessRuleToken(path)))
    }

    @Test fun mintOnAMissingFileCreatesBothTokensWithOwnerOnlyPermissions() {
        val token = mintAccess(path, DaemonRole.MONITOR)
        val table = AccessFile.load(path)!!
        assertEquals(43, token.length)
        assertEquals(token, table.monitorToken)
        assertEquals(43, table.ruleToken!!.length)
        assertNotEquals(token, table.ruleToken)
        runCatching { Files.getPosixFilePermissions(path) }.getOrNull()?.let {
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), it)
        }
    }

    @Test fun mintNeverOverwritesAnExistingToken() {
        Files.writeString(path, "${AccessFile.RULE_KEY}=rule-keep\n")
        val monitor = mintAccess(path, DaemonRole.MONITOR)
        val table = AccessFile.load(path)!!
        assertEquals("rule-keep", table.ruleToken)
        assertEquals(monitor, table.monitorToken)
        // and minting the role that already exists returns it unchanged
        assertEquals("rule-keep", mintAccess(path, DaemonRole.RULE))
        assertEquals("rule-keep", AccessFile.load(path)!!.ruleToken)
    }

    @Test fun rotateChangesOnlyTheRequestedLine() {
        Files.writeString(path,
            "# operator note\n${AccessFile.RULE_KEY}=rule-keep\n${AccessFile.MONITOR_KEY}=monitor-old\n")
        val rotated = rotateAccess(path, DaemonRole.MONITOR)
        val table = AccessFile.load(path)!!
        assertEquals("rule-keep", table.ruleToken)
        assertEquals(rotated, table.monitorToken)
        assertNotEquals("monitor-old", rotated)
        assertTrue(Files.readString(path).contains("# operator note"))
        assertEquals(DaemonRole.MONITOR, table.principalFor(rotated)?.role)
    }

    @Test fun rotateOnAMissingFileCreatesBothAndRotatesOne() {
        val rotated = rotateAccess(path, DaemonRole.RULE)
        val table = AccessFile.load(path)!!
        assertEquals(rotated, table.ruleToken)
        assertEquals(43, table.monitorToken!!.length)
    }

    @Test fun accessRoleDefaultsToMonitorAndRejectsGarbage() {
        assertEquals(DaemonRole.MONITOR, accessRole(emptyList()))
        assertEquals(DaemonRole.MONITOR, accessRole(listOf("--role", "monitor")))
        assertEquals(DaemonRole.MONITOR, accessRole(listOf("--role=monitor")))
        assertEquals(DaemonRole.RULE, accessRole(listOf("--role", "rule")))
        assertEquals(DaemonRole.RULE, accessRole(listOf("--role=rule")))
        assertNull(accessRole(listOf("--role=owner")))
        assertNull(accessRole(listOf("--role")))
        assertNull(accessRole(listOf("monitor")))
        assertEquals(DaemonRole.RULE, accessRole(listOf("--role=monitor", "--role=rule"))) // last wins
    }
}
