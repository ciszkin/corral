package dev.corral.ui.config

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.corral.ui.components.CorralPill
import dev.corral.ui.components.SectionHeader
import dev.corral.ui.data.MachineInfo
import dev.corral.ui.icons.Icons
import dev.corral.ui.theme.Dimens
import dev.corral.ui.theme.LocalExtendedColors
import dev.corral.ui.theme.LocalMonoFont

/**
 * Rule-console machine whitelist management: the table of paired machines, an add form, and
 * enable/disable, role and remove controls. Granting the `rule` role never reaches the daemon
 * until the second confirmation in [RuleConfirmDialog].
 */
@Composable
fun MachinesSection(
    state: ConfigState,
    onConfigIntent: (ConfigIntent) -> Unit,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalExtendedColors.current
    Column(Modifier.fillMaxWidth()) {
        SectionHeader(Icons.Server, "Machines", expanded, onToggle) {
            CorralPill(
                text = "${state.machines.size} whitelisted" +
                    if (state.enrollmentRequests.isEmpty()) "" else " - ${state.enrollmentRequests.size} pending",
                container = colors.containerHigh,
                content = colors.onSurfaceVariant,
            )
        }
        if (!expanded) return
        Text(
            "Machines listed here may reach the daemon without a bearer token from their exact IP. " +
                "A monitor is read-only; a rule machine has the host's full authority.",
            style = MaterialTheme.typography.body2,
            color = colors.onSurfaceVariant,
        )
        Spacer(Modifier.size(Dimens.space12))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onConfigIntent(ConfigIntent.RefreshMachines) }) {
                Text("Refresh")
            }
        }
        state.machinesError?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.caption,
                color = MaterialTheme.colors.error,
            )
            Spacer(Modifier.size(Dimens.space8))
        }
        EnrollmentRequestsSection(state, onConfigIntent)
        if (state.machines.isEmpty()) {
            Text(
                "No whitelisted machines yet.",
                style = MaterialTheme.typography.body2,
                color = colors.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.space8)) {
                state.machines.forEach { machine ->
                    MachineRow(
                        machine = machine,
                        onEnable = { enabled -> onConfigIntent(ConfigIntent.SetMachineEnabled(machine.name, enabled)) },
                        onRole = { role -> onConfigIntent(ConfigIntent.SetMachineRole(machine.name, role)) },
                        onRemove = { onConfigIntent(ConfigIntent.RemoveMachine(machine.name)) },
                    )
                }
            }
        }
        Spacer(Modifier.size(Dimens.space16))
        AddMachineForm(onConfigIntent)
    }
    state.machineRuleConfirm?.let { pending ->
        RuleConfirmDialog(
            machine = pending,
            onConfirm = { onConfigIntent(ConfigIntent.ConfirmRuleChange) },
            onDismiss = { onConfigIntent(ConfigIntent.DismissRuleChange) },
        )
    }
}

@Composable
private fun MachineRow(
    machine: MachineInfo,
    onEnable: (Boolean) -> Unit,
    onRole: (String) -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalExtendedColors.current
    val isRule = machine.role == "rule"
    Column(
        Modifier.fillMaxWidth()
            .background(colors.containerLow, RoundedCornerShape(Dimens.radiusSm))
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusSm))
            .padding(Dimens.space12),
        verticalArrangement = Arrangement.spacedBy(Dimens.space8),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                machine.name,
                fontFamily = LocalMonoFont.current,
                fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.body1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            CorralPill(
                text = machine.role,
                container = if (isRule) colors.warningContainer else colors.containerHigh,
                content = if (isRule) colors.onWarningContainer else colors.onSurfaceVariant,
                icon = if (isRule) Icons.AlertTriangle else Icons.Shield,
            )
            Spacer(Modifier.width(Dimens.space6))
            CorralPill(
                text = if (machine.enabled) "enabled" else "disabled",
                container = if (machine.enabled) colors.positiveContainer else colors.containerHigh,
                content = if (machine.enabled) colors.onPositiveContainer else colors.onSurfaceVariant,
            )
        }
        Text(
            buildString {
                append(machine.ip.ifBlank { "no address" })
                if (machine.hostname.isNotBlank()) append(" - ${machine.hostname}")
                if (machine.note.isNotBlank()) append(" - ${machine.note}")
            },
            fontFamily = LocalMonoFont.current,
            style = MaterialTheme.typography.caption,
            color = colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space8)) {
            TextButton(onClick = { onEnable(!machine.enabled) }) {
                Text(if (machine.enabled) "Disable" else "Enable")
            }
            TextButton(onClick = { onRole(if (isRule) "monitor" else "rule") }) {
                Text(if (isRule) "Make monitor" else "Grant rule...")
            }
            TextButton(onClick = onRemove) {
                Text("Remove")
            }
        }
    }
}

@Composable
private fun AddMachineForm(onConfigIntent: (ConfigIntent) -> Unit) {
    val colors = LocalExtendedColors.current
    var name by remember { mutableStateOf("") }
    var ip by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("monitor") }
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.space8)) {
        Text("Add machine", style = MaterialTheme.typography.subtitle1)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = ip,
            onValueChange = { ip = it },
            label = { Text("IP address") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = note,
            onValueChange = { note = it },
            label = { Text("Note (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Role", style = MaterialTheme.typography.caption, color = colors.onSurfaceVariant)
            Spacer(Modifier.width(Dimens.space8))
            RolePicker(role) { role = it }
        }
        if (role == "rule") {
            Text(
                "Rule grants leases, config writes, emulator control and /mcp. You will confirm again before it is saved.",
                style = MaterialTheme.typography.caption,
                color = colors.warning,
            )
        }
        Button(
            onClick = {
                onConfigIntent(ConfigIntent.AddMachine(name.trim(), ip.trim(), role, note.trim()))
                name = ""
                ip = ""
                note = ""
                role = "monitor"
            },
            enabled = name.isNotBlank() && ip.isNotBlank(),
        ) {
            Text("Add machine")
        }
    }
}

@Composable
fun RolePicker(selected: String, onSelect: (String) -> Unit) {
    val colors = LocalExtendedColors.current
    Row(
        Modifier.clip(RoundedCornerShape(Dimens.radiusPill))
            .background(colors.containerLow)
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusPill))
            .padding(Dimens.space2),
    ) {
        listOf("monitor", "rule").forEach { option ->
            val on = option == selected
            Row(
                Modifier.clip(RoundedCornerShape(Dimens.radiusPill))
                    .background(if (on) colors.secondaryContainer else Color.Transparent)
                    .clickable { onSelect(option) }
                    .padding(horizontal = Dimens.space16, vertical = Dimens.space8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    option,
                    style = MaterialTheme.typography.body2,
                    color = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RuleConfirmDialog(
    machine: MachineInfo,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Grant rule powers to ${machine.name}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.space8)) {
                Text(
                    "${machine.name} (${machine.ip.ifBlank { "no address" }}) will act with the host's " +
                        "full authority for every request from that machine.",
                )
                Text(
                    "Rule powers include leases (claim and free devices), config writes, emulator control, " +
                        "and the /mcp endpoint. A monitor is read-only.",
                )
                Text("Only whitelist a tailnet machine you control.")
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = MaterialTheme.colors.error,
                    contentColor = MaterialTheme.colors.onError,
                ),
            ) { Text("Grant rule") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
