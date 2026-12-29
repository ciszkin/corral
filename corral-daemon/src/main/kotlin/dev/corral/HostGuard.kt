package dev.corral

import java.net.InetAddress
import java.net.NetworkInterface

/** The one loopback name accepted since the beginning (compared lowercased, port stripped). */
private const val LOOPBACK_NAME = "localhost"

/**
 * Parse a numeric IPv4 literal without DNS. Rejects empty parts, non-digits, out-of-range octets,
 * and leading zeros (ambiguous between decimal and octal across resolvers).
 */
internal fun parseIpv4Literal(text: String): InetAddress? {
    val parts = text.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
        if (part.length > 1 && part[0] == '0') return null
        val n = part.toIntOrNull() ?: return null
        if (n !in 0..255) return null
        bytes[i] = n.toByte()
    }
    return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
}

private val IPV6_LITERAL_CHARS = Regex("""[0-9A-Fa-f:.]+""")

/** Parse an IPv4/IPv6 numeric literal with no DNS lookup. */
internal fun parseIpLiteral(text: String): InetAddress? {
    parseIpv4Literal(text)?.let { return it }
    if (!text.contains(':') || !IPV6_LITERAL_CHARS.matches(text)) return null
    return runCatching { InetAddress.getByName(text) }.getOrNull()
}

/** DNS host-name syntax: dot-separated 1..63 char alnum/hyphen labels, never all-numeric. */
internal fun isDnsHostName(text: String): Boolean {
    val name = text.removeSuffix(".")
    if (name.isEmpty() || name.length > 253) return false
    if (name.all { it in '0'..'9' || it == '.' }) return false
    return name.split('.').all { label ->
        label.isNotEmpty() && label.length <= 63 &&
            label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' }
    }
}

/**
 * A valid CORRAL_BIND value: a numeric IP literal (including 0.0.0.0 for all interfaces) or a
 * syntactically valid host name. Bracketed IPv6 is not accepted here (that spelling belongs to
 * Host headers/URLs); use the bare address, e.g. ::1.
 */
internal fun bindHostValid(value: String): Boolean {
    val v = value.trim()
    if (v.isEmpty() || v.any { it.isWhitespace() || it.isISOControl() }) return false
    if (v.startsWith("[") || v.endsWith("]")) return false
    parseIpLiteral(v)?.let { return true }
    return isDnsHostName(v)
}

internal fun asciiPreview(raw: String): String = buildString {
    raw.take(80).forEach { c -> append(if (c.code in 0x20..0x7E) c else '?') }
}

/**
 * Effective CORRAL_BIND (file > environment > default "127.0.0.1"). An explicitly supplied but
 * unparseable value fails fast instead of silently falling back, and the message is pure ASCII.
 */
internal fun resolveBindHost(config: DaemonConfig): String {
    val raw = config.fileValue("CORRAL_BIND")?.takeIf { it.isNotBlank() }
        ?: config.get("CORRAL_BIND", useFile = false)
    val host = raw.trim()
    if (!bindHostValid(host)) throw IllegalStateException(
        "corral: CORRAL_BIND '${asciiPreview(raw)}' is not a valid bind address or host name " +
            "(use an IP address, 0.0.0.0 or a host name; default 127.0.0.1)")
    return host
}

/** Accepts a `Host` header (`127.0.0.1:8798`, `[::1]:8798`) or an `Origin` URL (`http://[::1]:3000`). */
internal fun bareHost(value: String): String {
    val host = value.substringAfter("//", value)
    val bare = if (host.startsWith("[")) host.substringAfter("[").substringBefore("]")
               else host.substringBefore(":")
    return bare.lowercase()
}

/** Addresses currently assigned to any network interface, including loopback and tailnet/LAN. */
internal fun machineInterfaceAddresses(): List<InetAddress> = runCatching {
    val out = mutableListOf<InetAddress>()
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching emptyList()
    while (interfaces.hasMoreElements()) {
        val nif = interfaces.nextElement()
        val addresses = nif.inetAddresses
        while (addresses.hasMoreElements()) out += addresses.nextElement()
    }
    out
}.getOrDefault(emptyList())

/** This machine's names: OS hostname and env names. Never a reverse-DNS lookup. */
internal fun machineHostNames(env: Map<String, String> = System.getenv()): Set<String> = buildSet {
    env["COMPUTERNAME"]?.takeIf { it.isNotBlank() }?.let(::add)
    env["HOSTNAME"]?.takeIf { it.isNotBlank() }?.let(::add)
    runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() }?.let(::add)
    val domain = env["USERDNSDOMAIN"]?.takeIf { it.isNotBlank() && !it.equals("(none)", ignoreCase = true) }
    val host = env["COMPUTERNAME"]?.takeIf { it.isNotBlank() }
    if (domain != null && host != null) add("$host.$domain")
}

/** Whether a configured bind address denotes a loopback listener (localhost, 127/8, ::1). */
internal fun bindHostIsLoopback(bindHost: String): Boolean {
    val host = bindHost.trim().removeSuffix(".")
    if (host.equals(LOOPBACK_NAME, ignoreCase = true)) return true
    return parseIpLiteral(host)?.isLoopbackAddress == true
}

/** The canonical single-connector loopback binds: plain 127.0.0.1 and localhost forms only. */
internal fun isCanonicalLoopbackBind(bindHost: String): Boolean {
    val host = bindHost.trim().lowercase().removeSuffix(".")
    return host == "127.0.0.1" || host == LOOPBACK_NAME
}

/** Whether a configured bind address denotes every interface (0.0.0.0 or ::). */
internal fun bindHostIsWildcard(bindHost: String): Boolean =
    parseIpLiteral(bindHost.trim())?.isAnyLocalAddress == true

/**
 * The DNS-rebinding guard's allow-list. A Host header's host-part (or an Origin URL's host) is
 * accepted when it is:
 *  (a) a loopback name (`localhost`) or a loopback IP literal (`127.0.0.1`, other 127/8, `::1`);
 *  (b) an IP literal assigned to ANY local network interface of this machine (tailnet 100.x,
 *      LAN addresses, local IPv6);
 *  (c) this machine's own hostname, with or without its domain suffix (both the full name and
 *      its first label are kept for every local name).
 * Everything else is refused. Names compare case-insensitively and any :port is stripped.
 * No DNS lookup is ever made for an incoming host string: only numeric-literal parsing.
 * Both interface addresses and local names are re-read per check, so a late interface/name is seen.
 */
internal class HostAllowList(
    private val localAddresses: () -> Collection<InetAddress> = ::machineInterfaceAddresses,
    private val hostNames: () -> Collection<String> = ::machineHostNames,
) {
    constructor(localAddresses: Collection<InetAddress>, hostNames: Collection<String>) :
        this({ localAddresses }, { hostNames })

    private fun normalizedNames(): Set<String> = buildSet {
        hostNames().forEach { raw ->
            val normalized = raw.trim().lowercase().removeSuffix(".")
            if (normalized.isEmpty()) return@forEach
            add(normalized)
            val dot = normalized.indexOf('.')
            if (dot > 0) add(normalized.substring(0, dot))
        }
    }

    fun allows(hostHeader: String): Boolean {
        val host = bareHost(hostHeader).removeSuffix(".")
        if (host.isEmpty()) return false
        if (host == LOOPBACK_NAME) return true
        val ip = parseIpLiteral(host)
        if (ip != null) {
            if (ip.isLoopbackAddress) return true
            return localAddresses().any { it.address.contentEquals(ip.address) }
        }
        return host in normalizedNames()
    }

    companion object {
        /** The fixed loopback-only list used while the daemon binds loopback (the default). */
        val loopbackOnly: HostAllowList =
            HostAllowList(localAddresses = { emptyList() }, hostNames = { emptyList() })
    }
}

/**
 * The Host guard's scope: the fixed loopback list while CORRAL_BIND is loopback (default), the
 * widened local-interface/hostname list only when a non-loopback bind is configured.
 */
internal fun hostAllowListFor(
    bindHost: String,
    widened: () -> HostAllowList = { HostAllowList() },
): HostAllowList = if (bindHostIsLoopback(bindHost)) HostAllowList.loopbackOnly else widened()
