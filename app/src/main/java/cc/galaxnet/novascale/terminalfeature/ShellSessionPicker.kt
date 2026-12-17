// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.herdr.isValidHerdrSessionName
import cc.galaxnet.novascale.nativecore.ShellChoices
import cc.galaxnet.novascale.nativecore.ShellTarget
import cc.galaxnet.novascale.nativecore.ShellTool
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaPrimaryButton
import cc.galaxnet.novascale.ui.NovaSecondaryButton
import cc.galaxnet.novascale.ui.NovaSheetActions
import cc.galaxnet.novascale.ui.NovaSheetButton
import cc.galaxnet.novascale.ui.NovaSheetButtonStyle
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaTheme

internal fun ShellTool.validNewName(name: String): Boolean = when (this) {
    ShellTool.TMUX -> name.isNotBlank() && name.toByteArray().size <= 256 &&
        name.none { it.isISOControl() || it == '.' || it == ':' || it == '\\' }
    ShellTool.HERDR -> isValidHerdrSessionName(name)
    ShellTool.PLAIN -> false
}

private class SessionProvider(val tool: ShellTool, val label: String, val names: List<String>) {
    @Composable
    fun tabTitle() = stringResource(R.string.shell_provider_count, label, names.size)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShellSessionPicker(
    hostName: String,
    choices: ShellChoices,
    terminalBackground: Color = NovaTheme.colors.backgroundPrimary,
    onSelect: (ShellTarget, Boolean) -> Unit,
) {
    // An empty inventory is still a valid destination for explicit creation.
    val herdr = stringResource(R.string.shell_herdr_tui)
    val providers = remember(choices, herdr) {
        listOfNotNull(
            choices.sessions[ShellTool.TMUX]?.let { SessionProvider(ShellTool.TMUX, "tmux", it) },
            choices.sessions[ShellTool.HERDR]?.let { SessionProvider(ShellTool.HERDR, herdr, it) },
        )
    }
    val initial = providers.firstOrNull { it.names.isNotEmpty() } ?: providers.firstOrNull()
    var selected by rememberSaveable(hostName, choices) { mutableStateOf(initial?.tool) }
    var creating by rememberSaveable(hostName, choices) { mutableStateOf<ShellTool?>(null) }
    val active = providers.firstOrNull { it.tool == selected } ?: initial
    val showTools = providers.size > 1
    val providerState = rememberSaveableStateHolder()
    val plain = { onSelect(ShellTarget.plain, false) }
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    val compact = windowHeight < 420.dp
    ModalBottomSheet(
        onDismissRequest = plain,
        modifier = Modifier.statusBarsPadding(),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = NovaTheme.colors.backgroundPrimary,
        dragHandle = if (compact) null else ({ BottomSheetDefaults.DragHandle() }),
        // The status bar sits over the terminal, whose theme is independent
        // of the app theme used by the sheet and the navigation bar.
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = terminalBackground.luminance() >= .5f,
            isAppearanceLightNavigationBars = NovaTheme.colors.backgroundPrimary.luminance() >= .5f,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = NovaSpacing.screenMargin, end = 8.dp, top = if (compact) 8.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val title = providers.singleOrNull()?.let { stringResource(R.string.shell_provider_sessions, it.label) }
                ?: stringResource(R.string.shell_choose)
            Text(
                title, Modifier.weight(1f).semantics { heading() },
                style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
            )
            IconButton(onClick = plain) {
                Icon(NovaIcons.Close, stringResource(R.string.shell_plain), Modifier.size(20.dp),
                    tint = NovaTheme.colors.textSecondary)
            }
        }
        if (showTools && active != null) {
            SecondaryTabRow(
                selectedTabIndex = providers.indexOf(active),
                modifier = Modifier.padding(horizontal = NovaSpacing.screenMargin),
                containerColor = Color.Transparent, divider = {},
            ) {
                providers.forEach { provider ->
                    Tab(
                        selected = provider == active, onClick = { selected = provider.tool },
                        selectedContentColor = NovaTheme.colors.primary,
                        unselectedContentColor = NovaTheme.colors.textSecondary,
                        text = { Text(provider.tabTitle(), Modifier.fillMaxWidth(), textAlign = TextAlign.Start) },
                    )
                }
            }
        }
        // Reserve the header and actions, then wrap short lists. Animate just this
        // viewport so switching providers never moves the actions off the bottom.
        val maxListHeight = minOf(288.dp, windowHeight * .44f)
        Box(
            Modifier.weight(1f, fill = false).fillMaxWidth()
                .padding(horizontal = NovaSpacing.screenMargin).padding(top = NovaSpacing.sm)
                .heightIn(max = maxListHeight).animateContentSize(tween(180)),
        ) {
            providerState.SaveableStateProvider(active?.tool?.wireName ?: ShellTool.PLAIN.wireName) {
                var draft by rememberSaveable { mutableStateOf("") }
                ShellSessionList(active, choices.failure, showTools) { onSelect(it, false) }
                if (active != null && creating == active.tool) {
                    ShellNameDialog(active, draft, onEdit = { draft = it },
                        onCancel = { creating = null }, onCreate = {
                            creating = null
                            onSelect(ShellTarget(active.tool, it), true)
                        })
                }
            }
        }
        NovaSheetActions(Modifier.height(IntrinsicSize.Max)) {
            val action = Modifier.weight(1f).fillMaxHeight()
            if (active != null) {
                val createLabel = stringResource(R.string.shell_new, active.label)
                NovaSheetButton(
                    label = stringResource(R.string.shell_new_action),
                    icon = NovaIcons.Add,
                    onClick = { creating = active.tool },
                    modifier = action.semantics { contentDescription = createLabel },
                    style = if (active.names.isEmpty()) NovaSheetButtonStyle.Primary else NovaSheetButtonStyle.Tonal,
                )
            }
            NovaSheetButton(
                label = stringResource(R.string.shell_plain),
                icon = NovaIcons.Terminal,
                onClick = plain,
                modifier = action,
                style = if (active == null) NovaSheetButtonStyle.Primary else NovaSheetButtonStyle.Neutral,
            )
        }
    }
}

@Composable
private fun ShellSessionList(
    provider: SessionProvider?, failure: String?, showTool: Boolean, onAttach: (ShellTarget) -> Unit,
) {
    val group = if (provider?.names.isNullOrEmpty()) Modifier else
        Modifier.clip(MaterialTheme.shapes.medium).background(NovaTheme.colors.backgroundSecondary)
    LazyColumn(Modifier.fillMaxWidth().then(group)) {
        if (failure != null) {
            item {
                val message = when (failure) {
                    "missing" -> R.string.shell_missing
                    "duplicate" -> R.string.shell_duplicate
                    "create" -> R.string.shell_create_failed
                    "invalid" -> R.string.shell_invalid
                    else -> R.string.shell_attach_failed
                }
                Text(stringResource(message), Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
        if (provider != null && provider.names.isNotEmpty()) {
            itemsIndexed(provider.names, key = { _, name -> name }) { index, name ->
                if (index > 0) {
                    HorizontalDivider(Modifier.padding(start = if (showTool) 16.dp else 48.dp, end = 16.dp),
                        color = NovaTheme.colors.borderSubtle.copy(alpha = .6f))
                }
                Row(
                    Modifier.fillMaxWidth().clickable(
                        role = Role.Button, onClickLabel = stringResource(R.string.shell_attach, provider.label),
                    ) { onAttach(ShellTarget(provider.tool, name)) }
                        .heightIn(min = 52.dp).padding(horizontal = NovaSpacing.md, vertical = NovaSpacing.rowSpacing),
                    horizontalArrangement = Arrangement.spacedBy(NovaSpacing.rowSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showTool) {
                        Text(provider.label, style = MaterialTheme.typography.labelMedium, color = NovaTheme.colors.textSecondary)
                        VerticalDivider(Modifier.height(16.dp), color = NovaTheme.colors.borderSubtle)
                    } else {
                        Icon(NovaIcons.Terminal, null, Modifier.size(20.dp), tint = NovaTheme.colors.primary)
                    }
                    Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Icon(NovaIcons.ChevronRight, null, Modifier.size(18.dp), tint = NovaTheme.colors.textSecondary)
                }
            }
        } else if (failure == null) item {
            val empty = if (provider == null) stringResource(R.string.shell_unavailable)
                else stringResource(R.string.shell_empty, provider.label)
            Text(empty, Modifier.padding(horizontal = 4.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodyMedium, color = NovaTheme.colors.textSecondary)
        }
    }
}

@Composable
private fun ShellNameDialog(
    provider: SessionProvider, name: String,
    onEdit: (String) -> Unit, onCancel: () -> Unit, onCreate: (String) -> Unit,
) {
    val duplicate = name in provider.names
    val valid = provider.tool.validNewName(name) && !duplicate
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.shell_new, provider.label)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    // Keep oversized pastes invalid instead of creating a truncated, valid name.
                    name, { onEdit(it.take(257)) }, Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    label = { Text(stringResource(R.string.herdr_session_name)) },
                    isError = name.isNotEmpty() && !valid,
                    supportingText = {
                        Text(stringResource(when {
                            duplicate -> R.string.shell_duplicate
                            provider.tool == ShellTool.TMUX -> R.string.shell_tmux_name_hint
                            else -> R.string.shell_herdr_name_hint
                        }))
                    },
                )
                LaunchedEffect(focus) { focus.requestFocus() }
            }
        },
        confirmButton = {
            NovaPrimaryButton(onClick = { onCreate(name) }, enabled = valid) { Text(stringResource(R.string.create)) }
        },
        dismissButton = {
            NovaSecondaryButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
