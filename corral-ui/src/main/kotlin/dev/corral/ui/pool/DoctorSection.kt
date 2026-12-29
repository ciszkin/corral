package dev.corral.ui.pool

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Divider
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import dev.corral.ui.components.SectionHeader
import dev.corral.ui.data.ClientLinkCopy
import dev.corral.ui.data.ClientLinkKey
import dev.corral.ui.data.ClientLinkLine
import dev.corral.ui.data.ClientLinkStatus
import dev.corral.ui.data.DoctorLayer
import dev.corral.ui.icons.AppIcon
import dev.corral.ui.icons.Icons
import dev.corral.ui.resources.Res
import dev.corral.ui.resources.client_link_daemon_host_guard
import dev.corral.ui.resources.client_link_daemon_reachable
import dev.corral.ui.resources.client_link_daemon_reachable_no_version
import dev.corral.ui.resources.client_link_daemon_screenshot_policy
import dev.corral.ui.resources.client_link_daemon_timeout
import dev.corral.ui.resources.client_link_daemon_unreachable
import dev.corral.ui.resources.client_link_group_daemon
import dev.corral.ui.resources.client_link_group_this_machine
import dev.corral.ui.resources.client_link_hint_host_guard
import dev.corral.ui.resources.client_link_hint_no_socket
import dev.corral.ui.resources.client_link_hint_record
import dev.corral.ui.resources.client_link_hint_socket_reach
import dev.corral.ui.resources.client_link_hint_unavailable
import dev.corral.ui.resources.client_link_hint_unreachable
import dev.corral.ui.resources.client_link_label_adb_version
import dev.corral.ui.resources.client_link_label_daemon
import dev.corral.ui.resources.client_link_label_hint
import dev.corral.ui.resources.client_link_label_link
import dev.corral.ui.resources.client_link_label_note
import dev.corral.ui.resources.client_link_label_record
import dev.corral.ui.resources.client_link_label_socket_reach
import dev.corral.ui.resources.client_link_label_socket_source
import dev.corral.ui.resources.client_link_label_version
import dev.corral.ui.resources.client_link_record_parsed
import dev.corral.ui.resources.client_link_record_unparsed
import dev.corral.ui.resources.client_link_recheck_running
import dev.corral.ui.resources.client_link_unavailable
import dev.corral.ui.resources.doctor_daemon_adb
import dev.corral.ui.resources.doctor_events
import dev.corral.ui.resources.doctor_layer_daemon
import dev.corral.ui.resources.doctor_layer_demo
import dev.corral.ui.resources.doctor_layer_rules
import dev.corral.ui.resources.doctor_layer_sdk_shim
import dev.corral.ui.resources.doctor_recheck
import dev.corral.ui.resources.doctor_skipped
import dev.corral.ui.resources.doctor_status_fail
import dev.corral.ui.resources.doctor_status_info
import dev.corral.ui.resources.doctor_status_ok
import dev.corral.ui.resources.doctor_status_skipped
import dev.corral.ui.resources.doctor_status_warn
import dev.corral.ui.resources.doctor_title
import dev.corral.ui.theme.Dimens
import dev.corral.ui.theme.LocalExtendedColors
import dev.corral.ui.theme.LocalMonoFont
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun DoctorSection(
    state: PoolState,
    seq: Long,
    onIntent: (PoolIntent) -> Unit,
    expanded: Boolean,
    onToggle: () -> Unit,
    stale: Boolean = false,
) {
    val colors = LocalExtendedColors.current
    Column(Modifier.fillMaxWidth()) {
        SectionHeader(Icons.Activity, stringResource(Res.string.doctor_title), expanded, onToggle) {
            // D5: the chip describes the SSE stream; a console that never opened one must not claim
            // a seq it never observed. A connected host still renders exactly as before.
            if (seq >= 0) {
                Text(stringResource(Res.string.doctor_events, seq), fontFamily = LocalMonoFont.current,
                    style = MaterialTheme.typography.caption, color = colors.onSurfaceVariant)
                Spacer(Modifier.width(Dimens.space8))
            }
            IconButton(
                onClick = { onIntent(PoolIntent.RefreshDoctor) },
                enabled = !state.clientLinkChecking,
            ) {
                AppIcon(
                    if (state.clientLinkChecking) Icons.Loader else Icons.RefreshCw,
                    contentDescription = stringResource(
                        if (state.clientLinkChecking) Res.string.client_link_recheck_running
                        else Res.string.doctor_recheck,
                    ),
                )
            }
        }
        if (!expanded) return
        Column(
            Modifier.fillMaxWidth()
                .background(colors.containerLow, RoundedCornerShape(Dimens.radiusMd))
                .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusMd))
                .clip(RoundedCornerShape(Dimens.radiusMd)),
        ) {
            val clientLink = state.clientLink
            if (clientLink != null && clientLink.lines.isNotEmpty()) {
                DoctorCaption(Icons.Monitor, stringResource(Res.string.client_link_group_this_machine))
                clientLink.lines.forEach { line ->
                    ClientLinkRow(line)
                    Divider(color = colors.outlineVariant)
                }
                DoctorCaption(Icons.Server, stringResource(Res.string.client_link_group_daemon))
            }
            // D4: the client-link facts were gathered locally just now; they are not part of the
            // stale daemon view, so only the daemon side dims with the rest of a disconnected window.
            Column(Modifier.alpha(if (stale) 0.6f else 1f)) {
                val doctor = state.doctor
                when {
                    doctor == null -> DoctorRow(
                        icon = Icons.MinusCircle,
                        tint = colors.muted,
                        name = stringResource(Res.string.doctor_title),
                        detail = stringResource(Res.string.doctor_skipped),
                        status = stringResource(Res.string.doctor_status_skipped),
                        statusTint = colors.muted,
                    )
                    else -> {
                        doctor.layers.forEachIndexed { index, layer ->
                            LayerRow(layer)
                            if (index != doctor.layers.lastIndex || doctor.adb.isNotBlank()) {
                                Divider(color = colors.outlineVariant)
                            }
                        }
                        if (doctor.adb.isNotBlank()) {
                            DoctorRow(
                                icon = Icons.Info,
                                tint = colors.tertiary,
                                name = stringResource(Res.string.doctor_daemon_adb),
                                detail = doctor.adb,
                                status = stringResource(Res.string.doctor_status_info),
                                statusTint = colors.tertiary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ClientLinkRow(line: ClientLinkLine) {
    val style = doctorStatusStyle(clientLinkStatusKey(line.status)) ?: return
    DoctorRow(
        icon = style.icon,
        tint = style.tint,
        name = stringResource(clientLinkLabelRes(line.key)),
        detail = clientLinkText(line),
        status = style.word,
        statusTint = style.tint,
    )
}

/** Verbatim shipped text unless the console authored the line, in which case the bundle wins. */
@Composable
private fun clientLinkText(line: ClientLinkLine): String {
    val copy = line.copy ?: return line.detail
    val resource = clientLinkCopyRes(copy)
    return if (copy == ClientLinkCopy.DAEMON_REACHABLE) {
        stringResource(resource, line.copyArg)
    } else {
        stringResource(resource)
    }
}

@Composable
private fun DoctorCaption(icon: DrawableResource, text: String) {
    val colors = LocalExtendedColors.current
    Row(
        Modifier.fillMaxWidth()
            .padding(start = Dimens.space16, end = Dimens.space16, top = Dimens.space10, bottom = Dimens.space2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(icon, contentDescription = null, modifier = Modifier.size(Dimens.iconXs), tint = colors.onSurfaceVariant)
        Spacer(Modifier.width(Dimens.space6))
        Text(
            text,
            style = MaterialTheme.typography.caption,
            fontWeight = FontWeight.Medium,
            color = colors.onSurfaceVariant,
        )
    }
}

/** One Doctor status→(icon, tint, word) vocabulary shared by client-link rows and daemon layers. */
internal enum class DoctorTone { POSITIVE, ERROR, MUTED, WARNING, INFO }

internal data class DoctorStatusMapping(
    val icon: DrawableResource,
    val word: StringResource,
    val tone: DoctorTone,
)

internal fun doctorStatusMapping(status: String): DoctorStatusMapping? = when (status) {
    "ok" -> DoctorStatusMapping(Icons.CheckCircle, Res.string.doctor_status_ok, DoctorTone.POSITIVE)
    "fail" -> DoctorStatusMapping(Icons.AlertTriangle, Res.string.doctor_status_fail, DoctorTone.ERROR)
    "skipped" -> DoctorStatusMapping(Icons.MinusCircle, Res.string.doctor_status_skipped, DoctorTone.MUTED)
    "warn" -> DoctorStatusMapping(Icons.AlertTriangle, Res.string.doctor_status_warn, DoctorTone.WARNING)
    "info" -> DoctorStatusMapping(Icons.Info, Res.string.doctor_status_info, DoctorTone.INFO)
    else -> null
}

internal fun clientLinkStatusKey(status: ClientLinkStatus): String = when (status) {
    ClientLinkStatus.OK -> "ok"
    ClientLinkStatus.FAIL -> "fail"
    ClientLinkStatus.SKIP -> "skipped"
    ClientLinkStatus.WARN -> "warn"
    ClientLinkStatus.INFO -> "info"
}

private data class DoctorStatusStyle(val icon: DrawableResource, val tint: Color, val word: String)

@Composable
private fun doctorStatusStyle(status: String): DoctorStatusStyle? {
    val mapping = doctorStatusMapping(status) ?: return null
    val colors = LocalExtendedColors.current
    val tint = when (mapping.tone) {
        DoctorTone.POSITIVE -> colors.positive
        DoctorTone.ERROR -> MaterialTheme.colors.error
        DoctorTone.MUTED -> colors.muted
        DoctorTone.WARNING -> colors.warning
        DoctorTone.INFO -> colors.tertiary
    }
    return DoctorStatusStyle(mapping.icon, tint, stringResource(mapping.word))
}

@Composable
private fun LayerRow(layer: DoctorLayer) {
    val colors = LocalExtendedColors.current
    val style = doctorStatusStyle(layer.status)
    val (icon, tint, word) = if (style != null) {
        Triple(style.icon, style.tint, style.word)
    } else {
        Triple(Icons.Info, colors.tertiary, layer.status.uppercase())
    }
    val name = when (layer.layer) {
        "demo" -> stringResource(Res.string.doctor_layer_demo)
        "daemon" -> stringResource(Res.string.doctor_layer_daemon)
        "sdk-shim" -> stringResource(Res.string.doctor_layer_sdk_shim)
        "rules" -> stringResource(Res.string.doctor_layer_rules)
        else -> layer.layer
    }
    DoctorRow(icon, tint, name, layer.detail, word, tint)
}

@Composable
private fun DoctorRow(
    icon: DrawableResource,
    tint: Color,
    name: String,
    detail: String,
    status: String,
    statusTint: Color,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Dimens.space16, vertical = Dimens.space10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(icon, contentDescription = null, modifier = Modifier.size(Dimens.iconLg), tint = tint)
        Spacer(Modifier.width(Dimens.space12))
        Text(name, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.body2,
            modifier = Modifier.width(Dimens.doctorNameWidth))
        Text(detail, fontFamily = LocalMonoFont.current, style = MaterialTheme.typography.caption,
            color = LocalExtendedColors.current.onSurfaceVariant, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(Dimens.space12))
        Text(status, style = MaterialTheme.typography.caption, fontWeight = FontWeight.Bold, color = statusTint)
    }
}

/** The bundle label for a client-link fact. */
internal fun clientLinkLabelRes(key: ClientLinkKey): StringResource = when (key) {
    ClientLinkKey.RECORD -> Res.string.client_link_label_record
    ClientLinkKey.SOCKET_SOURCE -> Res.string.client_link_label_socket_source
    ClientLinkKey.SOCKET_REACH -> Res.string.client_link_label_socket_reach
    ClientLinkKey.ADB_VERSION -> Res.string.client_link_label_adb_version
    ClientLinkKey.VERSION -> Res.string.client_link_label_version
    ClientLinkKey.DAEMON -> Res.string.client_link_label_daemon
    ClientLinkKey.LINK -> Res.string.client_link_label_link
    ClientLinkKey.HINT -> Res.string.client_link_label_hint
    ClientLinkKey.NOTE -> Res.string.client_link_label_note
}

/** The bundle text for a console-authored line. */
internal fun clientLinkCopyRes(copy: ClientLinkCopy): StringResource = when (copy) {
    ClientLinkCopy.RECORD_PARSED -> Res.string.client_link_record_parsed
    ClientLinkCopy.RECORD_UNPARSED -> Res.string.client_link_record_unparsed
    ClientLinkCopy.DAEMON_REACHABLE -> Res.string.client_link_daemon_reachable
    ClientLinkCopy.DAEMON_REACHABLE_NO_VERSION -> Res.string.client_link_daemon_reachable_no_version
    ClientLinkCopy.DAEMON_HOST_GUARD -> Res.string.client_link_daemon_host_guard
    ClientLinkCopy.DAEMON_SCREENSHOT_POLICY -> Res.string.client_link_daemon_screenshot_policy
    ClientLinkCopy.DAEMON_TIMEOUT -> Res.string.client_link_daemon_timeout
    ClientLinkCopy.DAEMON_UNREACHABLE -> Res.string.client_link_daemon_unreachable
    ClientLinkCopy.UNAVAILABLE -> Res.string.client_link_unavailable
    ClientLinkCopy.HINT_SOCKET_REACH -> Res.string.client_link_hint_socket_reach
    ClientLinkCopy.HINT_NO_SOCKET -> Res.string.client_link_hint_no_socket
    ClientLinkCopy.HINT_RECORD -> Res.string.client_link_hint_record
    ClientLinkCopy.HINT_HOST_GUARD -> Res.string.client_link_hint_host_guard
    ClientLinkCopy.HINT_UNREACHABLE -> Res.string.client_link_hint_unreachable
    ClientLinkCopy.HINT_UNAVAILABLE -> Res.string.client_link_hint_unavailable
}

/** The client-link view of the one shared Doctor status vocabulary. */
internal fun clientLinkStatusRes(status: ClientLinkStatus): StringResource =
    requireNotNull(doctorStatusMapping(clientLinkStatusKey(status))).word

internal fun clientLinkStatusIcon(status: ClientLinkStatus): DrawableResource =
    requireNotNull(doctorStatusMapping(clientLinkStatusKey(status))).icon
