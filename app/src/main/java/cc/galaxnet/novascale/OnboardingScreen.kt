/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaPrimaryButton
import cc.galaxnet.novascale.ui.NovaTheme

private data class Tip(val icon: ImageVector, @StringRes val text: Int)
private data class OnboardingPage(
    val feature: TourFeature,
    @StringRes val highlight: Int,
    @StringRes val title: Int,
    @StringRes val summary: Int,
    val tips: List<Tip>,
)

private val pages = listOf(
    OnboardingPage(TourFeature.Hosts, R.string.onboard_source,
        R.string.onboard_network_title, R.string.onboard_network_body, listOf(
        Tip(NovaIcons.Hosts, R.string.onboard_discover),
        Tip(NovaIcons.Server, R.string.onboard_switch),
        Tip(NovaIcons.Add, R.string.onboard_direct),
    )),
    OnboardingPage(TourFeature.Shell, R.string.onboard_ghostty,
        R.string.onboard_tools_title, R.string.onboard_tools_body, listOf(
        Tip(Icons.Outlined.PushPin, R.string.onboard_pin),
        Tip(NovaIcons.Detach, R.string.onboard_detach),
        Tip(NovaIcons.Files, R.string.onboard_files),
    )),
    OnboardingPage(TourFeature.Herdr, R.string.onboard_modes,
        R.string.onboard_herdr_title, R.string.onboard_herdr_body, listOf(
        Tip(Icons.Outlined.Inbox, R.string.onboard_core),
        Tip(NovaIcons.Terminal, R.string.onboard_remote),
        Tip(Icons.Outlined.Notifications, R.string.onboard_alerts),
    )),
    OnboardingPage(TourFeature.Desktop, R.string.onboard_rustdesk,
        R.string.desktop_title, R.string.onboard_desktop_body, listOf(
        Tip(NovaIcons.Privacy, R.string.desktop_guide),
        Tip(NovaIcons.Gestures, R.string.onboard_input),
        Tip(Icons.Outlined.Monitor, R.string.onboard_displays),
    )),
    OnboardingPage(TourFeature.Browser, R.string.onboard_tailnet,
        R.string.onboard_browser_title, R.string.onboard_browser_body, listOf(
        Tip(NovaIcons.Server, R.string.onboard_port),
        Tip(Icons.Outlined.Tab, R.string.onboard_tabs),
        Tip(Icons.Outlined.StarOutline, R.string.onboard_favorites),
    )),
)

@Composable
internal fun OnboardingScreen(busy: Boolean, error: Boolean, onComplete: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    BackHandler(page > 0 && !busy) { page-- }
    val colors = NovaTheme.colors
    val feature = pages[page].feature
    val tint by animateColorAsState(feature.tint, label = "Tour background")
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(tint.copy(alpha = .22f), colors.backgroundPrimary, colors.backgroundPrimary)))
            .safeDrawingPadding().padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        val wide = maxWidth >= 640.dp && maxWidth > maxHeight
        Column(Modifier.widthIn(max = if (wide) 840.dp else 480.dp).fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            key(page) {
                Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 20.dp),
                    contentAlignment = Alignment.Center) {
                    if (wide) {
                        Row(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                            PageHeader(pages[page], Modifier.weight(1f))
                            PageTips(pages[page], Modifier.weight(1.2f))
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                            PageHeader(pages[page], Modifier.fillMaxWidth())
                            PageTips(pages[page], Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            val progress = stringResource(R.string.onboard_progress, page + 1, pages.size)
            Row(Modifier.padding(vertical = 12.dp).semantics { contentDescription = progress },
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pages.indices.forEach { index ->
                    val current = index == page
                    Box(Modifier.height(8.dp).width(if (current) 24.dp else 8.dp)
                        .background(if (current) feature.ink(colors) else colors.borderSubtle, CircleShape))
                }
            }
            if (error) Text(stringResource(R.string.onboard_save_error), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Row(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(top = 8.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(enabled = !busy, onClick = { if (page == 0) onComplete() else page-- }) {
                    Text(stringResource(if (page == 0) R.string.onboard_skip else R.string.onboard_back))
                }
                NovaPrimaryButton(enabled = !busy, onClick = { if (page < pages.lastIndex) page++ else onComplete() },
                    modifier = Modifier.weight(1f)) {
                    Text(stringResource(if (page == pages.lastIndex) R.string.onboard_start else R.string.onboard_next))
                }
            }
        }
    }
}

@Composable
private fun PageHeader(page: OnboardingPage, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        TourIllustration(page.feature)
        Text(stringResource(page.highlight), Modifier.padding(top = 16.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleSmall, color = page.feature.ink(NovaTheme.colors))
        Text(stringResource(page.title), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp).semantics { heading(); liveRegion = LiveRegionMode.Polite })
        Text(stringResource(page.summary), Modifier.padding(top = 8.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
            color = NovaTheme.colors.textSecondary)
    }
}

@Composable
private fun PageTips(page: OnboardingPage, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(18.dp)) {
        page.tips.forEach { tip ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                val colors = NovaTheme.colors
                val accent = when (tip.text) {
                    R.string.desktop_guide -> colors.statusWarning
                    R.string.onboard_files, R.string.onboard_favorites -> colors.menuFile
                    R.string.onboard_alerts, R.string.onboard_discover -> colors.menuGreen
                    else -> page.feature.ink(colors)
                }
                Icon(tip.icon, null, Modifier.background(accent.copy(alpha = .10f), MaterialTheme.shapes.small)
                    .padding(8.dp).size(20.dp), tint = accent)
                Text(stringResource(tip.text), style = MaterialTheme.typography.bodyMedium.copy(lineBreak = LineBreak.Heading),
                    color = colors.textPrimary)
            }
        }
    }
}

@Composable
internal fun SignedOutHosts(state: TailnetState, onLogin: () -> Unit, onAddHost: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        when (state) {
            TailnetState.Starting -> {
                CircularProgressIndicator()
                Text(stringResource(R.string.tailnet_starting), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.tailnet_checking_session), color = NovaTheme.colors.textSecondary)
            }
            is TailnetState.LoginRequired -> {
                Icon(NovaIcons.Hosts, null, Modifier.size(64.dp), tint = NovaTheme.colors.primary)
                Text(stringResource(if (state.awaitingApproval) R.string.auth_waiting_approval else R.string.connect_tailnet), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(if (state.awaitingApproval) R.string.auth_approval_description else R.string.home_login_description), style = MaterialTheme.typography.bodyLarge)
                NovaPrimaryButton(onClick = onLogin) { Text(stringResource(if (state.awaitingApproval) R.string.auth_back_setup else R.string.continue_sign_in)) }
            }
            is TailnetState.Failed -> {
                Text(stringResource(R.string.status_connection_failed), style = MaterialTheme.typography.headlineSmall)
                Text(state.redactedMessage, color = MaterialTheme.colorScheme.error)
                NovaPrimaryButton(onClick = onLogin) { Text(stringResource(R.string.action_retry)) }
            }
            TailnetState.Stopped -> {
                Icon(NovaIcons.Hosts, null, Modifier.size(64.dp), tint = NovaTheme.colors.primary)
                Text(stringResource(R.string.status_offline), style = MaterialTheme.typography.headlineSmall)
                NovaPrimaryButton(onClick = onLogin) { Text(stringResource(R.string.connect_tailnet)) }
            }
            is TailnetState.Running -> Unit
        }
        if (state != TailnetState.Starting && state !is TailnetState.Running) {
            onAddHost?.let { TextButton(onClick = it) { Text(stringResource(R.string.traditional_host_add)) } }
        }
    }
}
