package dev.corral.ui.data

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class LinkResolverTest {

    private val default = Prefs().url

    private fun record(content: String): Path =
        createTempDirectory("linkresolver").resolve("url").also { Files.writeString(it, content) }

    @Test fun argvBeatsEnvRecordAndPrefs() = assertEquals(
        LinkResolution("http://arg:1", LinkSource.ARG),
        LinkResolver.resolve("http://arg:1", "http://env:2", "http://record:3", "http://prefs:4", default),
    )

    @Test fun envShadowsBothRecordAndPrefs() = assertEquals(
        LinkResolution("http://env:2", LinkSource.ENV),
        LinkResolver.resolve(null, "http://env:2", "http://record:3", "http://prefs:4", default),
    )

    @Test fun recordShadowsPrefs() = assertEquals(
        LinkResolution("http://record:3", LinkSource.RECORD),
        LinkResolver.resolve(null, null, "http://record:3", "http://prefs:4", default),
    )

    @Test fun prefsShadowsTheDefault() = assertEquals(
        LinkResolution("http://prefs:4", LinkSource.PREFS),
        LinkResolver.resolve(null, null, null, "http://prefs:4", default),
    )

    @Test fun absentPrefsNamesDefault() = assertEquals(
        LinkResolution(default, LinkSource.DEFAULT),
        LinkResolver.resolve(null, null, null, null, default),
    )

    @Test fun blankEnvDoesNotShadowRecordOrPrefs() = assertEquals(
        LinkResolution("http://record:3", LinkSource.RECORD),
        LinkResolver.resolve(null, "  ", "http://record:3", "http://prefs:4", default),
    )

    @Test fun blankArgDoesNotShadowEnv() = assertEquals(
        LinkResolution("http://env:2", LinkSource.ENV),
        LinkResolver.resolve("", "http://env:2", null, null, default),
    )

    @Test fun bareHostPortGetsHttpScheme() =
        assertEquals("http://lab:8798", LinkResolver.normalize("lab:8798"))

    @Test fun foreignSchemeIsKept() =
        assertEquals("https://lab:8798", LinkResolver.normalize("https://lab:8798"))

    @Test fun blankAndUnusableValuesNormalizeToNull() {
        assertNull(LinkResolver.normalize(null))
        assertNull(LinkResolver.normalize("   "))
        assertNull(LinkResolver.normalize("fd00::5:8798"))
    }

    @Test fun recordParsesCommentsIndentCrlfAndIgnoresTheSocketLine() {
        val path = record(
            "# comment\r\n  CORRAL_URL=http://lab:8798 \r\nADB_SERVER_SOCKET=tcp:lab:5037\r\n",
        )
        assertEquals("http://lab:8798", LinkResolver.readRecordUrl(path))
    }

    @Test fun recordNormalizesABareHostPort() {
        assertEquals("http://lab:8798", LinkResolver.readRecordUrl(record("CORRAL_URL=lab:8798\n")))
    }

    @Test fun blankAndUnusableRecordLinesAreSkipped() {
        val path = record("CORRAL_URL=\n  CORRAL_URL=fd00::5:8798\nCORRAL_URL=http://127.0.0.1:1\n")
        assertEquals("http://127.0.0.1:1", LinkResolver.readRecordUrl(path))
    }

    @Test fun missingRecordIsNullAndWritesNothing() {
        val path = createTempDirectory("linkresolver").resolve("url")
        assertNull(LinkResolver.readRecordUrl(path))
        assertFalse(path.exists(), "reading a missing record must not create it")
    }

    @Test fun malformedRecordIsIgnored() {
        assertNull(LinkResolver.readRecordUrl(record("CORRAL_URL\nnot a record\n")))
        assertNull(LinkResolver.readRecordUrl(record("OTHER=http://x:1\n")))
    }

    @Test fun recordFactDistinguishesAbsentUnusableAndUsable() {
        val absentPath = createTempDirectory("linkresolver").resolve("url")
        assertEquals(RecordFact.Absent, LinkResolver.readRecord(absentPath))

        assertEquals(RecordFact.Unusable, LinkResolver.readRecord(record("CORRAL_URL\nnot a record\n")))
        assertEquals(RecordFact.Unusable, LinkResolver.readRecord(record("ADB_SERVER_SOCKET=tcp:lab:5037\n")))
        assertEquals(
            RecordFact.Usable("http://lab:8798"),
            LinkResolver.readRecord(record("CORRAL_URL=lab:8798\nADB_SERVER_SOCKET=tcp:lab:5037\n")),
        )
    }

    // An unusable env URL must not hide what the record itself says; the fact is read independently.
    @Test fun recordFactIsIndependentOfTheWinningSource() {
        assertEquals(
            RecordFact.Usable("http://record:3"),
            LinkResolver.readRecord(record("CORRAL_URL=http://record:3\n")),
        )
        assertEquals(
            LinkResolution("fd00::5:8798", LinkSource.ENV),
            LinkResolver.resolve(null, "fd00::5:8798", "http://record:3", null, default),
        )
    }

    // The gates match `CORRAL_URL=` at the start of the trimmed line, so a spaced key must not
    // silently win here — otherwise the console would name a record the gates skip.
    @Test fun spacedKeyIsNotHonoredToMirrorTheGates() {
        assertNull(LinkResolver.readRecordUrl(record("CORRAL_URL = http://lab:8798\n")))
    }
}
