package dev.corral

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MachinesCliTest {
    private data class Result(val code: Int, val out: String, val err: String)

    private fun newDir(): Path = createTempDirectory("machines-cli")

    private fun run(dir: Path, vararg args: String): Result {
        val outBuffer = ByteArrayOutputStream()
        val errBuffer = ByteArrayOutputStream()
        val prevOut = System.out
        val prevErr = System.err
        System.setOut(PrintStream(outBuffer, true, Charsets.UTF_8))
        System.setErr(PrintStream(errBuffer, true, Charsets.UTF_8))
        val code = try {
            machinesCommand(args.toList(), dir)
        } finally {
            System.out.flush()
            System.err.flush()
            System.setOut(prevOut)
            System.setErr(prevErr)
        }
        return Result(code, outBuffer.toString(Charsets.UTF_8), errBuffer.toString(Charsets.UTF_8))
    }

    private fun filesIn(dir: Path): List<String> =
        if (!Files.isDirectory(dir)) emptyList()
        else Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    @Test fun usageTextMatchesThePlanSpelling() {
        assertEquals(
            "machines list|show N|add <ip> --name N [--role monitor|rule] [--note T]|enable N|disable N|remove N --yes",
            MACHINES_USAGE,
        )
    }

    @Test fun addListShowRoundTripWithNormalizedIpv6() {
        val dir = newDir()
        val expectedIp = Whitelist.normalizeIp("fd7a:115c:a1e0::1")!!
        val added = run(dir, "add", "FD7A:115C:A1E0:0:0:0:0:1", "--name", "laptop", "--role", "monitor", "--note", "office")
        assertEquals(0, added.code, "stderr: ${added.err}")
        assertTrue(added.out.contains("laptop"), added.out)

        val loaded = Whitelist.load(dir)
        assertEquals(setOf("laptop"), loaded.keys)
        val entry = loaded.getValue("laptop")
        assertEquals(expectedIp, entry.ip)
        assertEquals(DaemonRole.MONITOR, entry.role)
        assertTrue(entry.enabled)
        assertEquals("office", entry.note)
        assertTrue(entry.created.isNotBlank())
        Instant.parse(entry.created)

        val list = run(dir, "list")
        assertEquals(0, list.code, "stderr: ${list.err}")
        assertTrue(list.out.contains("laptop"), list.out)
        assertTrue(list.out.contains(expectedIp), list.out)
        assertTrue(list.out.contains("monitor"), list.out)
        assertTrue(list.out.contains("enabled"), list.out)

        val show = run(dir, "show", "laptop")
        assertEquals(0, show.code, "stderr: ${show.err}")
        assertTrue(show.out.contains("laptop"), show.out)
        assertTrue(show.out.contains(expectedIp), show.out)
        assertTrue(show.out.contains("role: monitor"), show.out)
        assertTrue(show.out.contains("enabled: true"), show.out)
        assertTrue(show.out.contains("office"), show.out)

        val showMissing = run(dir, "show", "other")
        assertEquals(1, showMissing.code)
        assertTrue(showMissing.err.contains("other"), showMissing.err)
    }

    @Test fun addWithIpv4AndDefaultRoleAndRuleRole() {
        val dir = newDir()
        assertEquals(0, run(dir, "add", "100.64.0.7", "--name", "nas").code)
        assertEquals(0, run(dir, "add", "100.64.0.8", "--name", "builder", "--role", "rule").code)
        val loaded = Whitelist.load(dir)
        assertEquals("100.64.0.7", loaded.getValue("nas").ip)
        assertEquals(DaemonRole.MONITOR, loaded.getValue("nas").role)
        assertEquals(DaemonRole.RULE, loaded.getValue("builder").role)
        assertTrue(loaded.getValue("builder").enabled)
    }

    @Test fun listOfEmptyDirPrintsSomethingSensible() {
        val dir = newDir()
        val result = run(dir, "list")
        assertEquals(0, result.code, "stderr: ${result.err}")
        assertTrue(result.out.contains("no machines"), result.out)
    }

    @Test fun addWithBadInputExits2AndWritesNothing() {
        val dir = newDir()
        val cases = listOf(
            arrayOf("add", "not-an-ip", "--name", "ok"),
            arrayOf("add", "100.64.0.0/24", "--name", "ok"),
            arrayOf("add", "100.64.0.1", "--name", "Bad_Name"),
            arrayOf("add", "100.64.0.1", "--name", "../escape"),
            arrayOf("add", "100.64.0.1", "--name", "ok", "--role", "owner"),
            arrayOf("add", "100.64.0.1"),
            arrayOf("add", "--name", "ok"),
            arrayOf("add", "100.64.0.1", "--name", "ok", "--bogus", "x"),
            arrayOf("add", "100.64.0.1", "100.64.0.2", "--name", "ok"),
        )
        for (args in cases) {
            val r = run(dir, *args)
            assertEquals(2, r.code, "args=${args.toList()} out=${r.out} err=${r.err}")
        }
        assertEquals(emptyList(), filesIn(dir))
        assertTrue(Whitelist.load(dir).isEmpty())
    }

    @Test fun addWithAmbiguousNoteExits2AndWritesNothing() {
        val dir = newDir()
        for (note in listOf("desk #1", "\"desk\"", "'desk'", "line\nbreak")) {
            val r = run(dir, "add", "100.64.0.1", "--name", "laptop", "--note", note)
            assertEquals(2, r.code, "note=$note out=${r.out} err=${r.err}")
            assertTrue(r.err.contains("note"), r.err)
        }
        assertEquals(emptyList(), filesIn(dir))
        assertTrue(Whitelist.load(dir).isEmpty())
    }

    @Test fun addTrimsNoteAndRoundTripsValidNotes() {
        val dir = newDir()
        val padded = run(dir, "add", "100.64.0.1", "--name", "padded", "--note", "  desk  ")
        assertEquals(0, padded.code, "stderr: ${padded.err}")
        assertEquals("desk", Whitelist.load(dir).getValue("padded").note)
        val list = run(dir, "list")
        assertEquals(0, list.code, "stderr: ${list.err}")
        assertTrue(list.out.contains("padded\t100.64.0.1\tmonitor\tenabled\tdesk"), list.out)
        val show = run(dir, "show", "padded")
        assertEquals(0, show.code, "stderr: ${show.err}")
        assertTrue(show.out.contains("note: desk"), show.out)

        val inner = "desk A \"left\""
        val quoted = run(dir, "add", "100.64.0.2", "--name", "quoted", "--note", inner)
        assertEquals(0, quoted.code, "stderr: ${quoted.err}")
        assertEquals(inner, Whitelist.load(dir).getValue("quoted").note)
        val showQuoted = run(dir, "show", "quoted")
        assertEquals(0, showQuoted.code, "stderr: ${showQuoted.err}")
        assertTrue(showQuoted.out.contains("note: $inner"), showQuoted.out)
    }

    @Test fun duplicateAddExits1WithConflictMessageAndWritesNothing() {
        val dir = newDir()
        assertEquals(0, run(dir, "add", "100.64.0.1", "--name", "laptop").code)
        val before = Files.readAllBytes(dir.resolve("laptop"))
        val dup = run(dir, "add", "100.64.0.2", "--name", "laptop")
        assertEquals(1, dup.code)
        assertTrue(dup.err.contains("already exists") || dup.err.contains("conflict"), dup.err)
        assertEquals("100.64.0.1", Whitelist.load(dir).getValue("laptop").ip)
        assertTrue(before.contentEquals(Files.readAllBytes(dir.resolve("laptop"))))
        assertEquals(listOf("laptop"), filesIn(dir))
    }

    @Test fun disableAndEnableFlipTheEntry() {
        val dir = newDir()
        assertEquals(0, run(dir, "add", "100.64.0.1", "--name", "laptop").code)
        val disabled = run(dir, "disable", "laptop")
        assertEquals(0, disabled.code, "stderr: ${disabled.err}")
        assertFalse(Whitelist.load(dir).getValue("laptop").enabled)
        val enabled = run(dir, "enable", "laptop")
        assertEquals(0, enabled.code, "stderr: ${enabled.err}")
        assertTrue(Whitelist.load(dir).getValue("laptop").enabled)
    }

    @Test fun enableDisableUnknownOrInvalidNameExits1AndMissingArgExits2() {
        val dir = newDir()
        for (verb in listOf("enable", "disable")) {
            assertEquals(2, run(dir, verb).code)
            assertEquals(1, run(dir, verb, "ghost").code)
            assertEquals(1, run(dir, verb, "Bad_Name").code)
            assertEquals(2, run(dir, verb, "ghost", "extra").code)
        }
    }

    @Test fun showInvalidNameExits1AndMissingArgExits2() {
        val dir = newDir()
        assertEquals(2, run(dir, "show").code)
        assertEquals(1, run(dir, "show", "Bad_Name").code)
        assertEquals(1, run(dir, "show", "ghost").code)
        assertEquals(2, run(dir, "show", "ghost", "extra").code)
    }

    @Test fun removeWithoutYesExits2WithoutDeleting() {
        val dir = newDir()
        assertEquals(0, run(dir, "add", "100.64.0.1", "--name", "laptop").code)
        val refused = run(dir, "remove", "laptop")
        assertEquals(2, refused.code)
        assertTrue((refused.out + refused.err).contains("--yes"), refused.out + refused.err)
        assertEquals(listOf("laptop"), filesIn(dir))
        assertTrue(Whitelist.load(dir).containsKey("laptop"))
    }

    @Test fun removeWithYesDeletes() {
        val dir = newDir()
        assertEquals(0, run(dir, "add", "100.64.0.1", "--name", "laptop").code)
        val removed = run(dir, "remove", "laptop", "--yes")
        assertEquals(0, removed.code, "stderr: ${removed.err}")
        assertEquals(emptyList(), filesIn(dir))
        assertTrue(Whitelist.load(dir).isEmpty())
        assertEquals(1, run(dir, "remove", "ghost", "--yes").code)
        assertEquals(2, run(dir, "remove", "--yes").code)
        assertEquals(2, run(dir, "remove", "laptop", "--bogus").code)
        assertEquals(2, run(dir, "remove", "laptop", "--yes", "extra").code)
    }

    @Test fun unknownOrMissingSubcommandExits2WithUsageHint() {
        val dir = newDir()
        val none = run(dir)
        assertEquals(2, none.code)
        assertTrue((none.out + none.err).contains("machines"), none.out + none.err)
        val bogus = run(dir, "bogus")
        assertEquals(2, bogus.code)
        assertTrue((bogus.out + bogus.err).contains("machines"), bogus.out + bogus.err)
        assertEquals(2, run(dir, "list", "extra").code)
    }
}
