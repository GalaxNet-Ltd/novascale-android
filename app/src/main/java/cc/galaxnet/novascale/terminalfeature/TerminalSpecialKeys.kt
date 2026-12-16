// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import cc.galaxnet.novascale.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
internal fun terminalKeyDescription(key: String) = when (key) {
    "PgUp" -> stringResource(R.string.terminal_page_up)
    "PgDn" -> stringResource(R.string.terminal_page_down)
    "Home" -> stringResource(R.string.terminal_home_key)
    "End" -> stringResource(R.string.terminal_end_key)
    "Del" -> stringResource(R.string.terminal_forward_delete)
    else -> key
}

@Composable
internal fun TerminalSpecialKeys(
    colors: TerminalChromeColors,
    keys: List<String>,
    editing: Boolean,
    onEdit: () -> Unit,
    onDone: () -> Unit,
    onKeyOrder: (List<String>) -> Unit,
    onKey: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var selectedKey by remember(editing, keys) { mutableStateOf<String?>(null) }
    var dragging by remember(editing, keys) { mutableStateOf<String?>(null) }
    var pointer by remember { mutableStateOf(Offset.Zero) }
    val earlier = stringResource(R.string.terminal_key_earlier)
    val later = stringResource(R.string.terminal_key_later)
    val density = LocalDensity.current
    val minWidth = with(density) { maxOf(48.dp, 14.sp.toDp() * 2.5f + 10.dp) }
    val edge = with(density) { 30.dp.toPx() }
    val title = stringResource(R.string.terminal_special_keys)
    val latestOrder by rememberUpdatedState(onKeyOrder)

    fun move(from: Int, to: Int) {
        selectedKey = null
        val next = keys.moveTerminalKey(from, to)
        if (next !== keys) latestOrder(next)
    }

    // Keep the drag on the grid itself so recycling the original cell cannot cancel a long move.
    LaunchedEffect(dragging) {
        if (dragging == null) return@LaunchedEffect
        while (isActive) {
            val height = grid.layoutInfo.viewportSize.height
            val step = when {
                pointer.y < edge -> -edge / 4
                pointer.y > height - edge -> edge / 4
                else -> 0f
            }
            if (step != 0f) grid.scrollBy(step)
            delay(16)
        }
    }

    Column(modifier.fillMaxWidth().padding(horizontal = 8.dp).semantics { paneTitle = title }) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (editing) stringResource(R.string.terminal_key_move_hint) else title,
                Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
                color = colors.foreground, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.SansSerif, fontSize = 14.sp,
                lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (editing) {
                KeyPanelAction(colors, stringResource(R.string.terminal_key_reset)) {
                    selectedKey = null
                    onKeyOrder(DefaultTerminalKeys)
                    scope.launch { grid.scrollToItem(0) }
                }
                KeyPanelAction(colors, stringResource(R.string.action_done), onDone)
            } else {
                KeyPanelAction(colors, stringResource(R.string.terminal_key_reorder), onEdit)
            }
        }

        Box(Modifier.weight(1f)) {
            val target = if (dragging == null) null else grid.keyAt(pointer)
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minWidth),
                state = grid,
                contentPadding = PaddingValues(bottom = 6.dp),
                modifier = Modifier.fillMaxSize().pointerInput(editing, keys) {
                    if (!editing) return@pointerInput
                    detectDragGesturesAfterLongPress(
                        onDragStart = { point ->
                            selectedKey = null
                            pointer = point
                            dragging = grid.keyAt(point)?.let(keys::getOrNull)
                        },
                        onDrag = { change, _ -> pointer = change.position },
                        onDragCancel = { dragging = null },
                        onDragEnd = {
                            val from = keys.indexOf(dragging)
                            grid.keyAt(pointer)?.let { move(from, it) }
                            dragging = null
                        },
                    )
                },
            ) {
                itemsIndexed(keys, key = { _, key -> key }) { index, key ->
                    val selected = key == selectedKey || key == dragging
                    val description = terminalKeyDescription(key)
                    val actions = if (!editing) emptyList() else buildList {
                        if (index > 0) add(CustomAccessibilityAction(earlier) { move(index, index - 1); true })
                        if (index < keys.lastIndex) add(CustomAccessibilityAction(later) { move(index, index + 1); true })
                    }
                    Box(
                        Modifier.heightIn(min = 48.dp)
                            .semantics {
                                contentDescription = description
                                this.selected = selected
                                customActions = actions
                            }
                            .clickable(role = Role.Button) {
                                when {
                                    !editing -> onKey(key)
                                    selectedKey == null -> selectedKey = key
                                    else -> move(keys.indexOf(selectedKey), index)
                                }
                            }.padding(2.dp),
                    ) {
                        KeyFace(colors, key, selected, index == target, Modifier.fillMaxWidth())
                    }
                }
            }
            dragging?.let { key ->
                KeyFace(colors, key, true, false, Modifier.offset {
                    pointer.round() - IntOffset(minWidth.roundToPx() / 2, 64.dp.roundToPx())
                }.width(minWidth).clearAndSetSemantics {})
            }
        }
    }
}

private fun LazyGridState.keyAt(point: Offset): Int? = layoutInfo.visibleItemsInfo.firstOrNull {
    point.x >= it.offset.x && point.x < it.offset.x + it.size.width &&
        point.y >= it.offset.y && point.y < it.offset.y + it.size.height
}?.index

@Composable
private fun KeyFace(colors: TerminalChromeColors, key: String, selected: Boolean, target: Boolean, modifier: Modifier) {
    Surface(modifier.heightIn(min = 44.dp), shape = MaterialTheme.shapes.small,
        color = when {
            selected -> colors.foreground
            target -> colors.foreground.copy(alpha = 0.22f)
            else -> colors.terminalBackground
        },
        border = BorderStroke(1.dp, if (target) colors.foreground else colors.border),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(key, color = if (selected) colors.terminalBackground else colors.foreground,
                fontFamily = FontFamily.Monospace, fontSize = 14.sp, maxLines = 1)
        }
    }
}

@Composable
private fun KeyPanelAction(colors: TerminalChromeColors, label: String, onClick: () -> Unit) {
    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center) {
        Text(label, fontSize = 14.sp, fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium,
            color = colors.foreground, maxLines = 1)
    }
}
