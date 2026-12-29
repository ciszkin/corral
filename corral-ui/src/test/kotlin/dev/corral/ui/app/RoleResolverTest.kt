package dev.corral.ui.app

import dev.corral.ui.Capabilities
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoleResolverTest {

    @Test fun noDaemonCapabilityDefaultsToMonitor() {
        assertEquals(Role.MONITOR to RoleSource.DEFAULT_NO_CAPABILITY, resolveRole(RoleInputs(null)))
    }

    @Test fun daemonHostCapabilityClassifiesHost() {
        assertEquals(Role.HOST to RoleSource.DAEMON_CAPABILITY, resolveRole(RoleInputs(true)))
    }

    @Test fun daemonNonHostCapabilityClassifiesMonitor() {
        assertEquals(Role.MONITOR to RoleSource.DAEMON_CAPABILITY, resolveRole(RoleInputs(false)))
    }

    @Test fun localOverrideAppliesOnlyWhenTheDaemonSaysNothing() {
        assertEquals(Role.HOST to RoleSource.ENV_OVERRIDE, resolveRole(RoleInputs(null, Role.HOST)))
        assertEquals(Role.MONITOR to RoleSource.ENV_OVERRIDE, resolveRole(RoleInputs(null, Role.MONITOR)))
        assertEquals(
            Role.HOST to RoleSource.DAEMON_CAPABILITY,
            resolveRole(RoleInputs(true, Role.MONITOR)),
            "an explicit daemon HOST is not overridden by the local escape hatch",
        )
        assertEquals(
            Role.MONITOR to RoleSource.DAEMON_CAPABILITY,
            resolveRole(RoleInputs(false, Role.HOST)),
            "an explicit daemon MONITOR is never overridden",
        )
    }

    @Test fun roleOverrideParsesOnlyTheTwoWords() {
        assertEquals(Role.HOST, roleOverride(" host "))
        assertEquals(Role.MONITOR, roleOverride("MONITOR"))
        assertNull(roleOverride("admin"))
        assertNull(roleOverride(""))
        assertNull(roleOverride(null))
    }

    /**
     * A host may also run the console as a client, so the presence of a record or a preference file
     * must never promote or demote it. The resolver therefore reads nothing but [RoleInputs]; this
     * source scan keeps an I/O read from creeping in (no kotlin-reflect in this module).
     */
    @Test fun recordPresenceIsNotARoleInput() {
        val source = Path.of("src/main/kotlin/dev/corral/ui/app/RoleContract.kt").toFile().readText()
        listOf("getenv", "Path.of", "File(", "url", "record", "ui.conf").forEach {
            assertFalse(source.contains(it, ignoreCase = true), "role input leaked into resolver: $it")
        }
    }

    @Test fun monitorIntersectsAllDaemonCapabilitiesToFalse() {
        val daemon = Capabilities(true, true, true, true)
        assertEquals(Capabilities(false, false, false, false), effectiveCapabilities(Role.MONITOR, daemon))
    }

    @Test fun hostKeepsDaemonCapabilitiesAndNeverPromotesAFalseOne() {
        val daemon = Capabilities(true, false, true, true, daemonHost = true)
        val out = effectiveCapabilities(Role.HOST, daemon)
        assertTrue(out.canForceFree && !out.canSaveConfig && out.canControlEmulators && out.canInstallUpdate)
    }

    @Test fun legacyTwoCallSiteCapabilityConstructorsKeepTheirMeaning() {
        assertTrue(Capabilities(true).canSaveConfig && Capabilities(true).canInstallUpdate)
        assertFalse(Capabilities(false).canForceFree || Capabilities(false).canControlEmulators)
    }
}
