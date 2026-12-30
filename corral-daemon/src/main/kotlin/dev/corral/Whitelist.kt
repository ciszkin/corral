package dev.corral

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

/**
 * One named machine in `whitelist.d`. [ip] is always the normalized literal returned by
 * [Whitelist.normalizeIp]; [created], [hostname] and [note] are informational only.
 */
data class MachineEntry(
    val name: String,
    val ip: String,
    val role: DaemonRole,
    val enabled: Boolean = true,
    val created: String = "",
    val hostname: String = "",
    val note: String = "",
)

/**
 * `~/.config/corral/whitelist.d`: one `KEY=VALUE` file per named machine, using the same
 * tolerant grammar as [AccessFile] (trim, strip `#` comments, ignore malformed lines, tolerate
 * surrounding quotes). Matching is exact-IP only; no CIDR, wildcards, hostnames or DNS.
 */
object Whitelist {
    const val NAME_KEY = "CORRAL_MACHINE_NAME"
    const val IP_KEY = "CORRAL_MACHINE_IP"
    const val ROLE_KEY = "CORRAL_MACHINE_ROLE"
    const val ENABLED_KEY = "CORRAL_MACHINE_ENABLED"
    const val CREATED_KEY = "CORRAL_MACHINE_CREATED"
    const val HOSTNAME_KEY = "CORRAL_MACHINE_HOSTNAME"
    const val NOTE_KEY = "CORRAL_MACHINE_NOTE"

    private val KEYS = listOf(
        NAME_KEY, IP_KEY, ROLE_KEY, ENABLED_KEY, CREATED_KEY, HOSTNAME_KEY, NOTE_KEY,
    )
    private val NAME_REGEX = Regex("[a-z0-9][a-z0-9._-]{0,62}")
    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private const val MAX_NOTE_LENGTH = 512

    /** The shipped directory; `corral.whitelist.dir` is a test seam. */
    fun defaultDir(): Path =
        System.getProperty("corral.whitelist.dir")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: Path.of(System.getProperty("user.home"), ".config", "corral", "whitelist.d")

    /** A machine name is also its file name: 1..63 chars, no path separators or leading dot. */
    fun validName(raw: String): Boolean = NAME_REGEX.matches(raw)

    /**
     * Why [raw] cannot be stored as a machine note, or null when it can. Notes are trimmed and
     * written verbatim to a single `KEY=VALUE` line, so `#`, control characters and a matching
     * surrounding quote pair would be corrupted by the tolerant reload grammar in [readValues].
     */
    fun noteError(raw: String): String? {
        if (raw.hasControlChars()) return "note must not contain control characters"
        val note = raw.trim()
        if (note.length > MAX_NOTE_LENGTH) return "note must be at most $MAX_NOTE_LENGTH characters"
        if (note.contains('#')) return "note must not contain '#'"
        if (note.length >= 2 && note.first() == note.last() && (note.first() == '"' || note.first() == '\''))
            return "note must not be wrapped in matching quotes"
        return null
    }

    /** The trimmed note [raw] normalizes to, or null when [noteError] rejects it. */
    fun normalizeNote(raw: String): String? = if (noteError(raw) == null) raw.trim() else null

    private const val MAX_HOSTNAME_LENGTH = 253

    /**
     * Why [raw] cannot be stored as enrollment metadata, or null when it can. Hostnames are
     * trimmed and written verbatim to a single `CORRAL_MACHINE_HOSTNAME=VALUE` line, so blank
     * text, more than 253 characters, control characters, `#` and a matching
     * surrounding quote pair would be corrupted by the tolerant reload grammar in [readValues].
     */
    fun hostnameError(raw: String): String? {
        if (raw.hasControlChars()) return "hostname must not contain control characters"
        val hostname = raw.trim()
        if (hostname.isEmpty()) return "hostname must not be blank"
        if (hostname.length > MAX_HOSTNAME_LENGTH) return "hostname must be at most $MAX_HOSTNAME_LENGTH characters"
        if (hostname.contains('#')) return "hostname must not contain '#'"
        if (hostname.length >= 2 && hostname.first() == hostname.last() && (hostname.first() == '"' || hostname.first() == '\''))
            return "hostname must not be wrapped in matching quotes"
        return null
    }

    /** The trimmed hostname [raw] normalizes to, or null when [hostnameError] rejects it. */
    fun normalizeHostname(raw: String): String? = if (hostnameError(raw) == null) raw.trim() else null

    /**
     * Normalize an IP literal to [InetAddress.hostAddress] form, or null when [raw] is not an
     * IPv4/IPv6 literal. Never performs a DNS lookup: the literal shape is fully validated first.
     */
    fun normalizeIp(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val v4 = IPV4_REGEX.matchEntire(s)
        if (v4 != null) {
            val octets = v4.groupValues.drop(1).map { it.toInt() }
            if (octets.any { it > 255 }) return null
            return runCatching {
                InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() }).hostAddress
            }.getOrNull()
        }
        if (!s.contains(':')) return null
        if (!isValidIpv6Literal(s)) return null
        return runCatching { InetAddress.getByName(s).hostAddress }.getOrNull()
    }

    /** Load all valid machine files in [dir]; absent directory yields an empty map. */
    fun load(dir: Path): Map<String, MachineEntry> {
        if (!Files.isDirectory(dir)) return emptyMap()
        val names = runCatching {
            Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .map { it.fileName.toString() }
                    .sorted()
                    .toList()
            }
        }.getOrDefault(emptyList())
        val out = LinkedHashMap<String, MachineEntry>()
        for (fileName in names) {
            if (!validName(fileName)) continue
            val values = readValues(dir.resolve(fileName))
            if (values[NAME_KEY] != fileName) continue
            val ip = normalizeIp(values[IP_KEY].orEmpty()) ?: continue
            val role = when (values[ROLE_KEY]?.trim()?.lowercase()) {
                "rule" -> DaemonRole.RULE
                "monitor" -> DaemonRole.MONITOR
                else -> continue
            }
            val enabled = when (values[ENABLED_KEY]?.trim()?.lowercase()) {
                "false" -> false
                else -> true
            }
            out[fileName] = MachineEntry(
                name = fileName,
                ip = ip,
                role = role,
                enabled = enabled,
                created = values[CREATED_KEY].orEmpty(),
                hostname = values[HOSTNAME_KEY].orEmpty(),
                note = values[NOTE_KEY].orEmpty(),
            )
        }
        return out
    }

    /**
     * Cheap change stamp over the directory listing and each file's (name, mtime, size, key);
     * 0 when [dir] is absent. Changes on create, rewrite, enable flip and remove.
     */
    fun fingerprintOf(dir: Path): Long {
        if (!Files.isDirectory(dir)) return 0L
        return runCatching {
            var h = 17L
            val names = Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .map { it.fileName.toString() }
                    .sorted()
                    .toList()
            }
            for (name in names) {
                val attrs = Files.readAttributes(dir.resolve(name), BasicFileAttributes::class.java)
                val mtime = attrs.lastModifiedTime().toInstant()
                h = h * 31 + name.hashCode()
                h = h * 31 + mtime.epochSecond
                h = h * 31 + mtime.nano
                h = h * 31 + attrs.size()
                h = h * 31 + (attrs.fileKey()?.hashCode() ?: 0)
            }
            if (h == 0L) 1L else h
        }.getOrDefault(0L)
    }

    /**
     * Write [entry] to `<dir>/<name>` atomically (temp file + rename, 0600 where POSIX perms
     * exist). An existing file keeps its comments, unknown keys and malformed lines; only the
     * known keys are updated.
     */
    fun write(dir: Path, entry: MachineEntry) {
        require(validName(entry.name)) { "invalid machine name: ${entry.name}" }
        val ip = normalizeIp(entry.ip) ?: throw IllegalArgumentException("invalid machine IP: ${entry.ip}")
        val note = normalizeNote(entry.note)
            ?: throw IllegalArgumentException("invalid machine note: ${entry.note}")
        val updates = linkedMapOf(
            NAME_KEY to entry.name,
            IP_KEY to ip,
            ROLE_KEY to when (entry.role) {
                DaemonRole.RULE -> "rule"
                DaemonRole.MONITOR -> "monitor"
            },
            ENABLED_KEY to entry.enabled.toString(),
            CREATED_KEY to clean(entry.created),
            HOSTNAME_KEY to clean(entry.hostname),
            NOTE_KEY to note,
        )
        upsert(dir.resolve(entry.name), updates)
    }

    /** Delete the machine file [name]; false for an invalid or absent name. */
    fun remove(dir: Path, name: String): Boolean {
        if (!validName(name)) return false
        val path = dir.resolve(name)
        if (!Files.isRegularFile(path)) return false
        return runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
    }

    /** Flip only the enabled line of [name], preserving every other line byte-for-byte. */
    fun setEnabled(dir: Path, name: String, enabled: Boolean): Boolean {
        if (!validName(name)) return false
        val path = dir.resolve(name)
        if (!Files.isRegularFile(path)) return false
        upsert(path, linkedMapOf(ENABLED_KEY to enabled.toString()))
        return true
    }

    /** The enabled entry whose normalized IP equals [sourceAddress], or null. */
    fun match(dir: Path, sourceAddress: String): MachineEntry? {
        val source = normalizeIp(sourceAddress) ?: return null
        return load(dir).values.firstOrNull { it.enabled && it.ip == source }
    }

    private data class RawLine(val content: String, val eol: String)

    private fun splitLines(text: String): List<RawLine> {
        val out = mutableListOf<RawLine>()
        var i = 0
        while (i < text.length) {
            val start = i
            while (i < text.length && text[i] != '\n' && text[i] != '\r') i++
            val content = text.substring(start, i)
            val eolStart = i
            if (i < text.length) {
                if (text[i] == '\r') {
                    i++
                    if (i < text.length && text[i] == '\n') i++
                } else {
                    i++
                }
            }
            out += RawLine(content, text.substring(eolStart, i))
        }
        return out
    }

    private fun keyOf(line: String): String {
        val stripped = line.substringBefore('#').trim()
        val eq = stripped.indexOf('=')
        if (eq <= 0) return ""
        return stripped.substring(0, eq).trim()
    }

    private fun readValues(path: Path): Map<String, String> = runCatching {
        Files.readAllLines(path).mapNotNull { raw ->
            val line = raw.substringBefore('#').trim()
            val eq = line.indexOf('=')
            if (eq <= 0) null
            else line.substring(0, eq).trim() to line.substring(eq + 1).trim().unquote()
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun String.unquote(): String =
        if (length >= 2 && ((first() == '"' && last() == '"') || (first() == '\'' && last() == '\'')))
            substring(1, length - 1)
        else this

    private fun clean(value: String): String = value.replace('\r', ' ').replace('\n', ' ')

    /**
     * Replace or append each key in [updates], dropping duplicates of those keys; all other
     * lines (comments, unknown keys, malformed lines) are copied with their original endings.
     */
    private fun upsert(path: Path, updates: Map<String, String>) {
        val existing: String? = if (Files.isRegularFile(path)) {
            runCatching { Files.readString(path) }.getOrNull()
        } else null
        if (existing.isNullOrEmpty()) {
            val order = KEYS.filter { it in updates } + updates.keys.filter { it !in KEYS }
            val content = buildString {
                for (key in order) append(key).append('=').append(updates.getValue(key)).append('\n')
            }
            writeAtomic(path, content)
            return
        }
        val remaining = updates.keys.toMutableSet()
        val out = StringBuilder()
        for (line in splitLines(existing)) {
            val key = keyOf(line.content)
            if (key in updates) {
                if (key in remaining) {
                    val eol = line.eol.ifEmpty { "\n" }
                    out.append(key).append('=').append(updates.getValue(key)).append(eol)
                    remaining.remove(key)
                }
            } else {
                out.append(line.content).append(line.eol)
            }
        }
        if (remaining.isNotEmpty()) {
            if (out.isNotEmpty() && !out.endsWith("\n")) out.append('\n')
            val order = KEYS.filter { it in remaining } + remaining.filter { it !in KEYS }
            for (key in order) out.append(key).append('=').append(updates.getValue(key)).append('\n')
        }
        writeAtomic(path, out.toString())
    }

    private fun writeAtomic(path: Path, content: String) {
        val dir = path.parent ?: Path.of(".")
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, "machine", ".tmp")
        try {
            Files.writeString(tmp, content)
            ownerOnly(tmp)
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
            ownerOnly(path)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        }
    }

    /** 0600 where the platform has POSIX permissions; Windows inherits the profile's ACL. */
    private fun ownerOnly(path: Path) = runCatching {
        Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
    }

    /** Strict IPv6 literal check so getByName can only ever parse, never resolve a name. */
    private fun isValidIpv6Literal(s: String): Boolean {
        if (!s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
        val doubleColon = s.indexOf("::")
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 1) >= 0) return false
        val compressed = doubleColon >= 0
        val head = if (compressed) s.substring(0, doubleColon) else s
        val tail = if (compressed) s.substring(doubleColon + 2) else ""
        val left = parseIpv6Parts(head) ?: return false
        val right = parseIpv6Parts(tail) ?: return false
        val total = left + right
        return if (compressed) total <= 7 else total == 8
    }

    private fun parseIpv6Parts(part: String): Int? {
        if (part.isEmpty()) return 0
        val pieces = part.split(':')
        if (pieces.any { it.isEmpty() }) return null
        var groups = 0
        for ((idx, p) in pieces.withIndex()) {
            if (p.contains('.')) {
                if (idx != pieces.size - 1) return null
                val octets = p.split('.')
                if (octets.size != 4) return null
                for (o in octets) {
                    if (o.isEmpty() || o.length > 3 || !o.all { it.isDigit() } || o.toInt() > 255) return null
                }
                groups += 2
            } else {
                if (p.length !in 1..4) return null
                if (!p.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                groups += 1
            }
        }
        return groups
    }
}
