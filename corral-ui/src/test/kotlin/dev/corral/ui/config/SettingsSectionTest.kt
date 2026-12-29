package dev.corral.ui.config

import dev.corral.ui.app.Role
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsSectionTest {
    private fun response(updateRepo: String) = ConfigResponse(
        settings = emptyList(),
        rules = ConfigRules(),
        rulesPath = "/home/u/.config/corral/rules",
        envPath = "/home/u/.config/corral/daemon.env",
        updateRepo = updateRepo,
    )

    @Test fun updateSourceRowShowsTheDaemonsValue() {
        assertEquals("acme/corral", updateRepoText(response("acme/corral"), "unknown"))
    }

    @Test fun anOldDaemonWithoutTheFieldShowsThePlaceholder() {
        assertEquals("unknown", updateRepoText(response(""), "unknown"))
    }

    @Test fun aMismatchedConsoleVersionExplainsItself() {
        val hint = versionMismatchHint("0.1.0", "0.1.1", Role.HOST)
        assertNotNull(hint)
        assertTrue(hint.contains("0.1.0") && hint.contains("0.1.1"), hint)
        assertTrue(hint.contains("restart the console"), hint)
    }

    @Test fun monitorVersionSkewDoesNotSuggestALocalRestart() {
        val hint = versionMismatchHint("0.1.0", "0.1.1", Role.MONITOR)
        assertNotNull(hint)
        assertTrue(hint.contains("0.1.0") && hint.contains("0.1.1"), hint)
        assertFalse(hint.contains("restart the console"), hint)
        assertFalse(hint.contains("restarting the console"), hint)
        assertTrue(hint.contains("another machine"), hint)
    }

    @Test fun hostVersionSkewKeepsTheExistingLocalRestartAdvice() {
        assertTrue(versionMismatchHint("0.1.0", "0.1.1", Role.HOST)!!.contains("restart the console"))
    }

    @Test fun equalOrDevVersionsHaveNothingToExplain() {
        assertNull(versionMismatchHint("0.1.1", "0.1.1", Role.HOST))
        assertNull(versionMismatchHint("", "0.1.1", Role.HOST))
        assertNull(versionMismatchHint("0.1.0", " ", Role.HOST))
        assertNull(versionMismatchHint("0.0.0-dev", "0.1.1", Role.HOST))
        assertNull(versionMismatchHint("0.1.0", "0.0.0-dev", Role.HOST))
    }

    /** D9's update row: in demo mode there is no Check and no Install — the row says why instead. */
    @Test fun aDemoNeverOffersCheckOrInstall() {
        assertTrue(updateControlsAvailable(demo = false), "a real daemon keeps both controls")
        assertFalse(updateControlsAvailable(demo = true), "a demo makes no network call (I5)")
    }

    /**
     * The switch's load rule. The daemon treats only an explicit `off` as disabled, so its documented
     * on-by-default flag and every value it would reject (unset, blank, garbage) must all read ON —
     * a switch that showed OFF for garbage would contradict the running daemon.
     */
    @Test fun theUpdateCheckSwitchReadsOnUnlessTheStoreSaysOff() {
        listOf("on", "ON", " On ", "", "  ", "maybe", "false", "0").forEach { stored ->
            assertTrue(updateCheckEnabled(stored), "must read ON for \"$stored\"")
        }
        listOf("off", "OFF", " Off\n").forEach { stored ->
            assertFalse(updateCheckEnabled(stored), "must read OFF for \"$stored\"")
        }
    }

    /** A flip stores the two literals the config API validates; it never writes a third spelling. */
    @Test fun flippingTheUpdateCheckSwitchWritesOnOrOff() {
        assertEquals("on", updateCheckValue(true))
        assertEquals("off", updateCheckValue(false))
    }

    @Test fun previewNamesBothKeysInInstallerOrder() {
        val text = connectionPreviewText("http://corral-lab:8798", "tcp:corral-lab:5037")
        assertTrue(text.indexOf("CORRAL_URL=") < text.indexOf("ADB_SERVER_SOCKET="), text)
        assertFalse(text.contains("TOKEN", ignoreCase = true), "the record never carries a credential")
        assertFalse(text.contains("\r"), "owned lines are LF-only")
    }

    @Test fun envWarningNamesTheShadowingVariables() {
        assertEquals("", envShadowText(emptyList()))
        assertTrue(envShadowText(listOf("CORRAL_URL")).contains("CORRAL_URL"))
        val both = envShadowText(listOf("CORRAL_URL", "ADB_SERVER_SOCKET"))
        assertTrue(both.contains("CORRAL_URL"))
        assertTrue(both.contains("ADB_SERVER_SOCKET"))
        assertTrue(both.contains("does not change the CLI"), both)
    }
}
