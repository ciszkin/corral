package dev.corral.ui.config

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Button
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import dev.corral.ui.components.CorralPill
import dev.corral.ui.data.EnrollmentInfo
import dev.corral.ui.icons.Icons
import dev.corral.ui.theme.Dimens
import dev.corral.ui.theme.LocalExtendedColors
import dev.corral.ui.theme.LocalMonoFont

/** Approval always starts at monitor, even when the requester asked for rule. */
internal fun initialEnrollmentRole(): String = "monitor"

internal fun enrollmentIdentityText(item: EnrollmentInfo): String =
    "${item.sourceIp.ifBlank { "no address" }} - hostname " +
        "${item.hostname.ifBlank { "unknown" }} (self-reported, unverified)"

internal fun enrollmentRequestedRoleText(item: EnrollmentInfo): String = "requested role: ${item.role}"

internal fun enrollmentAgeExpiryText(item: EnrollmentInfo): String =
    "age ${item.ageSeconds}s" + if (item.pendingExpiresAt.isBlank()) "" else " - expires ${item.pendingExpiresAt}"

/**
 * Pending credential-free enrollment cards, rendered above the whitelisted rows for rule consoles.
 * Choosing `rule` only changes the card's picker; clicking Approve with `rule` opens the shipped W3
 * rule confirmation dialog through `ConfigIntent.ApproveEnrollment`.
 */
@Composable
fun EnrollmentRequestsSection(
    state: ConfigState,
    onConfigIntent: (ConfigIntent) -> Unit,
) {
    val colors = LocalExtendedColors.current
    if (state.enrollmentRequests.isEmpty() && state.enrollmentError == null) return
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimens.space8),
    ) {
        if (state.enrollmentRequests.isNotEmpty()) {
            Text("Pending enrollment requests", style = MaterialTheme.typography.subtitle2)
        }
        state.enrollmentRequests.forEach { item ->
            EnrollmentRequestCard(item, onConfigIntent)
        }
        state.enrollmentError?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.caption,
                color = MaterialTheme.colors.error,
            )
        }
    }
    Spacer(Modifier.size(Dimens.space12))
}

@Composable
private fun EnrollmentRequestCard(
    item: EnrollmentInfo,
    onConfigIntent: (ConfigIntent) -> Unit,
) {
    val colors = LocalExtendedColors.current
    var role by remember(item.requestId) { mutableStateOf(initialEnrollmentRole()) }
    val requestedRule = item.role == "rule"
    Column(
        Modifier.fillMaxWidth()
            .background(colors.containerLow, RoundedCornerShape(Dimens.radiusSm))
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusSm))
            .padding(Dimens.space12),
        verticalArrangement = Arrangement.spacedBy(Dimens.space8),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                item.name,
                fontFamily = LocalMonoFont.current,
                fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.body1,
                modifier = Modifier.weight(1f),
            )
            CorralPill(
                text = enrollmentRequestedRoleText(item),
                container = if (requestedRule) colors.warningContainer else colors.containerHigh,
                content = if (requestedRule) colors.onWarningContainer else colors.onSurfaceVariant,
                icon = if (requestedRule) Icons.AlertTriangle else Icons.Shield,
            )
        }
        Text(
            enrollmentIdentityText(item),
            fontFamily = LocalMonoFont.current,
            style = MaterialTheme.typography.caption,
            color = colors.onSurfaceVariant,
        )
        Text(
            enrollmentAgeExpiryText(item),
            style = MaterialTheme.typography.caption,
            color = colors.onSurfaceVariant,
        )
        if (item.note.isNotBlank()) {
            Text(item.note, style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onSurface)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Approve as", style = MaterialTheme.typography.caption, color = colors.onSurfaceVariant)
            Spacer(Modifier.width(Dimens.space8))
            RolePicker(role) { role = it }
        }
        if (role == "rule") {
            Text(
                "Rule grants leases, config writes, emulator control and /mcp. You will confirm again before it is granted.",
                style = MaterialTheme.typography.caption,
                color = colors.warning,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space8)) {
            Button(onClick = { onConfigIntent(ConfigIntent.ApproveEnrollment(item.requestId, role)) }) {
                Text("Approve")
            }
            TextButton(onClick = { onConfigIntent(ConfigIntent.RejectEnrollment(item.requestId)) }) {
                Text("Reject")
            }
        }
    }
}
