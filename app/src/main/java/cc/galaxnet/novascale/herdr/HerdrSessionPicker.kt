/* NovaScale for Android. Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale.herdr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaPrimaryButton
import cc.galaxnet.novascale.ui.NovaSecondaryButton
import cc.galaxnet.novascale.ui.NovaSheetActions
import cc.galaxnet.novascale.ui.NovaSheetButton
import cc.galaxnet.novascale.ui.NovaSheetButtonStyle
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaTheme

@Composable
internal fun Modifier.herdrTuiList() = fillMaxWidth()
    .padding(horizontal = NovaSpacing.screenMargin).padding(top = NovaSpacing.sm)
    .clip(MaterialTheme.shapes.medium).background(NovaTheme.colors.backgroundSecondary)
    .selectableGroup()

@Composable
internal fun HerdrTuiDivider(leadingIcon: Boolean = true) {
    HorizontalDivider(Modifier.padding(start = if (leadingIcon) 52.dp else NovaSpacing.md, end = NovaSpacing.md),
        color = NovaTheme.colors.borderSubtle.copy(alpha = .6f))
}

/** Selection is explicit. Inspecting a session never opens or starts it. */
@Composable
internal fun HerdrSessionPicker(
    hostName: String, sessions: List<HerdrRemoteSession>, executable: String,
    selected: String, onSelect: (String) -> Unit,
    onConnect: (String) -> Unit, onRefresh: () -> Unit, onExecutable: (String) -> Unit,
    onDismiss: () -> Unit, ready: Boolean = true, busy: Boolean = false, status: String? = null,
    existingOnly: Boolean = false,
    allowanceContent: @Composable () -> Unit = {},
) {
    var creating by rememberSaveable(hostName) { mutableStateOf(false) }
    var advanced by rememberSaveable(hostName) { mutableStateOf(false) }
    var revealName by rememberSaveable(hostName) { mutableStateOf<String?>(null) }
    val enabled = ready && !busy
    // The default and a proposed name are destinations only after discovery succeeds.
    val options = remember(ready, sessions, selected, existingOnly) {
        if (ready) herdrSessionOptions(sessions, selected, existingOnly) else emptyList()
    }
    val list = rememberLazyListState()
    val feedback = !status.isNullOrBlank() || busy
    val window = LocalWindowInfo.current.containerSize
    val inlineStatus = with(LocalDensity.current) { window.height.toDp() < 420.dp && window.width.toDp() >= 540.dp }

    // Admission can fail while the controller keeps the inventory open. Surface
    // the reason even if the user reached Connect from the end of a long list.
    LaunchedEffect(status, busy) {
        if (!status.isNullOrBlank() && !busy) list.scrollToItem(0)
    }
    LaunchedEffect(revealName, selected, options) {
        if (revealName == selected && ready) {
            val index = options.indexOfFirst { it.name == selected }
            if (index >= 0) list.scrollToItem(index + if (feedback) 1 else 0)
            revealName = null
        }
    }
    HerdrPickerSheet(
        stringResource(R.string.herdr_choose_session), onDismiss, dismissLabel = R.string.action_cancel,
        hostName = hostName, onRefresh = onRefresh, onAdvanced = { advanced = true },
        busy = busy, allowanceContent = allowanceContent,
    ) {
        LazyColumn(Modifier.weight(1f, fill = false).herdrTuiList(), state = list) {
            if (feedback) item {
                Column(Modifier.fillMaxWidth().padding(NovaSpacing.rowSpacing), verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                    if (!status.isNullOrBlank()) Text(status,
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (busy) NovaTheme.colors.textSecondary else MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            if (existingOnly && enabled && options.isEmpty() && !feedback) item {
                Text(stringResource(R.string.herdr_share_no_sessions), Modifier.padding(NovaSpacing.md),
                    style = MaterialTheme.typography.bodyMedium, color = NovaTheme.colors.textSecondary)
            }
            itemsIndexed(options, key = { _, session -> session.name }) { index, session ->
                if (index > 0) HerdrTuiDivider()
                val chosen = session.name == selected
                Row(
                    Modifier.fillMaxWidth().selectable(chosen, enabled = enabled, role = Role.RadioButton,
                        onClick = { onSelect(session.name) }).heightIn(min = 52.dp)
                        .padding(horizontal = NovaSpacing.md, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(NovaSpacing.rowSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(chosen, onClick = null, enabled = enabled)
                    val name = if (session.name == "default") stringResource(R.string.herdr_default_session) else session.name
                    val state = stringResource(if (session.running) R.string.herdr_session_running else R.string.herdr_session_stopped)
                    if (inlineStatus) {
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(state, style = MaterialTheme.typography.bodySmall, color = NovaTheme.colors.textSecondary)
                    } else {
                        Column(Modifier.weight(1f)) {
                            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(state, style = MaterialTheme.typography.bodySmall, color = NovaTheme.colors.textSecondary)
                        }
                    }
                }
            }
        }
        NovaSheetActions(Modifier.height(IntrinsicSize.Max)) {
            val action = Modifier.weight(1f).fillMaxHeight()
            if (!existingOnly) NovaSheetButton(stringResource(R.string.herdr_session_new), { creating = true }, action,
                icon = NovaIcons.Add, style = NovaSheetButtonStyle.Tonal, enabled = enabled)
            NovaSheetButton(stringResource(R.string.herdr_connect), { onConnect(selected) }, action,
                icon = NovaIcons.Terminal, style = NovaSheetButtonStyle.Primary,
                enabled = enabled && options.any { it.name == selected })
        }
    }
    if (!existingOnly && creating && enabled) HerdrEntryDialog(
        title = stringResource(R.string.herdr_session_new), label = stringResource(R.string.herdr_session_name),
        initial = "", help = stringResource(R.string.herdr_session_new_help),
        error = stringResource(R.string.herdr_session_invalid), valid = ::isValidHerdrSessionName,
        confirm = stringResource(R.string.herdr_tui_use_name),
        onSave = { name -> creating = false; revealName = name; onSelect(name) },
        onDismiss = { creating = false },
    )
    if (advanced) HerdrTextDialog(
        title = stringResource(R.string.herdr_advanced), label = stringResource(R.string.herdr_executable),
        initial = executable, help = stringResource(R.string.herdr_executable_help),
        error = stringResource(R.string.herdr_executable_invalid), valid = ::isValidHerdrExecutable,
        onSave = { advanced = false; onExecutable(it) }, onDismiss = { advanced = false },
    )
}

@Composable
internal fun HerdrTextDialog(
    title: String, label: String, initial: String, help: String, error: String, valid: (String) -> Boolean,
    onSave: (String) -> Unit, onDismiss: () -> Unit,
) {
    HerdrEntryDialog(title, label, initial, help, error, valid, stringResource(R.string.action_save), onSave, onDismiss)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun HerdrEntryDialog(
    title: String, label: String, initial: String, help: String, error: String, valid: (String) -> Boolean,
    confirm: String, onSave: (String) -> Unit, onDismiss: () -> Unit,
) {
    var text by rememberSaveable(initial) { mutableStateOf(initial) }
    val accepted = valid(text)
    val invalid = text.isNotEmpty() && !accepted
    // On a wide display use Material's dialog width cap. Android's default
    // landscape window can wrap even the session name label at 200% text.
    val wide = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() >= 600.dp }
    // A large keyboard can leave less space than a dialog's fixed title and
    // actions. Let the entire form scroll, with the editor before the help.
    BasicAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = !wide, decorFitsSystemWindows = false),
        modifier = Modifier.systemBarsPadding().imePadding().padding(vertical = NovaSpacing.sm),
    ) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(NovaSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(NovaSpacing.rowSpacing),
            ) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(
                    text, { text = it.take(4096) }, Modifier.fillMaxWidth(), singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    label = { Text(label) }, isError = invalid,
                    supportingText = { Text(if (invalid) error else help) },
                )
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
                ) {
                    NovaSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
                    NovaPrimaryButton(enabled = accepted, onClick = { onSave(text) }) { Text(confirm) }
                }
            }
        }
    }
}
