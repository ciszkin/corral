package dev.corral.ui.data

import java.nio.file.Files
import java.nio.file.Path

/** Which input supplied the console's effective daemon URL. */
enum class LinkSource { ARG, ENV, RECORD, PREFS, DEFAULT }

/** The resolved daemon address plus the source that won the precedence chain. */
data class LinkResolution(val url: String, val source: LinkSource)

/**
 * What the installer-owned record says, read independently of which input won the precedence
 * chain: a `CORRAL_URL` in the environment must not hide a missing or unreadable record.
 */
sealed interface RecordFact {
    /** No record file on this machine (a plain host install). */
    data object Absent : RecordFact
    /** The file exists but names no usable `CORRAL_URL=` line. */
    data object Unusable : RecordFact
    /** The file exists and its first usable `CORRAL_URL=` line is [url]. */
    data class Usable(val url: String) : RecordFact
}

/**
 * Resolves the console's daemon URL from already-read inputs, in the order the gates on this
 * machine use: `--url`, then `CORRAL_URL`, then the installer-written record, then this client's
 * `ui.conf`, then the loopback default. Reading the record is the only filesystem touch, and it is
 * read-only — nothing here creates or rewrites a file.
 *
 * The record grammar mirrors the CLI and the adb wrapper: a line is trimmed, only a line starting
 * with `CORRAL_URL=` is considered, a blank or unusable value is skipped, a bare `host:port` gets
 * `http://`, and the first usable line wins. Matching that grammar keeps the provenance honest —
 * the console never names a record value the gates would reject.
 */
object LinkResolver {
    fun resolve(
        argUrl: String?,
        envUrl: String?,
        recordUrl: String?,
        prefsUrl: String?,
        defaultUrl: String,
    ): LinkResolution = when {
        !argUrl.isNullOrBlank() -> LinkResolution(argUrl, LinkSource.ARG)
        !envUrl.isNullOrBlank() -> LinkResolution(envUrl, LinkSource.ENV)
        !recordUrl.isNullOrBlank() -> LinkResolution(recordUrl, LinkSource.RECORD)
        !prefsUrl.isNullOrBlank() -> LinkResolution(prefsUrl, LinkSource.PREFS)
        else -> LinkResolution(defaultUrl, LinkSource.DEFAULT)
    }

    /**
     * The record's state, parsed with the same grammar as [readRecordUrl]. Present-but-unusable is
     * its own outcome so Doctor can say so instead of silently treating it as absent.
     */
    fun readRecord(path: Path): RecordFact {
        if (!runCatching { Files.exists(path) }.getOrDefault(false)) return RecordFact.Absent
        return runCatching {
            var url: String? = null
            Files.readAllLines(path).forEach { line ->
                val trimmed = line.trim()
                if (url == null && trimmed.startsWith("CORRAL_URL=")) {
                    url = normalize(trimmed.substringAfter('=').trim())
                }
            }
            url?.let(RecordFact::Usable) ?: RecordFact.Unusable
        }.getOrDefault(RecordFact.Unusable)
    }

    /** The first usable `CORRAL_URL=` line of the record, or null when the file is missing/unusable. */
    fun readRecordUrl(path: Path): String? = (readRecord(path) as? RecordFact.Usable)?.url

    /** Scheme-defaults a bare `host:port` and drops a value the gates would reject. */
    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withScheme = if (value.contains("://")) value else "http://$value"
        return withScheme.takeIf { it.hasUsableAuthority() }
    }

    private fun String.hasUsableAuthority(): Boolean {
        val authority = substringAfter("://", "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
        if (authority.isEmpty()) return false
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            return close > 1 && (authority.length == close + 1 || authority[close + 1] == ':')
        }
        return authority.substringBefore(':').isNotEmpty() &&
            authority.indexOf(':') == authority.lastIndexOf(':')
    }
}
