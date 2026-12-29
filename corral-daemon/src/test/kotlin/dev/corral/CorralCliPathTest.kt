package dev.corral

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CorralCliPathTest {
    @Test fun percentEncodesSpaces() {
        assertEquals("Wide%20AVD", pathSegment("Wide AVD"))
    }

    @Test fun leavesSafeNamesAlone() {
        assertEquals("Pixel_6", pathSegment("Pixel_6"))
    }

    @Test fun encodesLiteralPlus() {
        assertEquals("a%2Bb", pathSegment("a+b"))
    }

    @Test fun encodesSlash() {
        assertEquals("a%2Fb", pathSegment("a/b"))
    }

    @Test fun deviceDecodeToleratesFieldsANewerDaemonAdds() {
        val devices = decodeDeviceList("""[{"serial":"emulator-5554","state":"offline","futureField":1}]""")
        assertEquals("emulator-5554", devices.single().serial)
    }

    @Test fun repoFlagAcceptsOnlyOwnerSlashName() {
        assertTrue(validRepo("ciszkin/corral"))
        assertFalse(validRepo("ciszkin"))
        assertFalse(validRepo("a/b/c"))
        assertFalse(validRepo("cisz kin/corral"))
        assertFalse(validRepo("ciszkin/"))
        assertFalse(validRepo("/corral"))
    }

    @Test fun repoFlagAcceptsSpaceAndEqualsFormsAndTheLastWins() {
        assertEquals(RepoFlag(false, null), parseRepoFlag(listOf("--apply")))
        assertEquals(RepoFlag(true, "a/b"), parseRepoFlag(listOf("--repo", "a/b")))
        assertEquals(RepoFlag(true, "a/b"), parseRepoFlag(listOf("--repo=a/b")))
        assertEquals(RepoFlag(true, "c/d"), parseRepoFlag(listOf("--repo", "a/b", "--repo=c/d")))
        assertEquals(RepoFlag(true, ""), parseRepoFlag(listOf("--repo=")))
        assertEquals(RepoFlag(true, null), parseRepoFlag(listOf("--repo")))
    }

    @Test fun authStatusesMapToTheCliMessages() {
        assertEquals(MISSING_ACCESS_TOKEN_MESSAGE, daemonAuthMessage(401))
        assertEquals(
            "corral: no or wrong access token (~/.config/corral/access; copy the daemon host's CORRAL_RULE_TOKEN)",
            daemonAuthMessage(401, MISSING_TOKEN_BODY),
        )
        assertEquals(ROLE_FORBIDDEN_MESSAGE, daemonAuthMessage(403, "corral: monitor cannot lease:write"))
        assertEquals("corral: this token's role may not do that", ROLE_FORBIDDEN_MESSAGE)
        assertEquals(
            "corral: monitor cannot lease:write",
            daemonAuthMessage(403, "corral: monitor cannot lease:write\n", passForbiddenBody = true),
        )
        assertEquals(ROLE_FORBIDDEN_MESSAGE, daemonAuthMessage(403, "  ", passForbiddenBody = true))
        assertEquals(null, daemonAuthMessage(409, """{"busy":[]}""", passForbiddenBody = true))
        assertEquals(null, daemonAuthMessage(500, "boom"))
    }

    @Test fun httpFailuresNameTheDaemonStatusAndBodyAndKeep409Busy() {
        assertEquals("daemon answered HTTP 503: boom", daemonHttpFailureLine(503, "boom\n"))
        assertEquals("daemon answered HTTP 500: ", daemonHttpFailureLine(500))
        assertEquals("daemon answered HTTP 500: boom", claimFailureLine(Selector(), 500, "boom"))
        val busy = claimFailureLine(Selector(model = "Nope"), 409, """{"busy":[],"matching":0}""")
        assertTrue("no connected device matches" in busy, busy)
    }

    @Test fun doctorAuthFailureLineNamesTheCauseAndAccessFileHint() {
        val host401 = doctorAuthFailureLine(401, "http://h:8798", deviceHost = false)
        assertTrue("daemon: FAIL" in host401, host401)
        assertTrue("no or wrong access token" in host401, host401)
        assertTrue("~/.config/corral/access" in host401, host401)
        assertFalse("unreachable" in host401, host401)
        assertFalse("daemon host" in host401, host401)

        val dev401 = doctorAuthFailureLine(401, "http://h:8798", deviceHost = true)
        assertTrue("no or wrong access token" in dev401, dev401)
        assertTrue("~/.config/corral/access" in dev401, dev401)
        assertTrue("daemon host's CORRAL_RULE_TOKEN" in dev401, dev401)
        assertFalse("unreachable" in dev401, dev401)

        val host403 = doctorAuthFailureLine(403, "http://h:8798", deviceHost = false)
        assertTrue("this token's role may not do that" in host403, host403)
        assertTrue("~/.config/corral/access" in host403, host403)
        assertFalse("unreachable" in host403, host403)
    }
}
