package dev.corral

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * `GET /api/whoami`: the daemon's own statement of the caller's role and capabilities. The console
 * maps this into its existing `Capabilities` seam; absent/unanswerable means fail closed (MONITOR).
 * Reachable by any authenticated principal — it is the one route a monitor must be able to read to
 * know it is a monitor. [machine] is the whitelisted machine name, or null for bearer/legacy-local
 * principals; it is always on the wire so old clients (which ignore unknown keys) stay unaffected.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WhoamiResponse(
    val role: String,
    val capabilities: Map<String, Boolean>,
    @EncodeDefault val machine: String? = null,
)

/** The capability set advertised for [role]. Monitors get exactly the read surface. */
fun capabilitiesFor(role: DaemonRole): Map<String, Boolean> = when (role) {
    DaemonRole.RULE -> linkedMapOf(
        "pool:read" to true,
        "lease:write" to true,
        "config:write" to true,
        "emulator:control" to true,
        "screenshot:read" to true,
        "mcp:use" to true,
        "machine:admin" to true,
    )
    DaemonRole.MONITOR -> linkedMapOf(
        "pool:read" to true,
        "lease:write" to false,
        "config:write" to false,
        "emulator:control" to false,
        "screenshot:read" to false,
        "mcp:use" to false,
        "machine:admin" to false,
    )
}

/** The wire spelling of a role. */
fun roleName(role: DaemonRole): String = when (role) {
    DaemonRole.RULE -> "rule"
    DaemonRole.MONITOR -> "monitor"
}
