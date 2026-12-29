package dev.corral.ui.data

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** The installer-owned record's two keys, in the installer's order (`scripts/install.sh`). */
internal const val RECORD_URL_KEY = "CORRAL_URL"
internal const val RECORD_SOCKET_KEY = "ADB_SERVER_SOCKET"

/** `~/.config/corral/url`, built from segments so a Windows-shaped home keeps its separators. */
internal fun recordPath(home: String = System.getProperty("user.home")): Path =
    Path.of(home, ".config", "corral", "url")

/**
 * The exact text [ClientRecord] writes: the installer's two lines, in its order, no quotes. Any
 * foreign line of [existing] survives byte-for-byte (including a CRLF ending); an earlier owned
 * line is dropped first, so a half record is repaired into exactly one current pair.
 */
internal fun upsertRecordKeys(existing: String, url: String, socket: String): String {
    val raw = existing.split("\n")
    // A final LF produces one empty element; the rebuilt text always ends with LF already.
    val lines = if (raw.isNotEmpty() && raw.last().isEmpty()) raw.dropLast(1) else raw
    val out = StringBuilder()
    lines.filterNot { it.isOwnedRecordLine() }.forEach { out.append(it).append('\n') }
    out.append(RECORD_URL_KEY).append('=').append(url).append('\n')
    out.append(RECORD_SOCKET_KEY).append('=').append(socket).append('\n')
    return out.toString()
}

private fun String.isOwnedRecordLine(): Boolean {
    val line = trim()
    return line.startsWith("$RECORD_URL_KEY=") || line.startsWith("$RECORD_SOCKET_KEY=")
}

/** The two record lines as the editor previews them, without a trailing newline. */
internal fun connectionLinesPreview(url: String, socket: String): String =
    "$RECORD_URL_KEY=${url.trim()}\n$RECORD_SOCKET_KEY=${socket.trim()}"

/** The environment variables that outrank both files for this console's shell/CLI. */
internal fun envShadowNames(env: Map<String, String>): List<String> =
    listOf(RECORD_URL_KEY, RECORD_SOCKET_KEY).filter { !env[it].isNullOrBlank() }

interface ClientRecordWriter {
    fun write(url: String, socket: String): Result<Unit>
}

/**
 * Writes the installer's two-key record. Nothing outside this file is touched, and the write is
 * both keys or neither: a temp file in the same directory is moved over the record only after the
 * complete text exists, and a failed move deletes the temp and leaves the old bytes in place.
 *
 * `ATOMIC_MOVE` is deliberately not requested: the JDK does not guarantee it on every Windows
 * filesystem, and the installer's own rename-style replace is the behaviour mirrored here.
 */
class ClientRecord(
    private val path: Path = recordPath(),
    private val move: (Path, Path) -> Unit = { tmp, dst ->
        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING)
    },
) : ClientRecordWriter {

    override fun write(url: String, socket: String): Result<Unit> = runCatching {
        val cleanUrl = url.trim()
        val cleanSocket = socket.trim()
        if (cleanUrl.isEmpty() || cleanSocket.isEmpty()) {
            error("both a daemon URL and an ADB socket are required")
        }
        if (cleanSocket.contains("://") || parseSocketTarget(cleanSocket) == null) {
            error("invalid adb socket: use tcp:<host>:<port>, not a URL")
        }
        val dir = path.parent ?: Path.of(".")
        Files.createDirectories(dir)
        val existing = if (Files.exists(path)) Files.readString(path) else ""
        val text = upsertRecordKeys(existing, cleanUrl, cleanSocket)
        val tmp = Files.createTempFile(dir, "url", ".tmp")
        try {
            Files.writeString(tmp, text)
            move(tmp, path)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        }
    }.recoverCatching { e ->
        throw IllegalStateException("record: ${e.message ?: e.javaClass.simpleName}", e)
    }
}
