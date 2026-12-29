package dev.corral.ui.data

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClientRecordTest {

    @Test fun cleanRecordUsesInstallerBytesExactly() {
        assertEquals(
            "CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n",
            upsertRecordKeys("", "http://corral-lab:8798", "tcp:corral-lab:5037"),
        )
    }

    @Test fun halfRecordsAreRepairedNotPreserved() {
        val urlLine = "CORRAL_URL=http://old:8798\n"
        val socketLine = "ADB_SERVER_SOCKET=tcp:old:5037\n"
        val expected = "CORRAL_URL=http://new:8798\nADB_SERVER_SOCKET=tcp:new:5037\n"
        assertEquals(expected, upsertRecordKeys(urlLine, "http://new:8798", "tcp:new:5037"))
        assertEquals(expected, upsertRecordKeys(socketLine, "http://new:8798", "tcp:new:5037"))
    }

    @Test fun foreignLinesSurviveAndOwnedLinesAreReplaced() {
        val existing = "# installer-owned\nFOREIGN=kept\nCORRAL_URL=http://stale:1\nADB_SERVER_SOCKET=tcp:stale:2\n"
        val text = upsertRecordKeys(existing, "http://new:8798", "tcp:new:5037")
        assertEquals(
            "# installer-owned\nFOREIGN=kept\nCORRAL_URL=http://new:8798\nADB_SERVER_SOCKET=tcp:new:5037\n",
            text,
        )
        // exactly one current pair, in the installer's order
        assertEquals(1, Regex("CORRAL_URL=").findAll(text).count())
        assertEquals(1, Regex("ADB_SERVER_SOCKET=").findAll(text).count())
        assertTrue(text.indexOf("CORRAL_URL=") < text.indexOf("ADB_SERVER_SOCKET="))
    }

    @Test fun aCrlfRecordKeepsItsForeignBytesAndWritesLfOwnedLines() {
        val text = upsertRecordKeys("FOREIGN=kept\r\nCORRAL_URL=http://old:1\r\n", "http://new:8798", "tcp:new:5037")
        assertEquals("FOREIGN=kept\r\nCORRAL_URL=http://new:8798\nADB_SERVER_SOCKET=tcp:new:5037\n", text)
    }

    @Test fun windowsShapedHomeUsesPathSegmentsAndLfOwnedLines() {
        val home = "C:\\Users\\ci"
        val expected = Path.of(home, ".config", "corral", "url")
        assertEquals(expected, recordPath(home))
        assertTrue(recordPath(home).toString().endsWith(Path.of(".config", "corral", "url").toString()))

        val dir = createTempDirectory("record dir")
        val path = dir.resolve("url")
        assertTrue(ClientRecord(path).write("http://corral-lab:8798", "tcp:corral-lab:5037").isSuccess)
        val written = Files.readString(path)
        assertFalse(written.contains('\r'), "owned lines are LF-only")
        assertEquals("CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n", written)
        assertTrue(dir.listDirectoryEntries().none { it.fileName.toString().endsWith(".tmp") })
    }

    @Test fun envShadowNamesListsOnlyNonBlankKeysInInstallerOrder() {
        assertEquals(
            listOf("CORRAL_URL", "ADB_SERVER_SOCKET"),
            envShadowNames(mapOf("CORRAL_URL" to "http://env:1", "ADB_SERVER_SOCKET" to "tcp:env:5037")),
        )
        assertEquals(listOf("ADB_SERVER_SOCKET"), envShadowNames(mapOf("CORRAL_URL" to " ", "ADB_SERVER_SOCKET" to "tcp:env:5037")))
        assertEquals(
            listOf("CORRAL_URL"),
            envShadowNames(mapOf("CORRAL_URL" to "not a usable url")),
            "an unusable env URL still shadows both files — the editor must warn, not silently rewrite",
        )
        assertEquals(emptyList(), envShadowNames(emptyMap()))
    }

    @Test fun failedWriteLeavesOldBytesAndNoTempFile() {
        val dir = createTempDirectory("record")
        val path = dir.resolve("url")
        Files.writeString(path, "FOREIGN=kept\n")
        val record = ClientRecord(path) { _, _ -> throw IOException("disk full") }

        val result = record.write("http://new:8798", "tcp:new:5037")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().startsWith("record:"), result.toString())
        assertEquals("FOREIGN=kept\n", Files.readString(path), "the old bytes survive a failed move")
        assertTrue(dir.listDirectoryEntries().none { it.fileName.toString().endsWith(".tmp") })
    }

    @Test fun aBlankOrUrlShapedSocketNeverTouchesTheFile() {
        val dir = createTempDirectory("record")
        val path = dir.resolve("url")
        Files.writeString(path, "CORRAL_URL=http://old:1\nADB_SERVER_SOCKET=tcp:old:2\n")
        val record = ClientRecord(path)

        assertTrue(record.write("http://new:1", " ").isFailure)
        assertTrue(record.write(" ", "tcp:new:5037").isFailure)
        assertTrue(record.write("http://new:1", "tcp://new:5037").isFailure)
        assertTrue(record.write("http://new:1", "new:5037").isFailure)
        assertEquals("CORRAL_URL=http://old:1\nADB_SERVER_SOCKET=tcp:old:2\n", Files.readString(path))
    }

    @Test fun previewShowsBothKeysInInstallerOrder() {
        val text = connectionLinesPreview("http://corral-lab:8798", "tcp:corral-lab:5037")
        assertEquals("CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037", text)
    }
}
