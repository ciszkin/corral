package dev.corral.ui.config

import dev.corral.UpdateInfo
import dev.corral.ui.Capabilities
import dev.corral.ui.architecture.MviEffect
import dev.corral.ui.architecture.MviIntent
import dev.corral.ui.architecture.MviState
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigRules
import dev.corral.ui.data.EnrollmentInfo
import dev.corral.ui.data.MachineInfo

data class ConfigState(
    val loaded: ConfigResponse? = null,
    val loadFailed: Boolean = false,
    val editing: ConfigRules? = null,
    val settings: Map<String, String> = emptyMap(),
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val restartRequired: Boolean = false,
    val clearBlocked: Boolean = false,
    // --- update surface: automatic check, explicit apply ---
    val update: UpdateInfo? = null,
    val updateChecking: Boolean = false,
    val updateCheckFailed: Boolean = false,
    val confirmInstall: Boolean = false,
    val installing: Boolean = false,
    val installed: Boolean = false,
    /** The window must exit because a console on the new version has been started in its place. */
    val relaunching: Boolean = false,
    /** The applier's own honest failure, shown verbatim. */
    val installError: String? = null,
    /** Effective capabilities: the daemon's flags ANDed with the session role (MONITOR -> all false). */
    val capabilities: Capabilities = Capabilities(false),
    // --- machine whitelist management: rule consoles only ---
    val machines: List<MachineInfo> = emptyList(),
    val machinesError: String? = null,
    /** Pending rule grant waiting for the second confirmation (W3). */
    val machineRuleConfirm: MachineInfo? = null,
    val enrollmentRequests: List<EnrollmentInfo> = emptyList(),
    val enrollmentError: String? = null,
) : MviState

private val RulesConcepts = listOf("readonly", "valueflags", "shell_skip", "init_floor", "-s")

internal fun String.isRulesMessage(): Boolean = RulesConcepts.any { contains(it) }


sealed interface ConfigIntent : MviIntent {
    data object Load : ConfigIntent
    data class EditRules(val rules: ConfigRules) : ConfigIntent
    data class EditSetting(val key: String, val value: String) : ConfigIntent
    data object Save : ConfigIntent
    data object Discard : ConfigIntent
    data object ResetToDefaults : ConfigIntent
    data object ResetRules : ConfigIntent
    /** A user-pressed "Check now": asks the daemon for a fresh check. */
    data object CheckUpdate : ConfigIntent
    data object AskInstall : ConfigIntent
    data object CancelInstall : ConfigIntent
    /** The deliberate, user-confirmed apply. Nothing downloads on any other intent. */
    data object ConfirmInstall : ConfigIntent
    /** Reload the whitelisted machine list. */
    data object RefreshMachines : ConfigIntent
    data class AddMachine(val name: String, val ip: String, val role: String, val note: String) : ConfigIntent
    data class SetMachineEnabled(val name: String, val enabled: Boolean) : ConfigIntent
    data class SetMachineRole(val name: String, val role: String) : ConfigIntent
    data class RemoveMachine(val name: String) : ConfigIntent
    /** Performs the pending rule grant held in `machineRuleConfirm`. */
    data object ConfirmRuleChange : ConfigIntent
    data object DismissRuleChange : ConfigIntent
    data object RefreshEnrollmentRequests : ConfigIntent
    data class ApproveEnrollment(val requestId: String, val role: String) : ConfigIntent
    data class RejectEnrollment(val requestId: String) : ConfigIntent
}

sealed interface ConfigEffect : MviEffect {
    data class Saved(val restartRequired: Boolean) : ConfigEffect
    data class SaveFailed(val errors: List<String>) : ConfigEffect
}
