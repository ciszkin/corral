package dev.corral.ui.config

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Validation rules for the operator console's editable fields. Pure apart from filesystem probes,
 * so the state machine below can be unit-tested headless without Compose.
 *
 * Per-field semantics are deliberate, not one-size-fits-all:
 * - binary fields accept a bare command name or an absolute existing executable file;
 * - new/output paths must be absolute and have an existing writable ancestor directory;
 * - optional fields stay valid when empty;
 * - ports are integers in the daemon's accepted 1024..65535 range;
 * - enumerated fields accept only the daemon's literals.
 */
internal object ConsoleInputRules {
    const val CLIENT_URL = "settings:url"
    const val CLIENT_OWNER = "settings:owner"
    const val CLIENT_SOCKET = "settings:socket"
    const val SCRCPY = "CORRAL_SCRCPY"
    const val PORT = "CORRAL_PORT"
    const val ADB = "CORRAL_ADB"
    const val EMULATOR = "CORRAL_EMULATOR"
    const val LAUNCHER = "CORRAL_EMULATOR_LAUNCHER"
    const val DB = "CORRAL_DB"
    const val UDS_PATH = "CORRAL_UDS_PATH"
    const val SCREENSHOTS = "CORRAL_SCREENSHOTS"
    const val UPDATE_CHECK = "CORRAL_UPDATE_CHECK"
    const val REMOTE_ENABLE = "CORRAL_REMOTE_ENABLE"
    const val OBSERVERS = "CORRAL_SCREENSHOT_OBSERVERS"
    const val GRADLE_TASKS = "CORRAL_GRADLE_TASKS"

    val SCREENSHOT_MODES = setOf("strict", "open")
    val LAUNCHER_MODES = setOf("", "systemd", "direct")
    val ON_OFF_MODES = setOf("on", "off")

    private enum class Kind { TEXT, PORT, EXECUTABLE, OPTIONAL_EXECUTABLE, OUTPUT_PATH, OPTIONAL_OUTPUT_PATH, ENUM }

    private fun kind(key: String): Kind = when (key) {
        PORT -> Kind.PORT
        ADB -> Kind.EXECUTABLE
        EMULATOR, SCRCPY -> Kind.OPTIONAL_EXECUTABLE
        DB -> Kind.OUTPUT_PATH
        UDS_PATH -> Kind.OPTIONAL_OUTPUT_PATH
        SCREENSHOTS, LAUNCHER, UPDATE_CHECK, REMOTE_ENABLE -> Kind.ENUM
        else -> Kind.TEXT
    }

    private fun allowed(key: String): Set<String> = when (key) {
        SCREENSHOTS -> SCREENSHOT_MODES
        LAUNCHER -> LAUNCHER_MODES
        UPDATE_CHECK, REMOTE_ENABLE -> ON_OFF_MODES
        else -> emptySet()
    }

    /** The system picker a path field opens; null for fields that are not path fields. */
    fun pickMode(key: String): PathPickMode? = when (key) {
        SCRCPY, ADB, EMULATOR -> PathPickMode.OPEN_FILE
        DB, UDS_PATH -> PathPickMode.SAVE_FILE
        else -> null
    }

    /** Null when [raw] is valid for [key]; otherwise the inline error shown under the field. */
    fun validate(key: String, raw: String): String? {
        val value = raw.trim()
        return when (kind(key)) {
            Kind.TEXT -> null
            Kind.PORT ->
                if (value.toIntOrNull()?.let { it in 1024..65535 } == true) null
                else "must be a whole number from 1024 to 65535"
            Kind.ENUM -> {
                val options = allowed(key)
                if (value.lowercase() in options) null
                else {
                    val shown = options.sorted().joinToString(", ") { if (it.isEmpty()) "(auto)" else it }
                    "must be one of: $shown"
                }
            }
            Kind.EXECUTABLE -> validateExecutable(value, required = true)
            Kind.OPTIONAL_EXECUTABLE -> if (value.isEmpty()) null else validateExecutable(value, required = true)
            Kind.OUTPUT_PATH -> validateOutputPath(value, required = true)
            Kind.OPTIONAL_OUTPUT_PATH -> if (value.isEmpty()) null else validateOutputPath(value, required = true)
        }
    }

    private fun validateExecutable(value: String, required: Boolean): String? {
        if (value.isEmpty()) return if (required) "must not be blank" else null
        if (value.any(Char::isISOControl)) return "must not contain control characters"
        val pathShaped = value.contains('/') || value.contains('\\')
        if (!pathShaped) {
            return if (value.any(Char::isWhitespace)) "command name must not contain spaces; use a full path" else null
        }
        val path = try {
            Path.of(value)
        } catch (_: InvalidPathException) {
            return "not a valid path"
        }
        if (!path.isAbsolute) return "must be an absolute path"
        if (!Files.exists(path)) return "path does not exist: $value"
        if (!Files.isRegularFile(path)) return "not a file: $value"
        if (!Files.isExecutable(path)) return "not executable: $value"
        return null
    }

    private fun validateOutputPath(value: String, required: Boolean): String? {
        if (value.isEmpty()) return if (required) "must not be blank" else null
        if (value.any(Char::isISOControl)) return "must not contain control characters"
        val path = try {
            Path.of(value)
        } catch (_: InvalidPathException) {
            return "not a valid path"
        }
        if (!path.isAbsolute) return "must be an absolute path"
        if (Files.exists(path) && Files.isDirectory(path)) return "must be a file path, not a directory"
        var ancestor = path.parent
        while (ancestor != null && !Files.exists(ancestor)) ancestor = ancestor.parent
        if (ancestor == null) return "parent directory does not exist: ${path.parent ?: path}"
        if (!Files.isDirectory(ancestor)) return "parent is not a directory: $ancestor"
        if (!Files.isWritable(ancestor)) return "parent directory is not writable: $ancestor"
        return null
    }

    /** One spinner step for the port field: invalid input snaps to the lowest valid port. */
    fun stepPort(raw: String, delta: Int): String {
        val current = raw.trim().toIntOrNull()
        val next = if (current == null) 1024 else (current + delta).coerceIn(1024, 65535)
        return next.toString()
    }
}

/**
 * The console's draft values together with the errors derived from them. Immutable so a test can
 * walk valid -> invalid -> fixed states directly; [saveEnabled] is the single save-gating rule.
 */
internal class ConsoleInputState(val values: Map<String, String> = emptyMap()) {
    val errors: Map<String, String> = buildMap {
        this@ConsoleInputState.values.forEach { (key, value) ->
            ConsoleInputRules.validate(key, value)?.let { put(key, it) }
        }
    }

    val valid: Boolean get() = errors.isEmpty()

    fun error(key: String): String? = errors[key]

    fun edit(key: String, value: String): ConsoleInputState = ConsoleInputState(values + (key to value))

    fun saveEnabled(dirty: Boolean, saving: Boolean): Boolean = dirty && !saving && valid
}
