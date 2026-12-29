package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** The two principals a bearer token can resolve to. Rule is the local owner; monitor is read-only. */
enum class DaemonRole { RULE, MONITOR }

/**
 * An authenticated caller. [screenshotGrants] is the monitor's object-level screenshot grant set
 * (from the access file); a rule principal never carries grants — its screenshot path is the
 * unchanged local policy. [machine] names the whitelist entry when authentication came from the
 * caller's source address, and is null for a bearer-token principal.
 */
data class Principal(
    val role: DaemonRole,
    val screenshotGrants: Set<String> = emptySet(),
    val machine: String? = null,
)

/**
 * The parsed contents of one access file. Tokens are compared constant-time; a missing token line
 * means "that role never matches" (not "no auth"), which is how a half-written file fails closed.
 * [fingerprint] is the cheap (path, mtime, size, file-key) stamp the reload check uses.
 */
class AccessTable internal constructor(
    val ruleToken: String?,
    val monitorToken: String?,
    val screenshotGrants: Set<String>,
    private val stamp: Long,
) {
    /** Resolve a presented bearer value to a principal, or null when it matches no token line. */
    fun principalFor(bearer: String?): Principal? {
        if (bearer.isNullOrEmpty()) return null
        val rule = ruleToken != null && constantTimeEquals(bearer, ruleToken)
        val monitor = monitorToken != null && constantTimeEquals(bearer, monitorToken)
        return when {
            rule -> Principal(DaemonRole.RULE)
            monitor -> Principal(DaemonRole.MONITOR, screenshotGrants)
            else -> null
        }
    }

    /** Object-level screenshot decision: a monitor needs the exact serial, `*` grants all. */
    fun grantFor(p: Principal, serial: String): Boolean =
        p.role == DaemonRole.MONITOR && (screenshotGrants.contains("*") || serial in screenshotGrants)

    /** Whether both tokens exist: the remote listener's precondition (never a one-token bind). */
    fun hasBothTokens(): Boolean = ruleToken != null && monitorToken != null

    /** Changes whenever the backing file changes; the interceptor revokes on a change. */
    fun fingerprint(): Long = stamp

    private fun constantTimeEquals(presented: String, token: String): Boolean =
        MessageDigest.isEqual(presented.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
}

/**
 * `~/.config/corral/access`: the one credential channel — a 0600 `KEY=VALUE` file the daemon and
 * every local client read. The grammar is deliberately as tolerant as [EnvFile]'s (trim, strip a
 * `#` comment, ignore malformed lines), so a hand-edited or Windows-CRLF file still loads.
 *
 * Keys: `CORRAL_RULE_TOKEN`, `CORRAL_MONITOR_TOKEN`, optional `CORRAL_MONITOR_SCREENSHOTS`
 * (comma-separated serials, `*` = all, absent/blank = none). Presence of the file is what turns
 * token mode on; absence is legacy-local mode (today's behaviour exactly).
 */
object AccessFile {
    const val RULE_KEY = "CORRAL_RULE_TOKEN"
    const val MONITOR_KEY = "CORRAL_MONITOR_TOKEN"
    const val SCREENSHOTS_KEY = "CORRAL_MONITOR_SCREENSHOTS"

    private val random = SecureRandom()

    /**
     * The shipped path. The `corral.access.file` system property is a test seam (a constructor
     * argument, not an env knob — the daemon never reads credentials from the environment).
     */
    fun defaultPath(): Path =
        System.getProperty("corral.access.file")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: Path.of(System.getProperty("user.home"), ".config", "corral", "access")

    /** Parse [path], or null when it does not name a regular file (legacy-local mode). */
    fun load(path: Path): AccessTable? {
        if (!Files.isRegularFile(path)) return null
        val values = readValues(path)
        return AccessTable(
            ruleToken = values[RULE_KEY]?.takeIf { it.isNotBlank() },
            monitorToken = values[MONITOR_KEY]?.takeIf { it.isNotBlank() },
            screenshotGrants = parseGrants(values[SCREENSHOTS_KEY]),
            stamp = stampOf(path),
        )
    }

    /** A fresh 32-byte token, base64url without padding (43 characters). */
    fun generate(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * Write [token] for [role], replacing only that role's line and leaving every other line
     * (comments, the other token, grants) byte-for-byte. Callers that must not clobber an existing
     * credential — the installer — only call this for a role whose line is missing.
     */
    fun upsert(path: Path, role: DaemonRole, token: String): Path {
        val key = keyFor(role)
        val existing = if (Files.isRegularFile(path)) Files.readAllLines(path) else emptyList()
        val out = mutableListOf<String>()
        var replaced = false
        for (line in existing) {
            val k = line.substringBefore('#').substringBefore('=').trim()
            if (k == key) {
                if (!replaced) out += "$key=$token"
                replaced = true
            } else {
                out += line
            }
        }
        if (!replaced) out += "$key=$token"
        write(path, out)
        return path
    }

    /** Role → access-file key, shared by clients and the `corral access token` verb. */
    fun keyFor(role: DaemonRole): String = when (role) {
        DaemonRole.RULE -> RULE_KEY
        DaemonRole.MONITOR -> MONITOR_KEY
    }

    private fun readValues(path: Path): Map<String, String> = runCatching {
        Files.readAllLines(path).mapNotNull { raw ->
            val line = raw.substringBefore('#').trim()
            val eq = line.indexOf('=')
            if (eq <= 0) null
            else line.substring(0, eq).trim() to line.substring(eq + 1).trim().unquote()
        }.toMap()
    }.getOrDefault(emptyMap())

    /** systemd strips one matching pair of surrounding quotes; match [EnvFile] so both agree. */
    private fun String.unquote(): String =
        if (length >= 2 && ((first() == '"' && last() == '"') || (first() == '\'' && last() == '\'')))
            substring(1, length - 1)
        else this

    private fun parseGrants(raw: String?): Set<String> =
        raw.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()

    private fun stampOf(path: Path): Long = runCatching {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
        (attrs.lastModifiedTime().toMillis() * 31 + attrs.size()) xor (attrs.fileKey()?.hashCode()?.toLong() ?: 0L)
    }.getOrDefault(0L)

    /** The cheap re-stat the interceptor performs per request (0 when the file is absent). */
    fun fingerprintOf(path: Path): Long = stampOf(path)

    private fun write(path: Path, lines: List<String>) {
        val dir = path.parent ?: Path.of(".")
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, "access", ".tmp")
        try {
            Files.write(tmp, lines)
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
}
