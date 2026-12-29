package dev.corral.ui.config

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Switch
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import dev.corral.UpdateInfo
import dev.corral.UpdateReason
import dev.corral.UpdateState
import dev.corral.ui.UiVersionSource
import dev.corral.ui.app.AppIntent
import dev.corral.ui.app.AppState
import dev.corral.ui.app.Role
import dev.corral.ui.app.ConnectionApplyToggle
import dev.corral.ui.app.ConnectionEnvBanner
import dev.corral.ui.app.ConnectionErrorLine
import dev.corral.ui.app.ConnectionPreviewBlock
import dev.corral.ui.app.ConnectionProbeRows
import dev.corral.ui.components.CorralPill
import dev.corral.ui.components.SectionHeader
import dev.corral.ui.data.ConfigResponse
import dev.corral.ui.data.ConfigSetting
import dev.corral.ui.data.Prefs
import dev.corral.ui.data.connectionLinesPreview
import dev.corral.ui.icons.AppIcon
import dev.corral.ui.icons.Icons
import dev.corral.ui.resources.Res
import dev.corral.ui.resources.config_loading
import dev.corral.ui.resources.connection_socket
import dev.corral.ui.resources.connection_socket_desc
import dev.corral.ui.resources.connection_test
import dev.corral.ui.resources.demo_update_disabled
import dev.corral.ui.resources.field_browse
import dev.corral.ui.resources.rail_settings
import dev.corral.ui.resources.rules_discard
import dev.corral.ui.resources.rules_dirty
import dev.corral.ui.resources.rules_save
import dev.corral.ui.resources.settings_adb_desc
import dev.corral.ui.resources.settings_client
import dev.corral.ui.resources.settings_daemon
import dev.corral.ui.resources.settings_db_desc
import dev.corral.ui.resources.settings_default
import dev.corral.ui.resources.settings_default_empty
import dev.corral.ui.resources.settings_emulator_desc
import dev.corral.ui.resources.settings_gradle_tasks_desc
import dev.corral.ui.resources.settings_launcher_auto
import dev.corral.ui.resources.settings_launcher_desc
import dev.corral.ui.resources.settings_launcher_direct
import dev.corral.ui.resources.settings_launcher_systemd
import dev.corral.ui.resources.settings_load_error
import dev.corral.ui.resources.settings_observers_desc
import dev.corral.ui.resources.settings_owner_desc
import dev.corral.ui.resources.settings_paths
import dev.corral.ui.resources.settings_port_desc
import dev.corral.ui.resources.settings_readonly_monitor
import dev.corral.ui.resources.settings_reset_defaults
import dev.corral.ui.resources.settings_restart_hint
import dev.corral.ui.resources.settings_saved
import dev.corral.ui.resources.settings_screenshots_desc
import dev.corral.ui.resources.settings_screenshots_open
import dev.corral.ui.resources.settings_screenshots_strict
import dev.corral.ui.resources.settings_scrcpy_desc
import dev.corral.ui.resources.settings_switch_off
import dev.corral.ui.resources.settings_switch_on
import dev.corral.ui.resources.settings_theme
import dev.corral.ui.resources.settings_theme_desc
import dev.corral.ui.resources.settings_update_check_desc
import dev.corral.ui.resources.settings_url
import dev.corral.ui.resources.settings_url_desc
import dev.corral.ui.resources.settings_version
import dev.corral.ui.resources.settings_version_unknown
import dev.corral.ui.resources.theme_dark
import dev.corral.ui.resources.theme_light
import dev.corral.ui.resources.theme_system
import dev.corral.ui.resources.update_check_failed
import dev.corral.ui.resources.update_check_now
import dev.corral.ui.resources.update_current
import dev.corral.ui.resources.update_install
import dev.corral.ui.resources.update_install_failed
import dev.corral.ui.resources.update_installed
import dev.corral.ui.resources.update_installing
import dev.corral.ui.resources.update_latest
import dev.corral.ui.resources.update_release_notes
import dev.corral.ui.resources.update_section
import dev.corral.ui.resources.update_source
import dev.corral.ui.resources.update_source_desc
import dev.corral.ui.resources.update_state_available
import dev.corral.ui.resources.update_state_cause_unknown
import dev.corral.ui.resources.update_state_current
import dev.corral.ui.resources.update_state_disabled
import dev.corral.ui.resources.update_state_http
import dev.corral.ui.resources.update_state_not_checked
import dev.corral.ui.resources.update_state_unknown
import dev.corral.ui.resources.update_state_unparseable
import dev.corral.ui.resources.update_state_unreachable
import dev.corral.ui.theme.Dimens
import dev.corral.ui.theme.LocalExtendedColors
import dev.corral.ui.theme.LocalMonoFont
import dev.corral.ui.theme.ThemeMode
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The version row's value: the honest version, or an explicit placeholder when the jar reported none. */
internal fun versionText(version: String, unknown: String): String = version.ifBlank { unknown }

/**
 * Null when there is nothing to explain; otherwise a short sentence naming both versions. A console
 * left running across a CLI apply is old while the jar on disk is new. A MONITOR cannot fix a daemon
 * on another machine by restarting its own console, so its sentence says where the update lands
 * instead of prescribing a local restart.
 */
internal fun versionMismatchHint(consoleVersion: String, daemonVersion: String, role: Role): String? {
    val console = consoleVersion.trim()
    val daemon = daemonVersion.trim()
    if (console.isBlank() || daemon.isBlank()) return null
    if (console == DEV_VERSION || daemon == DEV_VERSION) return null
    if (console == daemon) return null
    return when (role) {
        Role.HOST -> "console v$console differs from daemon v$daemon — restart the console to load the installed version"
        Role.MONITOR -> "console v$console differs from daemon v$daemon — the daemon runs on another machine; " +
            "its update is applied there, not by restarting this console"
    }
}

/** The update-source row's value: the daemon's repo, or a placeholder for a daemon that predates it. */
internal fun updateRepoText(loaded: ConfigResponse, unknown: String): String =
    loaded.updateRepo.ifBlank { unknown }

/**
 * Whether the update row may offer its two controls at all. A demo never can: it has no feed to read
 * and nothing to install (I5), so the row explains itself instead of showing a button that must
 * refuse. A real daemon keeps both controls, disabled while an action runs.
 */
internal fun updateControlsAvailable(demo: Boolean): Boolean = !demo

/**
 * Whether the update check is on for a stored `CORRAL_UPDATE_CHECK` [value]. The daemon's flag is
 * on by default and only an explicit `off` disables it — `UpdateCheck` reads `!= "off"` — so unset,
 * blank and any value its config layer rejects all read as ON here, exactly what the daemon runs.
 */
internal fun updateCheckEnabled(value: String): Boolean = value.trim().lowercase() != "off"

/** What a flipped switch stores: the config API accepts only the literal `on` or `off`. */
internal fun updateCheckValue(enabled: Boolean): String = if (enabled) "on" else "off"

/**
 * The update row's pill tone. [POSITIVE] is an up-to-date console (green); [PATCH], [MINOR] and
 * [MAJOR] say how far behind an available release the installed build is (yellow, orange, red);
 * [PLAIN] leaves the row's own sentence uncoloured, which is what DISABLED, every UNKNOWN cause and
 * demo mode need — none of them is staleness.
 */
internal enum class UpdateTone { POSITIVE, PATCH, MINOR, MAJOR, PLAIN }

private data class Semver(val major: Int, val minor: Int, val patch: Int)

/**
 * `v0.10.0-rc1+build` -> (0, 10, 0). The core must be exactly three numeric segments: a short
 * (`1.2`), long (`1.2.3.4`) or non-numeric (`nightly`) tag is not comparable (null), so the row
 * falls back to its plain tone rather than guessing or throwing.
 */
private fun parseSemver(raw: String): Semver? {
    val core = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+').substringBefore('-')
    val parts = core.split('.')
    if (parts.size != 3) return null
    val major = parts[0].toIntOrNull() ?: return null
    val minor = parts[1].toIntOrNull() ?: return null
    val patch = parts[2].toIntOrNull() ?: return null
    return Semver(major, minor, patch)
}

/**
 * How far [current] trails [latest], by SemVer precedence over the numeric major/minor/patch triple
 * — never string order, so "0.9.0" behind "0.10.0" is a minor gap. A patch-only gap is the mildest
 * tone. [UpdateTone.PLAIN] when either tag is not a comparable version, or when the installed build
 * is level with or ahead of the feed: there is no staleness to claim.
 */
internal fun stalenessTone(current: String, latest: String?): UpdateTone {
    val installed = parseSemver(current) ?: return UpdateTone.PLAIN
    val published = parseSemver(latest.orEmpty()) ?: return UpdateTone.PLAIN
    return when {
        published.major != installed.major ->
            if (published.major > installed.major) UpdateTone.MAJOR else UpdateTone.PLAIN
        published.minor != installed.minor ->
            if (published.minor > installed.minor) UpdateTone.MINOR else UpdateTone.PLAIN
        published.patch > installed.patch -> UpdateTone.PATCH
        else -> UpdateTone.PLAIN
    }
}

/** The tone the row shows for [info]; a demo never colours it, it says why instead (I5). */
internal fun updateTone(info: UpdateInfo?, demo: Boolean): UpdateTone = when {
    demo -> UpdateTone.PLAIN
    info?.state == UpdateState.CURRENT -> UpdateTone.POSITIVE
    info?.state == UpdateState.UPDATE_AVAILABLE -> stalenessTone(info.currentVersion, info.latestVersion)
    else -> UpdateTone.PLAIN
}

@Composable
fun SettingsSection(
    state: ConfigState,
    app: AppState,
    onConfigIntent: (ConfigIntent) -> Unit,
    onAppIntent: (AppIntent) -> Unit,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    var url by remember(app.url) { mutableStateOf(app.url) }
    var owner by remember(app.prefs.owner) { mutableStateOf(app.prefs.owner) }
    var socket by remember(app.adbSocket) { mutableStateOf(app.adbSocket) }
    var scrcpy by remember(app.prefs.scrcpyPath) { mutableStateOf(app.prefs.scrcpyPath) }
    val clientDirty = url != app.url || owner != app.prefs.owner || socket != app.adbSocket ||
        scrcpy != app.prefs.scrcpyPath || app.applyToGates
    val dirty = clientDirty || state.dirty
    // One validation state for every editable draft: client fields plus loaded daemon settings.
    val inputs = remember(url, owner, socket, scrcpy, state.settings, state.loaded) {
        ConsoleInputState(buildMap {
            put(ConsoleInputRules.CLIENT_URL, url)
            put(ConsoleInputRules.CLIENT_OWNER, owner)
            put(ConsoleInputRules.CLIENT_SOCKET, socket)
            put(ConsoleInputRules.SCRCPY, scrcpy)
            state.loaded?.settings?.forEach { put(it.key, state.settings[it.key] ?: it.value) }
            state.settings.forEach { (key, value) -> put(key, value) }
        })
    }

    Column(Modifier.fillMaxWidth()) {
        SectionHeader(Icons.Settings, stringResource(Res.string.rail_settings), expanded, onToggle)
        if (expanded) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val canSaveConfig = state.capabilities.canSaveConfig
                val stacked = maxWidth < Dimens.layoutBreakpoint
                if (stacked) {
                    Column(verticalArrangement = Arrangement.spacedBy(Dimens.space16)) {
                        ClientGroup(url, owner, socket, scrcpy, app, canSaveConfig, inputs, onAppIntent,
                            { url = it }, { owner = it }, { socket = it }, { scrcpy = it })
                        DaemonGroup(state, app.daemonVersion, canSaveConfig, inputs, onConfigIntent)
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space16)) {
                        ClientGroup(url, owner, socket, scrcpy, app, canSaveConfig, inputs, onAppIntent,
                            { url = it }, { owner = it }, { socket = it }, { scrcpy = it },
                            Modifier.weight(1f))
                        DaemonGroup(state, app.daemonVersion, canSaveConfig, inputs, onConfigIntent, Modifier.weight(1f))
                    }
                }
            }
            // Machine whitelist management is a rule-console surface: a MONITOR never sees it.
            if (state.capabilities.canManageMachines) {
                Spacer(Modifier.size(Dimens.space12))
                MachinesSection(state, onConfigIntent, expanded, onToggle)
            }
            Spacer(Modifier.size(Dimens.space12))
            UpdateGroup(state, app.demo, onConfigIntent)
            Spacer(Modifier.size(Dimens.space12))
        }
        // The footer is the only daemon-mutating surface here; a MONITOR loses it entirely, and
        // the ViewModel refuses the same intents if one is invoked anyway.
        if (state.capabilities.canSaveConfig) {
            SettingsFooter(
                dirty = dirty,
                saving = state.saving,
                fieldsValid = inputs.valid,
                onDiscard = {
                    url = app.url
                    owner = app.prefs.owner
                    socket = app.adbSocket
                    scrcpy = app.prefs.scrcpyPath
                    onAppIntent(AppIntent.SetApplyToGates(false))
                    onConfigIntent(ConfigIntent.Discard)
                },
                onReset = {
                    val defaults = Prefs()
                    url = defaults.url
                    owner = defaults.owner
                    socket = defaults.adbSocket
                    scrcpy = defaults.scrcpyPath
                    onAppIntent(AppIntent.SetTheme(ThemeMode.SYSTEM))
                    onAppIntent(AppIntent.SetApplyToGates(false))
                    onConfigIntent(ConfigIntent.ResetToDefaults)
                },
                onSave = {
                    if (url != app.url || owner != app.prefs.owner || socket != app.adbSocket || app.applyToGates) {
                        onAppIntent(AppIntent.Connect(url, owner, socket, app.applyToGates))
                    }
                    if (scrcpy != app.prefs.scrcpyPath) onAppIntent(AppIntent.SetScrcpy(scrcpy))
                    onConfigIntent(ConfigIntent.Save)
                },
            )
        }
    }
}

@Composable
private fun ClientGroup(
    url: String,
    owner: String,
    socket: String,
    scrcpy: String,
    app: AppState,
    canSaveConfig: Boolean,
    validation: ConsoleInputState,
    onAppIntent: (AppIntent) -> Unit,
    onUrl: (String) -> Unit,
    onOwner: (String) -> Unit,
    onSocket: (String) -> Unit,
    onScrcpy: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionGroup(stringResource(Res.string.settings_client), Icons.Monitor, modifier) {
        if (!canSaveConfig) ReadOnlyNotice()
        FieldBlock(stringResource(Res.string.settings_version)) {
            Text(versionText(UiVersionSource.version, stringResource(Res.string.settings_version_unknown)),
                fontFamily = LocalMonoFont.current, style = MaterialTheme.typography.body2)
            // The role decides the sentence: a MONITOR must not be told to restart its own console
            // to pick up an update that belongs to the daemon's machine.
            versionMismatchHint(UiVersionSource.version, app.daemonVersion, app.role)?.let { hint ->
                Text(
                    hint,
                    style = MaterialTheme.typography.caption,
                    color = LocalExtendedColors.current.onSurfaceVariant,
                )
            }
        }
        SettingField(url, stringResource(Res.string.settings_url),
            desc = stringResource(Res.string.settings_url_desc),
            default = stringResource(Res.string.settings_default, Prefs().url),
            enabled = canSaveConfig, onChange = onUrl)
        SettingField(socket, stringResource(Res.string.connection_socket),
            desc = stringResource(Res.string.connection_socket_desc),
            enabled = canSaveConfig, onChange = onSocket)
        SettingField(owner, "CORRAL_OWNER",
            desc = stringResource(Res.string.settings_owner_desc),
            default = stringResource(Res.string.settings_default, Prefs().owner),
            enabled = canSaveConfig, onChange = onOwner)
        SettingField(scrcpy, "CORRAL_SCRCPY",
            desc = stringResource(Res.string.settings_scrcpy_desc),
            default = stringResource(Res.string.settings_default, stringResource(Res.string.settings_default_empty)),
            error = validation.error(ConsoleInputRules.SCRCPY),
            enabled = canSaveConfig, onChange = onScrcpy,
            pickMode = ConsoleInputRules.pickMode(ConsoleInputRules.SCRCPY))
        ConnectionEnvBanner(app.envShadow)
        ConnectionPreviewBlock(app, connectionPreviewText(url, socket))
        // The record consent is a write path of its own (row 103); the same role gate that hides
        // the footer hides it here. A MONITOR keeps the preview and its probe row, never the write.
        if (canSaveConfig) {
            ConnectionApplyToggle(app.applyToGates) { onAppIntent(AppIntent.SetApplyToGates(it)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onAppIntent(AppIntent.TestConnection(url, socket)) }) {
                AppIcon(Icons.Activity, contentDescription = null, modifier = Modifier.size(Dimens.iconMd))
                Spacer(Modifier.width(Dimens.space8))
                Text(stringResource(Res.string.connection_test))
            }
        }
        ConnectionProbeRows(app.probe)
        if (canSaveConfig) app.applyError?.let { error ->
            ConnectionErrorLine(
                error = error,
                onRetry = { onAppIntent(AppIntent.Connect(url, owner, socket, app.applyToGates)) },
                onDismiss = { onAppIntent(AppIntent.DismissConnectionError) },
            )
        }
        FieldBlock(stringResource(Res.string.settings_theme), stringResource(Res.string.settings_theme_desc)) {
            Segmented(
                options = listOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK),
                selected = app.prefs.themeMode,
                onSelect = { mode -> onAppIntent(AppIntent.SetTheme(mode)) },
                icon = { mode ->
                    when (mode) {
                        ThemeMode.SYSTEM -> Icons.Monitor
                        ThemeMode.LIGHT -> Icons.Sun
                        ThemeMode.DARK -> Icons.Moon
                    }
                },
            ) { mode ->
                when (mode) {
                    ThemeMode.SYSTEM -> stringResource(Res.string.theme_system)
                    ThemeMode.LIGHT -> stringResource(Res.string.theme_light)
                    ThemeMode.DARK -> stringResource(Res.string.theme_dark)
                }
            }
        }
    }
}

@Composable
private fun DaemonGroup(
    state: ConfigState,
    daemonVersion: String,
    canSaveConfig: Boolean,
    validation: ConsoleInputState,
    onConfigIntent: (ConfigIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalExtendedColors.current
    val loaded = state.loaded
    SectionGroup(stringResource(Res.string.settings_daemon), Icons.Server, modifier) {
        if (!canSaveConfig) ReadOnlyNotice()
        FieldBlock(stringResource(Res.string.settings_version)) {
            Text(versionText(daemonVersion, stringResource(Res.string.settings_version_unknown)),
                fontFamily = LocalMonoFont.current, style = MaterialTheme.typography.body2)
        }
        if (loaded == null) {
            val message = if (state.loadFailed) Res.string.settings_load_error else Res.string.config_loading
            Text(stringResource(message), style = MaterialTheme.typography.body2,
                color = colors.onSurfaceVariant)
            return@SectionGroup
        }
        if (state.restartRequired) {
            Row(
                Modifier.clip(RoundedCornerShape(Dimens.radiusSm)).background(colors.warningContainer).padding(Dimens.space8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIcon(Icons.Power, contentDescription = null, modifier = Modifier.size(Dimens.iconXs),
                    tint = colors.onWarningContainer)
                Spacer(Modifier.width(Dimens.space6))
                Text(stringResource(Res.string.settings_restart_hint), style = MaterialTheme.typography.caption,
                    color = colors.onWarningContainer)
            }
        }
        val settings = loaded.settings
        ConfigWarnings(state.warnings.filter { !it.isRulesMessage() })
        ConfigErrors(state.errors.filter { error ->
            !error.isRulesMessage() && settings.none { error.contains(it.key) }
        })
        settings.forEach { setting ->
            val current = state.settings[setting.key] ?: setting.value
            val serverError = state.errors.firstOrNull { it.contains(setting.key) && !it.isRulesMessage() }
            SettingRow(setting, current, validation.error(setting.key) ?: serverError,
                canSaveConfig, onConfigIntent)
        }
        FieldBlock(
            stringResource(Res.string.update_source),
            stringResource(Res.string.update_source_desc),
        ) {
            Text(
                updateRepoText(loaded, stringResource(Res.string.settings_version_unknown)),
                fontFamily = LocalMonoFont.current, style = MaterialTheme.typography.body2,
            )
        }
    }
}

@Composable
private fun UpdateGroup(
    state: ConfigState,
    demo: Boolean,
    onConfigIntent: (ConfigIntent) -> Unit,
) {
    val colors = LocalExtendedColors.current
    val info = state.update
    val available = info?.state == UpdateState.UPDATE_AVAILABLE
    SectionGroup(stringResource(Res.string.update_section), Icons.RefreshCw) {
        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space16)) {
            FieldBlock(stringResource(Res.string.update_current)) {
                Text(
                    versionText(info?.currentVersion.orEmpty(), stringResource(Res.string.settings_version_unknown)),
                    fontFamily = LocalMonoFont.current, style = MaterialTheme.typography.body2,
                )
            }
            FieldBlock(stringResource(Res.string.update_latest)) {
                Text(
                    info?.latestVersion?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotBlank() }
                        ?.let { "v$it" } ?: stringResource(Res.string.settings_version_unknown),
                    fontFamily = LocalMonoFont.current, style = MaterialTheme.typography.body2,
                )
            }
        }
        val tone = updateTone(info, demo)
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (tone == UpdateTone.PLAIN) {
                Text(
                    if (demo) stringResource(Res.string.demo_update_disabled) else updateStateText(info),
                    style = MaterialTheme.typography.body2,
                    color = colors.onSurfaceVariant,
                )
            } else {
                UpdateStatePill(tone)
            }
            // The daemon's own release page (row 101): its `html_url` for an available update, verbatim.
            // Absent — not fabricated from the version — for every other state, and in a demo.
            val releaseUrl = releaseNotesUrl(info, demo)
            if (releaseUrl != null) {
                Spacer(Modifier.width(Dimens.space4))
                val opener = remember { ReleaseNotesOpener() }
                TextButton(onClick = { opener.open(releaseUrl) }, enabled = opener.available()) {
                    AppIcon(Icons.FileText, contentDescription = null, modifier = Modifier.size(Dimens.iconMd))
                    Spacer(Modifier.width(Dimens.space8))
                    Text(stringResource(Res.string.update_release_notes), maxLines = 1, softWrap = false,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (updateControlsAvailable(demo)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.space8)) {
                val idle = !state.updateChecking && !state.installing
                TextButton(onClick = { onConfigIntent(ConfigIntent.CheckUpdate) }, enabled = idle) {
                    Text(stringResource(Res.string.update_check_now))
                }
                // Install changes the daemon's machine, so it is absent for a MONITOR; Check now
                // stays because reading the feed mutates nothing. The confirm dialog is unreachable
                // with the trigger gone, and the ViewModel refuses ConfirmInstall as well.
                if (state.capabilities.canInstallUpdate) {
                    // The one destructive action here: error colours, never wired into ordinary Save.
                    Button(
                        onClick = { onConfigIntent(ConfigIntent.AskInstall) },
                        enabled = available && idle,
                        colors = ButtonDefaults.buttonColors(
                            backgroundColor = MaterialTheme.colors.error,
                            contentColor = MaterialTheme.colors.onError,
                        ),
                    ) { Text(stringResource(Res.string.update_install)) }
                }
            }
        }
        when {
            state.installing -> Text(
                stringResource(Res.string.update_installing),
                style = MaterialTheme.typography.caption, color = colors.onSurfaceVariant,
            )
            state.installed -> Text(
                stringResource(Res.string.update_installed),
                style = MaterialTheme.typography.caption, color = colors.positive,
            )
            state.installError != null -> Text(
                stringResource(Res.string.update_install_failed, state.installError),
                style = MaterialTheme.typography.caption, color = MaterialTheme.colors.error,
            )
            state.updateCheckFailed -> Text(
                stringResource(Res.string.update_check_failed),
                style = MaterialTheme.typography.caption, color = MaterialTheme.colors.error,
            )
        }
    }
}

/**
 * The row's state as a pill instead of a sentence: green when the console is current, then yellow,
 * orange and red as the available release is a patch, minor or major jump away. The wording is the
 * existing one — only the tone is new — so the versions above and the "available" claim stay
 * truthful. Tokens come from [LocalExtendedColors]; the orange middle step is the brand primary,
 * the one orange container/content pair the theme already defines.
 */
@Composable
private fun UpdateStatePill(tone: UpdateTone) {
    val colors = LocalExtendedColors.current
    when (tone) {
        UpdateTone.POSITIVE -> CorralPill(
            stringResource(Res.string.update_state_current),
            colors.positiveContainer, colors.onPositiveContainer, icon = Icons.CheckCircle,
        )
        UpdateTone.PATCH -> CorralPill(
            stringResource(Res.string.update_state_available),
            colors.warningContainer, colors.onWarningContainer, icon = Icons.Clock,
        )
        UpdateTone.MINOR -> CorralPill(
            stringResource(Res.string.update_state_available),
            MaterialTheme.colors.primary, MaterialTheme.colors.onPrimary, icon = Icons.AlertTriangle,
        )
        UpdateTone.MAJOR -> CorralPill(
            stringResource(Res.string.update_state_available),
            colors.errorContainer, colors.onErrorContainer, icon = Icons.AlertTriangle,
        )
        UpdateTone.PLAIN -> Unit
    }
}

@Composable
private fun updateStateText(info: UpdateInfo?): String = when (info?.state) {
    null -> stringResource(Res.string.update_state_unknown)
    UpdateState.CURRENT -> stringResource(Res.string.update_state_current)
    UpdateState.UPDATE_AVAILABLE -> stringResource(Res.string.update_state_available)
    UpdateState.DISABLED -> stringResource(Res.string.update_state_disabled)
    UpdateState.UNKNOWN -> when (info.reason) {
        UpdateReason.NOT_CHECKED -> stringResource(Res.string.update_state_not_checked)
        UpdateReason.UNREACHABLE -> stringResource(Res.string.update_state_unreachable)
        UpdateReason.HTTP_ERROR -> stringResource(Res.string.update_state_http, info.httpStatus ?: 0)
        UpdateReason.UNPARSEABLE -> stringResource(Res.string.update_state_unparseable)
        null -> stringResource(Res.string.update_state_cause_unknown)
    }
}

@Composable
private fun ReadOnlyNotice() {
    Text(
        stringResource(Res.string.settings_readonly_monitor),
        style = MaterialTheme.typography.caption,
        color = LocalExtendedColors.current.onSurfaceVariant,
    )
}

@Composable
private fun SettingRow(
    setting: ConfigSetting,
    value: String,
    error: String?,
    enabled: Boolean,
    onConfigIntent: (ConfigIntent) -> Unit,
) {
    val default = setting.default.ifBlank { stringResource(Res.string.settings_default_empty) }
    val desc = descriptionOf(setting.key)?.let { stringResource(it) } ?: ""
    when (setting.key) {
        "CORRAL_UPDATE_CHECK" -> FieldBlock(
            setting.key, desc, stringResource(Res.string.settings_default, default), error,
        ) {
            UpdateCheckSwitch(setting.key, updateCheckEnabled(value), enabled) { on ->
                onConfigIntent(ConfigIntent.EditSetting(setting.key, updateCheckValue(on)))
            }
        }
        "CORRAL_SCREENSHOTS" -> FieldBlock(
            setting.key, desc, stringResource(Res.string.settings_default, default), error,
        ) {
            Segmented(
                options = listOf("strict", "open"),
                selected = value,
                interactive = enabled,
                onSelect = { choice -> onConfigIntent(ConfigIntent.EditSetting(setting.key, choice)) },
            ) { choice ->
                stringResource(
                    if (choice == "strict") Res.string.settings_screenshots_strict
                    else Res.string.settings_screenshots_open,
                )
            }
        }
        "CORRAL_EMULATOR_LAUNCHER" -> FieldBlock(
            setting.key, desc, stringResource(Res.string.settings_default, default), error,
        ) {
            Segmented(
                options = listOf("", "systemd", "direct"),
                selected = value.trim().lowercase(),
                interactive = enabled,
                onSelect = { choice -> onConfigIntent(ConfigIntent.EditSetting(setting.key, choice)) },
            ) { choice ->
                stringResource(
                    when (choice) {
                        "" -> Res.string.settings_launcher_auto
                        "systemd" -> Res.string.settings_launcher_systemd
                        else -> Res.string.settings_launcher_direct
                    },
                )
            }
        }
        "CORRAL_REMOTE_ENABLE" -> FieldBlock(
            setting.key, desc, stringResource(Res.string.settings_default, default), error,
        ) {
            Segmented(
                options = listOf("off", "on"),
                selected = value.trim().lowercase(),
                interactive = enabled,
                onSelect = { choice -> onConfigIntent(ConfigIntent.EditSetting(setting.key, choice)) },
            ) { choice ->
                stringResource(
                    if (choice == "on") Res.string.settings_switch_on else Res.string.settings_switch_off,
                )
            }
        }
        "CORRAL_PORT" -> FieldBlock(
            setting.key, desc, stringResource(Res.string.settings_default, default), error,
        ) {
            PortField(value, isError = error != null, enabled = enabled) {
                onConfigIntent(ConfigIntent.EditSetting(setting.key, it))
            }
        }
        else -> SettingField(value, setting.key, desc = desc,
            default = stringResource(Res.string.settings_default, default), error = error,
            enabled = enabled, pickMode = ConsoleInputRules.pickMode(setting.key)) {
            onConfigIntent(ConfigIntent.EditSetting(setting.key, it))
        }
    }
}

/**
 * The update check as a binary switch, not free text: the config API admits only `on`/`off`, and
 * every other spelling it might have held only means "on" anyway. The switch writes the literal on
 * a flip; the label next to it states the current value in words, and the control carries the key
 * as its accessible name.
 *
 * [enabled] is the role gate. A MONITOR keeps the readable On/Off word — the state is not a secret —
 * but the switch itself is absent, not disabled: disabled is the stale/disconnected vocabulary and
 * must not be reused for a permanent role. The section's [ReadOnlyNotice] states why, and the
 * ViewModel refuses [ConfigIntent.EditSetting] for the same role.
 */
@Composable
private fun UpdateCheckSwitch(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val colors = LocalExtendedColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (enabled) {
            Switch(
                checked = checked,
                onCheckedChange = onChange,
                modifier = Modifier.semantics { contentDescription = label },
            )
            Spacer(Modifier.width(Dimens.space8))
        }
        Text(
            stringResource(if (checked) Res.string.settings_switch_on else Res.string.settings_switch_off),
            style = MaterialTheme.typography.body2,
            color = if (checked) MaterialTheme.colors.onSurface else colors.onSurfaceVariant,
        )
    }
}

/**
 * [enabled] is the role gate: a MONITOR keeps the value legible and copyable (full-contrast text,
 * no disabled alpha) but cannot change it. Disabled stays the stale/disconnected vocabulary.
 */
@Composable
private fun SettingField(
    value: String,
    label: String,
    desc: String,
    default: String? = null,
    error: String? = null,
    enabled: Boolean = true,
    pickMode: PathPickMode? = null,
    onChange: (String) -> Unit,
) {
    val pickPath = rememberPathPicker()
    val browse: (@Composable () -> Unit)? = if (pickMode != null && enabled) {
        {
            TextButton(onClick = { pickPath(pickMode, label, value, onChange) }) {
                Text(stringResource(Res.string.field_browse))
            }
        }
    } else null
    FieldBlock(label, desc, default, error) {
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            readOnly = !enabled,
            isError = error != null,
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = browse,
        )
    }
}

@Composable
private fun PortField(value: String, isError: Boolean, enabled: Boolean, onChange: (String) -> Unit) {
    val step: (@Composable () -> Unit)? = if (enabled) {
        {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { onChange(ConsoleInputRules.stepPort(value, -1)) }) {
                    AppIcon(Icons.MinusCircle, contentDescription = "decrease", modifier = Modifier.size(Dimens.iconMd))
                }
                IconButton(onClick = { onChange(ConsoleInputRules.stepPort(value, 1)) }) {
                    AppIcon(Icons.Plus, contentDescription = "increase", modifier = Modifier.size(Dimens.iconMd))
                }
            }
        }
    } else null
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        readOnly = !enabled,
        isError = isError,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
        trailingIcon = step,
    )
}

@Composable
private fun FieldBlock(
    label: String,
    desc: String? = null,
    default: String? = null,
    error: String? = null,
    content: @Composable () -> Unit,
) {
    val colors = LocalExtendedColors.current
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.space4)) {
        Text(label, style = MaterialTheme.typography.caption.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurfaceVariant)
        content()
        if (error != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(Icons.XCircle, contentDescription = null, modifier = Modifier.size(Dimens.iconXs),
                    tint = MaterialTheme.colors.error)
                Spacer(Modifier.width(Dimens.space6))
                Text(error, style = MaterialTheme.typography.caption, color = MaterialTheme.colors.error)
            }
        }
        if (!desc.isNullOrEmpty() || default != null) {
            Text(
                buildString {
                    append(desc.orEmpty())
                    if (default != null) {
                        append(' ')
                        append(default)
                    }
                },
                style = MaterialTheme.typography.caption,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun <T> Segmented(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    interactive: Boolean = true,
    icon: (T) -> DrawableResource? = { null },
    label: @Composable (T) -> String,
) {
    val colors = LocalExtendedColors.current
    Row(
        Modifier.clip(RoundedCornerShape(Dimens.radiusPill))
            .background(colors.containerLow)
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusPill))
            .padding(Dimens.space2),
    ) {
        options.forEach { option ->
            val on = option == selected
            Row(
                Modifier.clip(RoundedCornerShape(Dimens.radiusPill))
                    .background(if (on) colors.secondaryContainer else Color.Transparent)
                    .clickable(enabled = interactive) { onSelect(option) }
                    .padding(horizontal = Dimens.space16, vertical = Dimens.space8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                icon(option)?.let { glyph ->
                    AppIcon(glyph, contentDescription = null, modifier = Modifier.size(Dimens.iconSm),
                        tint = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant)
                    Spacer(Modifier.width(Dimens.space8))
                }
                Text(label(option), style = MaterialTheme.typography.body2,
                    color = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SectionGroup(title: String, icon: DrawableResource, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val colors = LocalExtendedColors.current
    Column(
        modifier.fillMaxWidth()
            .background(colors.containerLow, RoundedCornerShape(Dimens.radiusSm))
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusSm))
            .padding(Dimens.space16),
        verticalArrangement = Arrangement.spacedBy(Dimens.space16),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(icon, contentDescription = null, modifier = Modifier.size(Dimens.iconMd), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(Dimens.space8))
            Text(title, style = MaterialTheme.typography.subtitle1)
        }
        content()
    }
}

@Composable
private fun SettingsFooter(
    dirty: Boolean,
    saving: Boolean,
    fieldsValid: Boolean,
    onDiscard: () -> Unit,
    onReset: () -> Unit,
    onSave: () -> Unit,
) {
    val colors = LocalExtendedColors.current
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colors.surface, RoundedCornerShape(Dimens.radiusSm))
            .border(Dimens.border, colors.outlineVariant, RoundedCornerShape(Dimens.radiusSm))
            .padding(horizontal = Dimens.space16, vertical = Dimens.space10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.settings_paths), style = MaterialTheme.typography.caption,
                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            Spacer(Modifier.width(Dimens.space8))
            if (dirty) {
                CorralPill(stringResource(Res.string.rules_dirty), colors.warningContainer,
                    colors.onWarningContainer, icon = Icons.Clock)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(Icons.CheckCircle, contentDescription = null, modifier = Modifier.size(Dimens.iconSm),
                        tint = colors.positive)
                    Spacer(Modifier.width(Dimens.space6))
                    Text(stringResource(Res.string.settings_saved), style = MaterialTheme.typography.caption,
                        color = colors.positive)
                }
            }
        }
        Spacer(Modifier.width(Dimens.space12))
        TextButton(onClick = onDiscard) {
            AppIcon(Icons.X, contentDescription = null, modifier = Modifier.size(Dimens.iconMd))
            Spacer(Modifier.width(Dimens.space8))
            Text(stringResource(Res.string.rules_discard), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = onReset) {
            AppIcon(Icons.RefreshCcw, contentDescription = null, modifier = Modifier.size(Dimens.iconMd))
            Spacer(Modifier.width(Dimens.space8))
            Text(stringResource(Res.string.settings_reset_defaults), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
        Button(onClick = onSave, enabled = dirty && !saving && fieldsValid) {
            AppIcon(Icons.Save, contentDescription = null, modifier = Modifier.size(Dimens.iconMd))
            Spacer(Modifier.width(Dimens.space8))
            Text(stringResource(Res.string.rules_save), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The two record lines, in the installer's order — the preview's single source of copy. */
internal fun connectionPreviewText(url: String, socket: String): String = connectionLinesPreview(url, socket)

/** The env-shadow sentence, or blank when nothing shadows this console. */
internal fun envShadowText(names: List<String>): String =
    if (names.isEmpty()) "" else
        "Environment override: ${names.joinToString(", ")} — this console reads it before either file. " +
            "Saving here does not change the CLI, wrappers or your shells."

private fun descriptionOf(key: String): StringResource? = when (key) {
    "CORRAL_PORT" -> Res.string.settings_port_desc
    "CORRAL_SCREENSHOTS" -> Res.string.settings_screenshots_desc
    "CORRAL_SCREENSHOT_OBSERVERS" -> Res.string.settings_observers_desc
    "CORRAL_ADB" -> Res.string.settings_adb_desc
    "CORRAL_EMULATOR" -> Res.string.settings_emulator_desc
    "CORRAL_EMULATOR_LAUNCHER" -> Res.string.settings_launcher_desc
    "CORRAL_DB" -> Res.string.settings_db_desc
    "CORRAL_GRADLE_TASKS" -> Res.string.settings_gradle_tasks_desc
    "CORRAL_UPDATE_CHECK" -> Res.string.settings_update_check_desc
    else -> null
}
