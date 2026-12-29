package dev.corral.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.AlertDialog
import androidx.compose.material.Button
import androidx.compose.material.Checkbox
import androidx.compose.material.Divider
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
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import dev.corral.ui.components.CorralPill
import dev.corral.ui.data.ProbeOutcome
import dev.corral.ui.data.ProbeState
import dev.corral.ui.data.connectionLinesPreview
import dev.corral.ui.data.parseSocketTarget
import dev.corral.ui.icons.AppIcon
import dev.corral.ui.icons.Icons
import dev.corral.ui.resources.Res
import dev.corral.ui.resources.cancel
import dev.corral.ui.resources.connection_apply_desc
import dev.corral.ui.resources.connection_apply_gates
import dev.corral.ui.resources.connection_apply_toggle
import dev.corral.ui.resources.connection_daemon
import dev.corral.ui.resources.connection_daemon_ok
import dev.corral.ui.resources.connection_dismiss
import dev.corral.ui.resources.connection_edit_endpoint
import dev.corral.ui.resources.connection_env_warning
import dev.corral.ui.resources.connection_not_written
import dev.corral.ui.resources.connection_preview_note
import dev.corral.ui.resources.connection_preview_title
import dev.corral.ui.resources.connection_record_path
import dev.corral.ui.resources.connection_record_written
import dev.corral.ui.resources.connection_save
import dev.corral.ui.resources.connection_socket
import dev.corral.ui.resources.connection_socket_desc
import dev.corral.ui.resources.connection_socket_ok
import dev.corral.ui.resources.connection_socket_row
import dev.corral.ui.resources.connection_source
import dev.corral.ui.resources.connection_status_blocked
import dev.corral.ui.resources.connection_status_fail
import dev.corral.ui.resources.connection_status_ok
import dev.corral.ui.resources.connection_test
import dev.corral.ui.resources.connection_token
import dev.corral.ui.resources.connection_token_desc
import dev.corral.ui.resources.connection_test_checking
import dev.corral.ui.resources.connection_test_untested
import dev.corral.ui.resources.connection_title
import dev.corral.ui.resources.connection_url
import dev.corral.ui.resources.connection_will_write
import dev.corral.ui.resources.retry
import dev.corral.ui.resources.settings_readonly_monitor
import dev.corral.ui.theme.Dimens
import dev.corral.ui.theme.LocalExtendedColors
import dev.corral.ui.theme.LocalMonoFont
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.stringResource

/**
 * The connection editor over the shared [AppState]: drafts, the exact record lines, the explicit
 * apply consent, the env-shadow warning, separate probe rows and the step-named apply error.
 * Nothing is written until Apply/Save dispatches the extended `Connect`.
 */
@Composable
internal fun ConnectionDialog(state: AppState, onIntent: (AppIntent) -> Unit, onDismiss: () -> Unit) {
    val colors = LocalExtendedColors.current
    var url by remember(state.url) { mutableStateOf(state.url) }
    var socket by remember(state.adbSocket) { mutableStateOf(state.adbSocket) }
    var token by remember(state.sessionToken) { mutableStateOf(state.sessionToken) }
    val canMutate = state.role == Role.HOST
    val canApply = url.isNotBlank() && (!state.applyToGates || parseSocketTarget(socket) != null)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.connection_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Dimens.space12),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        state.url,
                        fontFamily = LocalMonoFont.current,
                        style = MaterialTheme.typography.caption,
                    )
                    Spacer(Modifier.width(Dimens.space8))
                    Text(
                        stringResource(Res.string.connection_source, stringResource(sourceLabelRes(state.urlSource))),
                        style = MaterialTheme.typography.caption,
                        color = colors.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    singleLine = true,
                    label = { Text(stringResource(Res.string.connection_url)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = socket,
                    onValueChange = { socket = it },
                    singleLine = true,
                    label = { Text(stringResource(Res.string.connection_socket)) },
                    placeholder = { Text(stringResource(Res.string.connection_socket_desc)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                // The bearer is not a draft like the URL: it is the session's credential, held in
                // memory only and replaced on the next Apply. A local console starts with the rule
                // token from ~/.config/corral/access; a remote monitor pastes its monitor token.
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    singleLine = true,
                    label = { Text(stringResource(Res.string.connection_token)) },
                    placeholder = { Text(stringResource(Res.string.connection_token_desc)) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionEnvBanner(state.envShadow)
                ConnectionPreviewBlock(state, connectionLinesPreview(url, socket))
                // Row 104's gate, extended to the connection editor (row 103): a MONITOR keeps the
                // preview and the probe, but both write paths — the record consent and Apply —
                // are absent, not disabled, and the ViewModel refuses the same Connect.
                if (!canMutate) {
                    Text(
                        stringResource(Res.string.settings_readonly_monitor),
                        style = MaterialTheme.typography.caption,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (canMutate) {
                    ConnectionApplyToggle(state.applyToGates) { onIntent(AppIntent.SetApplyToGates(it)) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onIntent(AppIntent.TestConnection(url, socket, token)) }) {
                        AppIcon(Icons.Activity, contentDescription = null, modifier = Modifier.size(Dimens.iconMd))
                        Spacer(Modifier.width(Dimens.space8))
                        Text(stringResource(Res.string.connection_test))
                    }
                }
                ConnectionProbeRows(state.probe)
                state.applyError?.let { error ->
                    ConnectionErrorLine(
                        error = error,
                        onRetry = if (canMutate) {
                            { onIntent(AppIntent.Connect(url, state.prefs.owner, socket, state.applyToGates, token)) }
                        } else {
                            null
                        },
                        onDismiss = { onIntent(AppIntent.DismissConnectionError) },
                    )
                }
            }
        },
        confirmButton = {
            // A MONITOR gets no Apply/Save at all (see the notice above); Cancel is the only exit.
            if (canMutate) {
                Button(
                    onClick = { onIntent(AppIntent.Connect(url, state.prefs.owner, socket, state.applyToGates, token)) },
                    enabled = canApply,
                ) {
                    Text(
                        stringResource(
                            if (state.applyToGates) Res.string.connection_apply_gates else Res.string.connection_save,
                        ),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
        },
    )
}

/** The two record lines, always visible: the consent below governs exactly this text. */
@Composable
internal fun ConnectionPreviewBlock(state: AppState, text: String) {
    val colors = LocalExtendedColors.current
    Column(
        Modifier.fillMaxWidth()
            .background(colors.containerLow, RoundedCornerShape(Dimens.radiusSm))
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusSm))
            .padding(Dimens.space12),
        verticalArrangement = Arrangement.spacedBy(Dimens.space8),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(Res.string.connection_preview_title),
                style = MaterialTheme.typography.body2.copy(fontWeight = FontWeight.Medium),
                modifier = Modifier.weight(1f),
            )
            val failedRecord = state.applyError?.startsWith("ui.conf:") == true
            val refusedRecord = state.applyError?.startsWith("record:") == true
            when {
                failedRecord -> CorralPill(
                    stringResource(Res.string.connection_record_written),
                    colors.positiveContainer, colors.onPositiveContainer, icon = Icons.CheckCircle,
                )
                refusedRecord -> CorralPill(
                    stringResource(Res.string.connection_not_written),
                    colors.errorContainer, colors.onErrorContainer, icon = Icons.XCircle,
                )
                state.applyToGates -> CorralPill(
                    stringResource(Res.string.connection_will_write),
                    colors.tertiaryContainer, colors.onTertiaryContainer, icon = Icons.Save,
                )
                else -> CorralPill(
                    stringResource(Res.string.connection_not_written),
                    colors.mutedContainer, colors.onMutedContainer, icon = Icons.MinusCircle,
                )
            }
        }
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Text(
                text,
                fontFamily = LocalMonoFont.current,
                style = MaterialTheme.typography.body2,
                softWrap = false,
            )
        }
        Text(
            stringResource(Res.string.connection_preview_note, stringResource(Res.string.connection_record_path)),
            style = MaterialTheme.typography.caption,
            color = colors.onSurfaceVariant,
        )
    }
}

/** Non-blocking env-shadow warning: it names the winning variable(s) and never claims success. */
@Composable
internal fun ConnectionEnvBanner(names: List<String>) {
    if (names.isEmpty()) return
    val colors = LocalExtendedColors.current
    Row(
        Modifier.fillMaxWidth()
            .background(colors.warningContainer, RoundedCornerShape(Dimens.radiusSm))
            .padding(Dimens.space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(Icons.AlertTriangle, contentDescription = null, modifier = Modifier.size(Dimens.iconSm),
            tint = colors.onWarningContainer)
        Spacer(Modifier.width(Dimens.space8))
        Text(
            stringResource(Res.string.connection_env_warning, names.joinToString(", ")),
            style = MaterialTheme.typography.caption,
            color = colors.onWarningContainer,
        )
    }
}

/** Checkbox semantics, not a switch: consent for a deferred file write, paired with the commit. */
@Composable
internal fun ConnectionApplyToggle(enabled: Boolean, onToggle: (Boolean) -> Unit) {
    val colors = LocalExtendedColors.current
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.radiusSm))
            .clickable(role = SemanticsRole.Checkbox) { onToggle(!enabled) }
            .padding(end = Dimens.space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = enabled, onCheckedChange = onToggle)
        Spacer(Modifier.width(Dimens.space4))
        Column {
            Text(
                stringResource(Res.string.connection_apply_toggle),
                style = MaterialTheme.typography.body2.copy(fontWeight = FontWeight.Medium),
            )
            Text(
                stringResource(Res.string.connection_apply_desc),
                style = MaterialTheme.typography.caption,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

/** Daemon and socket verdicts as separate doctor-style rows, never folded into one banner. */
@Composable
internal fun ConnectionProbeRows(probe: ProbeState) {
    val colors = LocalExtendedColors.current
    if (!probe.testing && probe.daemon == null && probe.socket == null) {
        Text(
            stringResource(Res.string.connection_test_untested),
            style = MaterialTheme.typography.caption,
            color = colors.onSurfaceVariant,
        )
        return
    }
    Column(
        Modifier.fillMaxWidth()
            .background(colors.containerLow, RoundedCornerShape(Dimens.radiusSm))
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusSm))
            .clip(RoundedCornerShape(Dimens.radiusSm)),
    ) {
        if (probe.testing) {
            ProbeRow(
                Icons.Loader, colors.tertiary,
                stringResource(Res.string.connection_daemon),
                stringResource(Res.string.connection_test_checking),
                stringResource(Res.string.connection_test_checking), colors.tertiary,
            )
            Divider(color = colors.outlineVariant)
            ProbeRow(
                Icons.Loader, colors.tertiary,
                stringResource(Res.string.connection_socket_row),
                stringResource(Res.string.connection_test_checking),
                stringResource(Res.string.connection_test_checking), colors.tertiary,
            )
            return@Column
        }
        probe.daemon?.let { DaemonRow(it) }
        if (probe.daemon != null && probe.socket != null) Divider(color = colors.outlineVariant)
        probe.socket?.let { SocketRow(it) }
    }
}

@Composable
private fun DaemonRow(outcome: ProbeOutcome) {
    val colors = LocalExtendedColors.current
    when (outcome) {
        is ProbeOutcome.DaemonOk -> ProbeRow(
            Icons.CheckCircle, colors.positive,
            stringResource(Res.string.connection_daemon),
            if (outcome.version.isBlank()) "-"
            else stringResource(Res.string.connection_daemon_ok, outcome.version),
            stringResource(Res.string.connection_status_ok), colors.positive,
        )
        is ProbeOutcome.DaemonFailed -> {
            val blocked = outcome.reason.contains("HTTP 403")
            ProbeRow(
                if (blocked) Icons.AlertTriangle else Icons.XCircle,
                if (blocked) colors.warning else MaterialTheme.colors.error,
                stringResource(Res.string.connection_daemon),
                outcome.reason,
                stringResource(
                    if (blocked) Res.string.connection_status_blocked else Res.string.connection_status_fail,
                ),
                if (blocked) colors.warning else MaterialTheme.colors.error,
            )
        }
        else -> Unit
    }
}

@Composable
private fun SocketRow(outcome: ProbeOutcome) {
    val colors = LocalExtendedColors.current
    when (outcome) {
        is ProbeOutcome.SocketOk -> ProbeRow(
            Icons.CheckCircle, colors.positive,
            stringResource(Res.string.connection_socket_row),
            stringResource(Res.string.connection_socket_ok, outcome.target),
            stringResource(Res.string.connection_status_ok), colors.positive,
        )
        is ProbeOutcome.SocketFailed -> ProbeRow(
            Icons.XCircle, MaterialTheme.colors.error,
            stringResource(Res.string.connection_socket_row),
            if (outcome.target.isBlank()) outcome.reason else "${outcome.target} — ${outcome.reason}",
            stringResource(Res.string.connection_status_fail), MaterialTheme.colors.error,
        )
        else -> Unit
    }
}

@Composable
private fun ProbeRow(
    icon: DrawableResource,
    tint: Color,
    name: String,
    detail: String,
    status: String,
    statusTint: Color,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Dimens.space12, vertical = Dimens.space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(icon, contentDescription = null, modifier = Modifier.size(Dimens.iconMd), tint = tint)
        Spacer(Modifier.width(Dimens.space8))
        Text(name, style = MaterialTheme.typography.body2, fontWeight = FontWeight.Medium,
            modifier = Modifier.width(Dimens.doctorNameWidth))
        Text(
            detail,
            fontFamily = LocalMonoFont.current,
            style = MaterialTheme.typography.caption,
            color = LocalExtendedColors.current.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(Dimens.space8))
        Text(status, style = MaterialTheme.typography.caption, fontWeight = FontWeight.Bold, color = statusTint)
    }
}

/** `<step>: <reason>` with the consequence the view model attached; Retry re-dispatches Apply. */
@Composable
internal fun ConnectionErrorLine(error: String, onRetry: (() -> Unit)?, onDismiss: () -> Unit) {
    val colors = LocalExtendedColors.current
    Row(
        Modifier.fillMaxWidth()
            .background(colors.errorContainer, RoundedCornerShape(Dimens.radiusSm))
            .padding(Dimens.space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(Icons.XCircle, contentDescription = null, modifier = Modifier.size(Dimens.iconSm),
            tint = colors.onErrorContainer)
        Spacer(Modifier.width(Dimens.space8))
        Text(error, style = MaterialTheme.typography.caption, color = colors.onErrorContainer,
            modifier = Modifier.weight(1f))
        if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(Res.string.retry)) }
        TextButton(onClick = onDismiss) { Text(stringResource(Res.string.connection_dismiss)) }
    }
}

/** The endpoint's accessible name; the copy itself stays `statusBarText`. */
@Composable
internal fun editEndpointLabel(url: String): String = stringResource(Res.string.connection_edit_endpoint, url)
