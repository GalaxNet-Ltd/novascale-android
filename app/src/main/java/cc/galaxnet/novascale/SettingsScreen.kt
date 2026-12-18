// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Stars
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.billing.DebugProControls
import cc.galaxnet.novascale.billing.PaywallState
import cc.galaxnet.novascale.review.ReviewSettings
import cc.galaxnet.novascale.terminalfeature.ServicePhase
import cc.galaxnet.novascale.terminalfeature.TerminalGestureGuide
import cc.galaxnet.novascale.ui.NovaActionRow
import cc.galaxnet.novascale.ui.NovaGroupedCard
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaSectionLabel
import cc.galaxnet.novascale.ui.NovaSizes
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaTheme

@Composable
internal fun SettingsColumn(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(NovaSpacing.screenMargin),
        verticalArrangement = Arrangement.spacedBy(NovaSpacing.md),
    ) { content() }
}

@Composable
internal fun SettingsGroup(@StringRes label: Int? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(NovaSpacing.xs)) {
        if (label != null) NovaSectionLabel(stringResource(label), Modifier.semantics { heading() })
        NovaGroupedCard(Modifier.fillMaxWidth()) {
            Column { content() }
        }
    }
}

@Composable
internal fun SettingsDivider() {
    HorizontalDivider(
        Modifier.padding(start = NovaSpacing.md + NovaSizes.compactIconButton + NovaSpacing.rowSpacing, end = NovaSpacing.md),
        color = NovaTheme.colors.borderSubtle,
    )
}

@Composable
internal fun SettingsDestinationRow(
    @StringRes title: Int, icon: ImageVector, color: Color,
    description: String? = null, onOpen: () -> Unit,
) {
    // Only a keyboard activation needs focus restored. Touch Back keeps the saved scroll offset.
    val input = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    var returnFocus by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (returnFocus && input.inputMode == InputMode.Keyboard) focus.requestFocus()
        returnFocus = false
    }
    NovaActionRow(
        title = stringResource(title), description = description, icon = icon, iconColor = color,
        modifier = Modifier.focusRequester(focus).clickable(role = Role.Button) {
            returnFocus = input.inputMode == InputMode.Keyboard
            onOpen()
        },
        titleMaxLines = Int.MAX_VALUE, descriptionMaxLines = Int.MAX_VALUE,
    )
}

@Composable
internal fun SettingsExternalLink(
    @StringRes title: Int, icon: ImageVector, color: Color,
    description: String? = null, onOpen: () -> Unit,
) {
    NovaActionRow(
        title = stringResource(title), description = description, icon = icon, iconColor = color,
        modifier = Modifier.clickable(role = Role.Button, onClick = onOpen),
        titleMaxLines = Int.MAX_VALUE, descriptionMaxLines = Int.MAX_VALUE,
        trailing = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, tint = NovaTheme.colors.textSecondary) },
    )
}

@Composable
internal fun SettingsScreen(
    preferences: AppPreferences,
    entitlement: PaywallState,
    onOpen: (AppDestination) -> Unit,
    onReplayOnboarding: () -> Unit,
    onPro: () -> Unit,
) {
    val app = LocalContext.current.applicationContext as NovaScaleApplication
    val status by app.terminalLifecycle.status.collectAsStateWithLifecycle()
    val keep by preferences.keepTerminalSessionsInBackground.collectAsStateWithLifecycle(initialValue = false)
    val stopped = keep && status.phase == ServicePhase.Unavailable
    val colors = NovaTheme.colors
    SettingsColumn {
        SettingsGroup {
            NovaActionRow(
                title = stringResource(if (entitlement.communityEdition) R.string.pro_community_title else R.string.pro_title),
                description = if (entitlement.communityEdition) null else
                    stringResource(if (entitlement.hasPro) R.string.pro_status_active else R.string.pro_status_free),
                icon = Icons.Outlined.Stars, iconColor = colors.menuSupport,
                titleMaxLines = Int.MAX_VALUE, descriptionMaxLines = Int.MAX_VALUE,
                modifier = Modifier.clickable(role = Role.Button, onClick = onPro),
            )
        }
        SettingsGroup(R.string.settings_network) {
            SettingsDestinationRow(R.string.tailnets_title, NovaIcons.Server, colors.menuGreen) { onOpen(AppDestination.Tailnets) }
            SettingsDivider()
            SettingsDestinationRow(R.string.proxy_title, NovaIcons.Proxy, colors.statusInfo) { onOpen(AppDestination.ProxySettings) }
        }
        SettingsGroup(R.string.settings_ssh_sessions) {
            SettingsDestinationRow(R.string.ssh_keys_title, NovaIcons.Ssh, colors.statusInfo) { onOpen(AppDestination.SshKeys) }
            SettingsDivider()
            SettingsDestinationRow(R.string.section_terminal, NovaIcons.Terminal, colors.primary) { onOpen(AppDestination.TerminalSettings) }
            SettingsDivider()
            SettingsDestinationRow(
                R.string.background_title, Icons.Outlined.Notifications,
                if (stopped) colors.statusWarning else colors.primary,
                if (stopped) stringResource(R.string.background_unavailable) else null,
            ) { onOpen(AppDestination.BackgroundSettings) }
        }
        SettingsGroup(R.string.settings_app) {
            SettingsDestinationRow(R.string.file_previews, NovaIcons.Files, colors.menuFile) { onOpen(AppDestination.FilePreviewSettings) }
            SettingsDivider()
            LanguageSettings(preferences)
            SettingsDivider()
            SettingsDestinationRow(
                R.string.versions_title, NovaIcons.Version, colors.statusInfo,
                "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            ) { onOpen(AppDestination.Versions) }
            SettingsDivider()
            SettingsDestinationRow(R.string.open_source, NovaIcons.Info, colors.textSecondary) { onOpen(AppDestination.Source) }
        }
        ReviewSettings()
        if (BuildConfig.DEBUG) {
            SettingsGroup(R.string.section_debug) {
                NovaActionRow(
                    title = stringResource(R.string.debug_replay_onboarding),
                    description = stringResource(R.string.debug_replay_description),
                    icon = NovaIcons.Info, iconColor = colors.primary,
                    modifier = Modifier.clickable(role = Role.Button, onClick = onReplayOnboarding),
                    titleMaxLines = Int.MAX_VALUE, descriptionMaxLines = Int.MAX_VALUE,
                )
            }
            DebugProControls(app.billing.manager, herdrUsage = { app.herdrUsage })
        }
    }
}

@Composable
internal fun TerminalPreferencesScreen(preferences: AppPreferences, appearance: String, onAppearance: () -> Unit) {
    var showGestures by rememberSaveable { mutableStateOf(false) }
    if (showGestures) TerminalGestureGuide { showGestures = false }
    SettingsColumn {
        SettingsGroup {
            SettingsDestinationRow(R.string.terminal_appearance, NovaIcons.Appearance, NovaTheme.colors.menuAppearance,
                appearance, onAppearance)
            SettingsDivider()
            NovaActionRow(
                title = stringResource(R.string.terminal_gestures), icon = NovaIcons.Gestures,
                iconColor = NovaTheme.colors.primary, titleMaxLines = Int.MAX_VALUE,
                modifier = Modifier.clickable(role = Role.Button) { showGestures = true },
            )
        }
        SshCompressionSetting(preferences)
        TerminalIntegrationSettings(preferences)
    }
}
