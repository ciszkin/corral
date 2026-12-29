package dev.corral.ui.app

import dev.corral.ui.Capabilities

/** Who controls the daemon this console is attached to. Text, not colour, carries this in the UI. */
enum class Role { HOST, MONITOR }

/** Where [Role] came from: an explicit daemon statement, the local override, or the fail-closed default. */
enum class RoleSource { DAEMON_CAPABILITY, ENV_OVERRIDE, DEFAULT_NO_CAPABILITY }

/**
 * The only inputs to role resolution: what the daemon says about its host, and the local
 * `CORRAL_UI_ROLE` value when one was supplied by the process entry point.
 */
data class RoleInputs(val daemonHost: Boolean?, val overrideRole: Role? = null)

/**
 * Classifies the session. A daemon that says it hosts the devices classifies HOST; a daemon that says
 * it does not, and one that says nothing at all, classify MONITOR — a missing statement never means
 * authority. The local override applies only when the daemon said nothing; an explicit daemon answer
 * always wins, including an explicit MONITOR. This is a pure function with no I/O and no ambient state.
 */
fun resolveRole(inputs: RoleInputs): Pair<Role, RoleSource> = when (inputs.daemonHost) {
    true -> Role.HOST to RoleSource.DAEMON_CAPABILITY
    false -> Role.MONITOR to RoleSource.DAEMON_CAPABILITY
    null -> when (val override = inputs.overrideRole) {
        null -> Role.MONITOR to RoleSource.DEFAULT_NO_CAPABILITY
        else -> override to RoleSource.ENV_OVERRIDE
    }
}

/** Parses `CORRAL_UI_ROLE`; anything other than host/monitor is ignored, never guessed. */
fun roleOverride(raw: String?): Role? = when (raw?.trim()?.lowercase()) {
    "host" -> Role.HOST
    "monitor" -> Role.MONITOR
    else -> null
}

/**
 * ANDs the session role with the daemon's own capability object. MONITOR cannot mutate anything,
 * whatever the daemon offers; HOST keeps the daemon's flags exactly, so a daemon that withholds one
 * control still withholds it. This is a UX layer — the daemon is not enforcing any of it yet.
 */
fun effectiveCapabilities(role: Role, daemon: Capabilities): Capabilities = when (role) {
    Role.HOST -> daemon
    Role.MONITOR -> daemon.copy(
        canForceFree = false,
        canSaveConfig = false,
        canControlEmulators = false,
        canInstallUpdate = false,
        canManageMachines = false,
    )
}
