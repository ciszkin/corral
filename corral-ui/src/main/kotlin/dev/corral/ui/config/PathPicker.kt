package dev.corral.ui.config

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import java.awt.Dialog
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Window
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/** The running console's AWT window, provided by CorralUi so native dialogs get a real owner. */
internal val LocalConsoleWindow = staticCompositionLocalOf<Window?> { null }

/** Which native chooser a path field opens. */
internal enum class PathPickMode { OPEN_FILE, SAVE_FILE, DIRECTORY }

/** Opens a native chooser for a path field; returns the chosen absolute path, or null on cancel. */
internal fun interface PathPicker {
    fun pick(mode: PathPickMode, title: String, current: String, owner: Window?): String?
}

/**
 * Native choosers with no new dependency: `java.awt.FileDialog` for file picking (the native
 * dialog on Windows) and `JFileChooser` with DIRECTORIES_ONLY for directory-only fields
 * (`FileDialog` has no portable directory-only mode). Must run on the EDT — see [rememberPathPicker].
 */
internal object SystemPathPicker : PathPicker {
    override fun pick(mode: PathPickMode, title: String, current: String, owner: Window?): String? =
        when (mode) {
            PathPickMode.DIRECTORY -> pickDirectory(title, current, owner)
            PathPickMode.OPEN_FILE, PathPickMode.SAVE_FILE -> pickFile(mode, title, current, owner)
        }

    private fun frameOf(owner: Window?): Frame? = when (owner) {
        is Frame -> owner
        is Dialog -> owner.owner as? Frame
        else -> null
    }

    private fun pickFile(mode: PathPickMode, title: String, current: String, owner: Window?): String? {
        val dialog = FileDialog(
            frameOf(owner), title,
            if (mode == PathPickMode.SAVE_FILE) FileDialog.SAVE else FileDialog.LOAD,
        )
        applyInitial(dialog, current)
        dialog.isVisible = true
        val file = dialog.file ?: return null
        val directory = dialog.directory.orEmpty()
        return runCatching { Path.of(directory, file).toAbsolutePath().normalize().toString() }.getOrNull()
    }

    private fun applyInitial(dialog: FileDialog, current: String) {
        val raw = current.trim()
        if (raw.isEmpty()) return
        val path = runCatching { Path.of(raw) }.getOrNull() ?: return
        val directory = if (Files.isDirectory(path)) path else path.parent
        if (directory != null && Files.isDirectory(directory)) dialog.directory = directory.toAbsolutePath().toString()
        if (!Files.isDirectory(path)) path.fileName?.toString()?.let { dialog.file = it }
    }

    private fun pickDirectory(title: String, current: String, owner: Window?): String? {
        val chooser = JFileChooser()
        chooser.dialogTitle = title
        chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        val raw = current.trim()
        if (raw.isNotEmpty()) {
            val path = runCatching { Path.of(raw) }.getOrNull()
            val directory = path?.let { if (Files.isDirectory(it)) it else it.parent }
            if (directory != null && Files.isDirectory(directory)) chooser.currentDirectory = directory.toFile()
        }
        val result = chooser.showOpenDialog(owner)
        return if (result == JFileChooser.APPROVE_OPTION) chooser.selectedFile?.absolutePath else null
    }
}

/**
 * Returns a picker action that opens the native chooser on the EDT (AWT/Swing dialogs must run
 * there) owned by this Compose window, and delivers the chosen path back to Compose state.
 */
@Composable
internal fun rememberPathPicker(): (PathPickMode, String, String, (String) -> Unit) -> Unit {
    val owner = LocalConsoleWindow.current
    return remember(owner) {
        { mode, title, current, onPicked ->
            SwingUtilities.invokeLater {
                val picked = runCatching { SystemPathPicker.pick(mode, title, current, owner) }.getOrNull()
                if (picked != null) onPicked(picked)
            }
        }
    }
}
