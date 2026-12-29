package dev.corral.ui.config

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConsoleInputValidationTest {
    private fun tempDir(): Path = createTempDirectory("console-inputs")

    private fun existingExecutable(): Path {
        val path = tempDir().resolve("helper")
        Files.writeString(path, "fake helper")
        path.toFile().setExecutable(true)
        assertTrue(Files.isExecutable(path), "test fixture must be executable: $path")
        return path
    }

    @Test fun validBinariesAndBareCommandNamesPass() {
        val exe = existingExecutable().toString()
        val state = ConsoleInputState(
            mapOf(
                ConsoleInputRules.SCRCPY to exe,
                ConsoleInputRules.ADB to "adb",
                ConsoleInputRules.EMULATOR to exe,
                ConsoleInputRules.LAUNCHER to "direct",
                ConsoleInputRules.PORT to "8798",
            ),
        )
        assertTrue(state.valid, "valid values must produce no errors: ${state.errors}")
        assertNull(state.error(ConsoleInputRules.SCRCPY))
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.ADB, exe))
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.EMULATOR, "emulator"))
    }

    @Test fun invalidMustExistPathShowsASpecificError() {
        val missing = tempDir().resolve("no-such-tool").toString()
        val error = ConsoleInputRules.validate(ConsoleInputRules.SCRCPY, missing)
        assertNotNull(error, "a missing executable path must be rejected")
        assertTrue(error.contains("does not exist"), error)
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.ADB, "adb"), "bare command names are valid")

        val directory = tempDir().toString()
        val dirError = ConsoleInputRules.validate(ConsoleInputRules.ADB, directory)
        assertNotNull(dirError)
        assertTrue(dirError.contains("not a file"), dirError)

        val relError = ConsoleInputRules.validate(ConsoleInputRules.SCRCPY, "./tool")
        assertNotNull(relError)
        assertTrue(relError.contains("absolute"), relError)
    }

    @Test fun invalidOutputParentIsRejected() {
        val dir = tempDir()
        val blocker = dir.resolve("blocker")
        Files.writeString(blocker, "not a directory")
        val bad = blocker.resolve("corral.db").toString()
        val error = ConsoleInputRules.validate(ConsoleInputRules.DB, bad)
        assertNotNull(error, "a file used as a parent directory must be rejected")
        assertTrue(error.contains("not a directory"), error)

        assertNotNull(ConsoleInputRules.validate(ConsoleInputRules.DB, dir.toString()),
            "the DB path itself must be a file path, not a directory")
        assertNotNull(ConsoleInputRules.validate(ConsoleInputRules.DB, "relative.db"))
        assertNotNull(ConsoleInputRules.validate(ConsoleInputRules.DB, ""))

        val good = dir.resolve("corral.db").toString()
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.DB, good))
        // A not-yet-existing parent under a writable existing directory is creatable.
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.DB, dir.resolve("nested/corral.db").toString()))
    }

    @Test fun emptyOptionalPathFieldsStayValid() {
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.SCRCPY, ""))
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.EMULATOR, "   "))
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.UDS_PATH, ""))
        val state = ConsoleInputState(
            mapOf(
                ConsoleInputRules.SCRCPY to "",
                ConsoleInputRules.EMULATOR to "",
                ConsoleInputRules.UDS_PATH to "",
            ),
        )
        assertTrue(state.valid, state.errors.toString())
        assertNull(state.error(ConsoleInputRules.SCRCPY))
    }

    @Test fun saveDisabledWhileInvalidAndReenabledAfterFix() {
        val exe = existingExecutable().toString()
        val missing = tempDir().resolve("missing-scrcpy").toString()

        var state = ConsoleInputState(mapOf(ConsoleInputRules.SCRCPY to ""))
        assertTrue(state.valid)
        assertTrue(state.saveEnabled(dirty = true, saving = false))

        state = state.edit(ConsoleInputRules.SCRCPY, missing)
        assertNotNull(state.error(ConsoleInputRules.SCRCPY))
        assertFalse(state.valid)
        assertFalse(state.saveEnabled(dirty = true, saving = false), "Save must be disabled while a field fails")

        state = state.edit(ConsoleInputRules.SCRCPY, exe)
        assertNull(state.error(ConsoleInputRules.SCRCPY))
        assertTrue(state.valid)
        assertTrue(state.saveEnabled(dirty = true, saving = false), "Save must re-enable once the field is fixed")
        assertFalse(state.saveEnabled(dirty = false, saving = false), "nothing to save without edits")
        assertFalse(state.saveEnabled(dirty = true, saving = true), "never save while a save is running")
    }

    @Test fun portFieldValidatesAndSteps() {
        listOf("1024", "8798", "65535").forEach {
            assertNull(ConsoleInputRules.validate(ConsoleInputRules.PORT, it), it)
        }
        listOf("", "1023", "65536", "80", "12ab", "-1").forEach {
            assertNotNull(ConsoleInputRules.validate(ConsoleInputRules.PORT, it), it)
        }
        assertEquals("8799", ConsoleInputRules.stepPort("8798", 1))
        assertEquals("8797", ConsoleInputRules.stepPort("8798", -1))
        assertEquals("65535", ConsoleInputRules.stepPort("65535", 1))
        assertEquals("1024", ConsoleInputRules.stepPort("1024", -1))
        assertEquals("1024", ConsoleInputRules.stepPort("nonsense", 1))
        assertEquals("1024", ConsoleInputRules.stepPort("", -1))
    }

    @Test fun enumeratedFieldsAcceptOnlyTheDaemonsValues() {
        listOf("", "systemd", "direct").forEach {
            assertNull(ConsoleInputRules.validate(ConsoleInputRules.LAUNCHER, it), it)
        }
        val badLauncher = ConsoleInputRules.validate(ConsoleInputRules.LAUNCHER, "daemon")
        assertNotNull(badLauncher)
        assertTrue(badLauncher.contains("must be one of"), badLauncher)
        assertTrue(badLauncher.contains("(auto)"), badLauncher)

        assertNull(ConsoleInputRules.validate(ConsoleInputRules.SCREENSHOTS, "strict"))
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.SCREENSHOTS, "open"))
        assertNotNull(ConsoleInputRules.validate(ConsoleInputRules.SCREENSHOTS, "loose"))
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.REMOTE_ENABLE, "off"))
        assertNull(ConsoleInputRules.validate(ConsoleInputRules.REMOTE_ENABLE, "on"))
        assertNotNull(ConsoleInputRules.validate(ConsoleInputRules.REMOTE_ENABLE, "enabled"))
    }

    @Test fun pathFieldsHavePickersAndFreeTextFieldsDoNot() {
        assertEquals(PathPickMode.OPEN_FILE, ConsoleInputRules.pickMode(ConsoleInputRules.SCRCPY))
        assertEquals(PathPickMode.OPEN_FILE, ConsoleInputRules.pickMode(ConsoleInputRules.ADB))
        assertEquals(PathPickMode.OPEN_FILE, ConsoleInputRules.pickMode(ConsoleInputRules.EMULATOR))
        assertEquals(PathPickMode.SAVE_FILE, ConsoleInputRules.pickMode(ConsoleInputRules.DB))
        assertEquals(PathPickMode.SAVE_FILE, ConsoleInputRules.pickMode(ConsoleInputRules.UDS_PATH))
        listOf(
            ConsoleInputRules.PORT, ConsoleInputRules.LAUNCHER, ConsoleInputRules.SCREENSHOTS,
            ConsoleInputRules.OBSERVERS, ConsoleInputRules.GRADLE_TASKS, ConsoleInputRules.CLIENT_OWNER,
        ).forEach { assertNull(ConsoleInputRules.pickMode(it), it) }
        assertNotNull(PathPickMode.DIRECTORY, "directory-only picker mode stays available for such fields")
    }

    @Test fun settingsSectionWiresPickersAndTheSaveGate() {
        val file = Path.of("src/main/kotlin/dev/corral/ui/config/SettingsSection.kt").toFile().readText()
        assertTrue(file.contains("pickMode = ConsoleInputRules.pickMode(setting.key)"), "daemon path fields take the picker")
        assertTrue(file.contains("pickMode = ConsoleInputRules.pickMode(ConsoleInputRules.SCRCPY)"), "scrcpy takes the picker")
        assertTrue(file.contains("trailingIcon = browse"), "the path field exposes its picker control")
        assertTrue(file.contains("enabled = dirty && !saving && fieldsValid"), "Save is gated by field validation")
        assertTrue(file.contains("fieldsValid = inputs.valid"), "the footer receives the validation state")
        assertTrue(file.contains("readOnly = !enabled"), "monitor fields stay legible, not disabled")
    }
}
