// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.automirrored.outlined.ShortText
import androidx.compose.material.icons.outlined.LinearScale
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.terminalfeature.ServicePhase
import cc.galaxnet.novascale.terminalfeature.TerminalBackgroundService
import cc.galaxnet.novascale.ui.NovaActionRow
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaTheme
import kotlinx.coroutines.launch

private data class BackgroundAccess(
    val notifications: Boolean,
    val alertsMuted: Boolean,
    val serviceMuted: Boolean,
    val batteryText: Int,
)

private fun Context.backgroundAccess(): BackgroundAccess {
    val manager = getSystemService(NotificationManager::class.java)
    fun muted(channel: String) =
        manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE
    return BackgroundAccess(
        notifications = manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED),
        alertsMuted = muted(TerminalAlerts.CHANNEL),
        serviceMuted = muted(TerminalBackgroundService.CHANNEL_ID),
        batteryText = when {
            getSystemService(ActivityManager::class.java).isBackgroundRestricted -> R.string.background_restricted
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) ->
                R.string.background_exempt
            else -> R.string.background_optimized
        }
    )
}

private fun Context.openAppSettings(notifications: Boolean = false, channel: String? = null) {
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
    val app = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    val target = channel?.let {
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName).putExtra(Settings.EXTRA_CHANNEL_ID, it)
    }
    val options = if (notifications) listOfNotNull(target, app, details) else listOf(details)
    if (options.none { runCatching { startActivity(it) }.isSuccess }) {
        Toast.makeText(this, R.string.background_settings_unavailable, Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun TerminalSettingSwitch(title: Int, detail: Int, icon: ImageVector, enabled: Boolean, toggle: (Boolean) -> Unit) {
    NovaActionRow(
        title = stringResource(title), description = stringResource(detail),
        icon = icon, iconColor = NovaTheme.colors.primary,
        modifier = Modifier.toggleable(enabled, role = Role.Switch, onValueChange = toggle),
        titleMaxLines = Int.MAX_VALUE, descriptionMaxLines = Int.MAX_VALUE,
        trailing = { Switch(checked = enabled, onCheckedChange = null) },
    )
}

@Composable
internal fun SshCompressionSetting(preferences: AppPreferences) {
    val compression by preferences.sshCompression.collectAsStateWithLifecycle(initialValue = null)
    val current = compression ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    SettingsGroup(R.string.settings_ssh) {
        TerminalSettingSwitch(R.string.ssh_compression, R.string.ssh_compression_detail,
            Icons.Outlined.Compress, current) { enabled ->
            scope.launch {
                try {
                    preferences.setSshCompression(enabled)
                } catch (_: java.io.IOException) {
                    Toast.makeText(context, R.string.ssh_settings_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

@Composable
internal fun TerminalIntegrationSettings(preferences: AppPreferences) {
    val settings by preferences.terminalSettings.collectAsStateWithLifecycle(initialValue = null)
    val current = settings ?: return
    val scope = rememberCoroutineScope()
    SettingsGroup(R.string.settings_behavior) {
        TerminalSettingSwitch(R.string.terminal_integration, R.string.terminal_integration_detail,
            NovaIcons.Terminal, current.advancedTerminalIntegration) { enabled ->
            scope.launch { preferences.setAdvancedTerminalIntegration(enabled) }
        }
        if (current.advancedTerminalIntegration) {
            SettingsDivider()
            TerminalSettingSwitch(R.string.terminal_remote_titles, R.string.terminal_remote_titles_detail,
                Icons.AutoMirrored.Outlined.ShortText, current.showRemoteTitles) { enabled ->
                scope.launch { preferences.setShowRemoteTitles(enabled) }
            }
            SettingsDivider()
            TerminalSettingSwitch(R.string.terminal_command_progress, R.string.terminal_command_progress_detail,
                Icons.Outlined.LinearScale, current.showCommandProgress) { enabled ->
                scope.launch { preferences.setShowCommandProgress(enabled) }
            }
        }
    }
}

@Composable
internal fun BackgroundSettings(preferences: AppPreferences) {
    val context = LocalContext.current
    val lifecycle = (context.applicationContext as NovaScaleApplication).terminalLifecycle
    val scope = rememberCoroutineScope()
    val status by lifecycle.status.collectAsStateWithLifecycle()
    val keep by preferences.keepTerminalSessionsInBackground.collectAsStateWithLifecycle(initialValue = false)
    val browserAudio by preferences.browserAudio.collectAsStateWithLifecycle(initialValue = DEFAULT_BROWSER_BACKGROUND_AUDIO)
    val alerts by preferences.terminalAlerts.collectAsStateWithLifecycle(initialValue = false)
    var access by remember(context) { mutableStateOf(context.backgroundAccess()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { access = context.backgroundAccess() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        access = context.backgroundAccess()
    }

    SettingsGroup(R.string.settings_sessions) {
        TerminalSettingSwitch(R.string.keep_sessions_background, R.string.keep_sessions_background_description,
            NovaIcons.BackgroundSessions, keep) { enabled ->
            scope.launch { preferences.setKeepTerminalSessionsInBackground(enabled) }
        }
        if (keep) {
            SettingsDivider()
            val phase = status.phase
            val detail = when (phase) {
                ServicePhase.Idle -> stringResource(R.string.background_waiting)
                ServicePhase.Starting -> stringResource(R.string.background_starting)
                ServicePhase.Active -> stringResource(R.string.background_active, status.ssh, status.herdr)
                ServicePhase.Unavailable -> stringResource(R.string.background_unavailable)
            }
            NovaActionRow(
                title = stringResource(R.string.background_service),
                description = detail,
                icon = NovaIcons.Terminal,
                iconColor = when (phase) {
                    ServicePhase.Active -> NovaTheme.colors.statusConnected
                    ServicePhase.Unavailable -> NovaTheme.colors.statusWarning
                    else -> NovaTheme.colors.textSecondary
                },
                titleMaxLines = Int.MAX_VALUE, descriptionMaxLines = Int.MAX_VALUE,
                trailing = {
                    if (phase == ServicePhase.Unavailable) {
                        TextButton(onClick = lifecycle::retry) { Text(stringResource(R.string.action_retry)) }
                    }
                },
            )
        }
        SettingsDivider()
        SettingsExternalLink(
            title = R.string.background_battery,
            description = stringResource(access.batteryText),
            icon = Icons.Outlined.BatterySaver,
            color = if (access.batteryText == R.string.background_restricted)
                NovaTheme.colors.statusWarning else NovaTheme.colors.menuGreen,
        ) { context.openAppSettings() }
    }
    SettingsGroup(R.string.nav_browser) {
        TerminalSettingSwitch(R.string.browser_audio, R.string.browser_audio_detail,
            Icons.Outlined.MusicNote, browserAudio) { enabled ->
            scope.launch { preferences.setBrowserAudio(enabled) }
        }
    }
    SettingsGroup(R.string.settings_notifications) {
        TerminalSettingSwitch(R.string.alert_setting, R.string.alert_setting_detail,
            Icons.Outlined.Notifications, alerts) { enabled ->
            scope.launch { preferences.setTerminalAlerts(enabled) }
            if (enabled && Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        SettingsDivider()
        val detail = when {
            !access.notifications -> R.string.alert_blocked
            access.alertsMuted -> R.string.background_channel_blocked
            else -> R.string.background_allowed
        }
        SettingsExternalLink(
            title = R.string.background_notification_permission,
            description = stringResource(detail),
            icon = Icons.Outlined.NotificationsActive,
            color = if (detail == R.string.background_allowed)
                NovaTheme.colors.statusConnected else NovaTheme.colors.statusWarning,
        ) {
            val channel = TerminalAlerts.CHANNEL.takeIf { access.notifications && access.alertsMuted }
            context.openAppSettings(notifications = true, channel = channel)
        }
        if (keep && access.notifications && access.serviceMuted) {
            TextButton(onClick = { context.openAppSettings(true, TerminalBackgroundService.CHANNEL_ID) }) {
                Text(stringResource(R.string.background_service_muted))
            }
        }
    }
}
