/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.*

internal enum class CoreSection(val title: Int, val empty: Int) {
    TERMINALS(R.string.herdr_core_terminals, R.string.herdr_core_empty),
    INBOX(R.string.herdr_core_inbox, R.string.herdr_core_inbox_empty),
    SPACES(R.string.herdr_core_spaces, R.string.herdr_core_spaces_empty),
    MACHINES(R.string.herdr_core_machines, R.string.herdr_core_machines_empty),
    PINNED(R.string.herdr_core_pinned, R.string.herdr_core_pins_empty),
}

@Composable
internal fun HerdrCorePicker(
    controller: HerdrController,
    hostName: String,
    inventory: HerdrCoreInventory?,
    onDismiss: () -> Unit,
    busy: Boolean,
    status: String? = null,
    current: HerdrCoreTarget? = null,
    initial: CoreSection = CoreSection.TERMINALS,
    onRefresh: (() -> Unit)? = null,
    onExecutable: ((String) -> Unit)? = null,
    onShareSelection: ((HerdrCoreTarget) -> Unit)? = null,
    allowanceContent: @Composable () -> Unit = {},
) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    var section by rememberSaveable(initial) { mutableStateOf(initial) }
    var creation by remember(current, inventory?.coreId) { mutableStateOf<HerdrCoreCreation?>(null) }
    val sectionStates = rememberSaveableStateHolder()
    val pins by controller.pinnedCore.collectAsStateWithLifecycle(initialValue = emptySet())
    val rows = remember(inventory, section, pins) { inventory?.pickerRows(section, pins).orEmpty() }
    val switching = current != null
    val allowCreate = inventory?.canCreate == true && onShareSelection == null
    val canSelect = !busy && (onShareSelection == null || inventory?.canUpload == true)
    HerdrPickerSheet(
        title = stringResource(R.string.herdr_core_choose), onDismiss = onDismiss, dismissLabel = R.string.action_cancel,
        hostName = hostName.takeUnless { switching }, onRefresh = onRefresh,
        onAdvanced = if (onExecutable == null) null else ({ advanced = true }),
        busy = busy, allowanceContent = allowanceContent, allowMedium = rows.size > 3,
    ) {
        if (inventory != null) {
            CoreSections(section, inventory.terminals.size, inventory.inbox.size) { section = it }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = NovaSpacing.screenMargin))

        val duplicateNames = remember(inventory) {
            inventory?.terminals.orEmpty().groupingBy { it.label }.eachCount().filterValues { it > 1 }.keys
        }
        val group = if (rows.isEmpty()) Modifier else
            Modifier.clip(MaterialTheme.shapes.medium).background(NovaTheme.colors.backgroundSecondary)
        val list = Modifier.weight(1f, fill = false).fillMaxWidth().padding(horizontal = NovaSpacing.screenMargin)
            .padding(top = NovaSpacing.sm, bottom = if (allowCreate) 0.dp else NovaSpacing.sm)
        sectionStates.SaveableStateProvider(if (inventory == null) "discovery" else section.name) {
            val scroll = rememberLazyListState()
            LaunchedEffect(status) {
                if (status != null) scroll.scrollToItem(0)
            }
            LazyColumn(list.then(group), state = scroll) {
                if (status != null) item(key = "status") {
                    Text(
                        status, Modifier.padding(NovaSpacing.sm).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (busy) NovaTheme.colors.textSecondary else MaterialTheme.colorScheme.error,
                    )
                }
                if (inventory == null) return@LazyColumn
                if (onShareSelection != null && !inventory.canUpload) item(key = "unsupported") {
                    Text(stringResource(R.string.herdr_share_unsupported), Modifier.padding(NovaSpacing.md),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                if (rows.isEmpty()) item(key = "empty") {
                    Text(
                        stringResource(section.empty), Modifier.padding(horizontal = NovaSpacing.xs, vertical = NovaSpacing.rowSpacing),
                        style = MaterialTheme.typography.bodyMedium, color = NovaTheme.colors.textSecondary,
                    )
                }
                itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                    if (index > 0 && rows[index - 1] is CorePickerRow.Terminal) {
                        HorizontalDivider(
                            Modifier.padding(horizontal = NovaSpacing.md),
                            color = NovaTheme.colors.borderSubtle.copy(alpha = .6f),
                        )
                    }
                    when (row) {
                        is CorePickerRow.Space -> CoreSpaceHeading(row.space, allowCreate, busy) {
                            creation = inventory.creationDefaults(current, row.space)
                        }
                        is CorePickerRow.Tab -> Text(
                            row.tab.name, Modifier.padding(horizontal = NovaSpacing.md, vertical = NovaSpacing.xs),
                            style = MaterialTheme.typography.labelMedium, color = NovaTheme.colors.textSecondary,
                        )
                        is CorePickerRow.Machine -> CoreMachineHeading(row.machine)
                        is CorePickerRow.Terminal -> {
                            val terminal = row.terminal
                            CoreRow(
                                terminal, pinned = terminal.id in pins, enabled = canSelect,
                                selected = inventory.target(terminal.id) == current,
                                localHost = hostName.takeIf { terminal.machineCoreId == null && terminal.label in duplicateNames },
                                inbox = section == CoreSection.INBOX,
                                onPin = { controller.pinCore(inventory, terminal.id, terminal.id !in pins) },
                                onChoose = {
                                    if (canSelect && controller.selectCore(inventory, terminal.id)) {
                                        if (onShareSelection != null) inventory.target(terminal.id)?.let(onShareSelection)
                                        else if (switching) onDismiss()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        if (allowCreate && inventory != null) {
            NovaSheetActions {
                val label = if (section == CoreSection.MACHINES) {
                    stringResource(R.string.herdr_core_new_on, hostName.coreHostForAction())
                } else stringResource(R.string.herdr_core_new)
                val description = if (section == CoreSection.MACHINES) stringResource(R.string.herdr_core_new_on, hostName) else label
                NovaSheetButton(
                    label = label, icon = NovaIcons.Add, enabled = !busy,
                    modifier = Modifier.weight(1f).then(
                        if (label == description) Modifier else Modifier.semantics { contentDescription = description }
                    ),
                    style = if (inventory.terminals.isEmpty()) NovaSheetButtonStyle.Primary else NovaSheetButtonStyle.Tonal,
                    onClick = { creation = inventory.creationDefaults(current) },
                )
            }
        }
    }
    creation?.let { defaults ->
        if (inventory != null && allowCreate && !busy) CoreCreationDialog(hostName, inventory, defaults,
            onDismiss = { creation = null }, onCreate = {
                if (controller.createCore(inventory, it)) {
                    creation = null
                    if (switching) onDismiss()
                }
            })
    }
    if (advanced && onExecutable != null) HerdrTextDialog(
        title = stringResource(R.string.herdr_advanced), label = stringResource(R.string.herdr_core_executable),
        initial = controller.executable, help = stringResource(R.string.herdr_core_executable_help),
        error = stringResource(R.string.herdr_core_invalid_executable), valid = ::isValidHerdrCoreExecutable,
        onSave = { advanced = false; onExecutable(it) }, onDismiss = { advanced = false },
    )
}

private val extraSections = listOf(CoreSection.SPACES, CoreSection.MACHINES, CoreSection.PINNED)

@Composable
private fun CoreSections(current: CoreSection, terminals: Int, inbox: Int, onSelect: (CoreSection) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val extra = current in extraSections
    BoxWithConstraints(Modifier.padding(horizontal = NovaSpacing.screenMargin)) {
        // Keep the active section in view even at 200% text. In compact layouts
        // both counted tabs retain their accessible names and visible counts.
        val compact = maxWidth < 368.dp * LocalDensity.current.fontScale
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            CoreTab(
                label = stringResource(R.string.shell_provider_count, stringResource(R.string.herdr_core_terminals), terminals),
                selected = current == CoreSection.TERMINALS,
                modifier = Modifier.weight(if (compact) 1f else 1.25f),
                icon = if (compact) NovaIcons.Terminal else null, count = terminals,
            ) { onSelect(CoreSection.TERMINALS) }
            CoreTab(
                label = stringResource(R.string.shell_provider_count, stringResource(R.string.herdr_core_inbox), inbox),
                selected = current == CoreSection.INBOX,
                modifier = Modifier.weight(1f),
                icon = if (compact) Icons.Outlined.Inbox else null, count = inbox,
            ) { onSelect(CoreSection.INBOX) }
            Box(Modifier.weight(if (compact) 1.8f else 1f)) {
                CoreTab(
                    label = stringResource(if (extra) current.title else R.string.herdr_core_more),
                    selected = extra, modifier = Modifier.fillMaxWidth(), menu = true,
                ) { expanded = true }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    for (section in extraSections) {
                        DropdownMenuItem(
                            text = { Text(stringResource(section.title)) },
                            trailingIcon = if (section == current) ({
                                Icon(Icons.Outlined.Check, stringResource(R.string.herdr_selected))
                            }) else null,
                            onClick = { expanded = false; onSelect(section) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CoreTab(
    label: String, selected: Boolean, modifier: Modifier,
    icon: ImageVector? = null, count: Int = 0, menu: Boolean = false, onClick: () -> Unit,
) {
    val color = if (selected) NovaTheme.colors.primary else NovaTheme.colors.textSecondary
    // A selected tab stops exposing ACTION_CLICK. The menu must always reopen,
    // including when its current destination came from the terminal toolbar.
    val activation = if (menu) {
        Modifier.clickable(role = Role.Button, onClick = onClick).semantics { this.selected = selected }
    } else {
        Modifier.selectable(selected, role = Role.Tab, onClick = onClick)
    }
    Row(
        modifier.heightIn(min = NovaSizes.minimumTouchTarget)
            .then(activation)
            .drawBehind {
                if (selected) drawLine(color, Offset(0f, size.height - 1.dp.toPx()),
                    Offset(size.width, size.height - 1.dp.toPx()), strokeWidth = 2.dp.toPx())
            },
        horizontalArrangement = Arrangement.spacedBy(NovaSpacing.xs, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = label, Modifier.size(18.dp), tint = color)
            Text(count.toString(), Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelMedium, color = color)
        } else {
            Text(
                label, Modifier.weight(1f, fill = false),
                style = if (menu) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge, color = color,
            )
            if (menu) Icon(Icons.Outlined.ExpandMore, null, Modifier.size(16.dp), tint = color)
        }
    }
}

@Composable
private fun CoreSpaceHeading(space: HerdrCoreSpace, canCreate: Boolean, busy: Boolean, onCreate: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = NovaSpacing.md, end = NovaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = NovaSpacing.sm)) {
            Text(listOfNotNull(space.machine, space.name).joinToString(" · "), Modifier.semantics { heading() },
                style = MaterialTheme.typography.labelLarge)
            space.folder?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = NovaTheme.colors.textSecondary,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (space.machine == null && canCreate) IconButton(enabled = !busy, onClick = onCreate) {
            Icon(NovaIcons.Add, stringResource(R.string.herdr_core_new_in, space.name))
        }
    }
}

@Composable
private fun CoreMachineHeading(machine: HerdrCoreMachine) {
    val state = when (machine.state) {
        "connected" -> R.string.status_connected
        "connecting" -> R.string.herdr_core_connecting
        "needs_login" -> R.string.herdr_core_needs_login
        else -> R.string.herdr_core_offline
    }
    Text(machine.name + " · " + stringResource(state),
        Modifier.padding(horizontal = NovaSpacing.md, vertical = NovaSpacing.sm).semantics { heading() },
        style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun CoreRow(
    terminal: HerdrCoreTerminal, pinned: Boolean, enabled: Boolean, selected: Boolean,
    localHost: String?, inbox: Boolean, onPin: () -> Unit, onChoose: () -> Unit,
) {
    val status = terminal.status
    val attention = status?.priority == 0
    val colors = NovaTheme.colors
    val details = listOfNotNull(terminal.id, localHost, terminal.title.takeIf { status == null })
        .distinct().filter { it != terminal.label }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .selectable(selected, enabled = enabled, role = Role.Button, onClick = onChoose)
            .padding(start = NovaSpacing.md, end = NovaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
    ) {
        Icon(
            when {
                selected -> Icons.Outlined.Check
                attention -> Icons.Outlined.ErrorOutline
                else -> NovaIcons.Terminal
            }, null, Modifier.size(20.dp),
            tint = if (attention && !selected) colors.statusDisconnected else colors.primary,
        )
        Column(Modifier.weight(1f).padding(vertical = NovaSpacing.sm)) {
            Text(
                terminal.label, style = MaterialTheme.typography.bodyLarge,
                color = if (selected) colors.primary else colors.textPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (details.isNotEmpty()) Text(
                details.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (status != null) {
                val outcome = stringResource(if (status.state == "error") R.string.herdr_core_failed else herdrAgentStatusLabel(status.state))
                val activity = listOfNotNull(outcome, status.app, status.message, status.title ?: terminal.title).distinct()
                Text(
                    activity.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                    color = if (attention) colors.statusDisconnected else colors.textSecondary,
                    maxLines = if (inbox) 3 else 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(enabled = enabled, onClick = onPin, modifier = Modifier.size(NovaSizes.minimumTouchTarget)) {
            Icon(
                if (pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                stringResource(if (pinned) R.string.herdr_core_unpin else R.string.herdr_core_pin, terminal.pinLabel()),
                modifier = Modifier.size(20.dp), tint = if (pinned) colors.primary else colors.textSecondary,
            )
        }
    }
}

@Composable
private fun CoreCreationDialog(host: String, inventory: HerdrCoreInventory, defaults: HerdrCoreCreation,
    onDismiss: () -> Unit, onCreate: (HerdrCoreCreation) -> Unit) {
    var name by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf(defaults.cwd.orEmpty()) }
    val creation = defaults.copy(name = name.takeIf { it.isNotEmpty() }, cwd = folder.takeIf { it.isNotEmpty() })
    val valid = inventory.selection(null, creation = creation) != null
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.herdr_core_new)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.herdr_core_confirm, host))
                defaults.spaceId?.let { id ->
                    Text(stringResource(R.string.herdr_core_space_destination,
                        inventory.spaces.firstOrNull { it.machine == null && it.id == id }?.name ?: id))
                }
                OutlinedTextField(name, { name = it.take(33) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    label = { Text(stringResource(R.string.herdr_core_name)) })
                OutlinedTextField(folder, { folder = it.take(4096) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    label = { Text(stringResource(R.string.herdr_core_directory)) })
                Text(stringResource(R.string.herdr_core_creation_help), style = MaterialTheme.typography.bodySmall,
                    color = if (valid) NovaTheme.colors.textSecondary else MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { NovaPrimaryButton(onClick = { onCreate(creation) }, enabled = valid) {
            Text(stringResource(R.string.herdr_core_create))
        } },
        dismissButton = { NovaSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } })
}
