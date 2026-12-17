// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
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

private class KeyDrag(val from: Int, val start: Offset) {
    var pointer by mutableStateOf(start)
    var gap by mutableIntStateOf(from)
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
    val haptics = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Keep a completed move visible while DataStore publishes the new order.
    var order by remember(editing, keys) { mutableStateOf(keys) }
    var selectedKey by remember(editing, keys) { mutableStateOf<String?>(null) }
    var drag by remember(editing, keys, rtl) { mutableStateOf<KeyDrag?>(null) }
    val preview = drag?.let { order.moveTerminalKey(it.from, it.gap) } ?: order
    val earlier = stringResource(R.string.terminal_key_earlier)
    val later = stringResource(R.string.terminal_key_later)
    val density = LocalDensity.current
    val minWidth = with(density) { maxOf(48.dp, 14.sp.toDp() * 2.5f + 10.dp) }
    val edge = with(density) { 30.dp.toPx() }
    val title = stringResource(R.string.terminal_special_keys)
    val latestOrder by rememberUpdatedState(onKeyOrder)

    fun move(from: Int, to: Int) {
        selectedKey = null
        val next = order.moveTerminalKey(from, to)
        if (next !== order) {
            order = next
            latestOrder(next)
        }
    }

    fun finishDrag(drop: Boolean) {
        val active = drag ?: return
        drag = null
        if (drop && grid.keyAt(active.pointer, includeTail = true) != null) {
            move(active.from, active.gap)
        } else if (active.gap != active.from) {
            grid.requestScrollToItem(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
        }
    }

    // Keep the drag on the grid itself so recycling the original cell cannot cancel a long move.
    LaunchedEffect(drag) {
        val active = drag ?: return@LaunchedEffect
        while (isActive) {
            val height = grid.layoutInfo.viewportSize.height
            val step = when {
                active.pointer == active.start -> 0f
                active.pointer.y < edge -> -edge / 4
                active.pointer.y > height - edge -> edge / 4
                else -> 0f
            }
            if (step != 0f && grid.scrollBy(step) != 0f) grid.updateGap(active, rtl)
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
                    drag = null
                    selectedKey = null
                    order = DefaultTerminalKeys
                    onKeyOrder(DefaultTerminalKeys)
                    scope.launch { grid.scrollToItem(0) }
                }
                KeyPanelAction(colors, stringResource(R.string.action_done), onDone)
            } else {
                KeyPanelAction(colors, stringResource(R.string.terminal_key_reorder), onEdit)
            }
        }

        Box(Modifier.weight(1f)) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minWidth),
                state = grid,
                // After pickup, vertical motion belongs to the drag. Only the
                // edge scroll above should move the viewport until release.
                userScrollEnabled = drag == null,
                contentPadding = PaddingValues(bottom = 6.dp),
                modifier = Modifier.fillMaxSize().pointerInput(editing, keys, rtl) {
                    if (!editing) return@pointerInput
                    detectDragGesturesAfterLongPress(
                        onDragStart = { point ->
                            val item = grid.keyAt(point) ?: return@detectDragGesturesAfterLongPress
                            selectedKey = null
                            drag = KeyDrag(item.index, point)
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        },
                        onDrag = { change, _ ->
                            drag?.let {
                                it.pointer = change.position
                                grid.updateGap(it, rtl)
                            }
                        },
                        onDragCancel = { finishDrag(drop = false) },
                        onDragEnd = { finishDrag(drop = true) },
                    )
                },
            ) {
                itemsIndexed(preview, key = { _, key -> key }) { index, key ->
                    if (index == drag?.gap) {
                        Surface(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(2.dp),
                            shape = MaterialTheme.shapes.small,
                            color = colors.accent.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, colors.accent),
                        ) {}
                        return@itemsIndexed
                    }
                    val selected = key == selectedKey
                    val description = terminalKeyDescription(key)
                    val actions = if (!editing || drag != null) emptyList() else buildList {
                        if (index > 0) add(CustomAccessibilityAction(earlier) { move(index, index - 1); true })
                        if (index < keys.lastIndex) add(CustomAccessibilityAction(later) { move(index, index + 1); true })
                    }
                    Box(
                        Modifier.animateItem(fadeInSpec = null, placementSpec = tween(140), fadeOutSpec = null)
                            .heightIn(min = 48.dp)
                            .semantics {
                                contentDescription = description
                                this.selected = selected
                                customActions = actions
                            }
                            .clickable(enabled = drag == null, role = Role.Button) {
                                when {
                                    !editing -> onKey(key)
                                    selectedKey == null -> selectedKey = key
                                    else -> move(order.indexOf(selectedKey), index)
                                }
                            }.padding(2.dp),
                    ) {
                        KeyFace(colors, key, selected, Modifier.fillMaxWidth())
                    }
                }
            }
            drag?.let { active ->
                KeyFace(colors, order[active.from], true, Modifier.offset {
                    val point = active.pointer.round()
                    val width = grid.layoutInfo.viewportSize.width
                    val keyWidth = minWidth.roundToPx()
                    val x = (if (rtl) width - point.x else point.x) - keyWidth / 2
                    IntOffset(x.coerceIn(0, (width - keyWidth).coerceAtLeast(0)), point.y - 64.dp.roundToPx())
                }.width(minWidth).clearAndSetSemantics {})
            }
        }
    }
}

private fun LazyGridState.keyAt(point: Offset, includeTail: Boolean = false): LazyGridItemInfo? {
    val layout = layoutInfo
    if (point.x < 0 || point.x >= layout.viewportSize.width || point.y < 0 || point.y >= layout.viewportSize.height) return null
    // The unused space on the last row accepts a drop at the end of the list.
    return layout.visibleItemsInfo.firstOrNull {
        point.y >= it.offset.y && point.y < it.offset.y + it.size.height &&
            ((point.x >= it.offset.x && point.x < it.offset.x + it.size.width) ||
                (includeTail && it.index == layout.totalItemsCount - 1))
    }
}

private fun LazyGridState.updateGap(drag: KeyDrag, rtl: Boolean) {
    val item = keyAt(drag.pointer, includeTail = true) ?: return
    val fraction = (drag.pointer.x - item.offset.x) / item.size.width
    val next = terminalKeyDropIndex(drag.gap, item.index, if (rtl) 1f - fraction else fraction)
    if (next == drag.gap) return
    // Otherwise the grid follows the first visible key when it moves to another row.
    if (firstVisibleItemIndex in minOf(drag.gap, next)..maxOf(drag.gap, next)) {
        requestScrollToItem(firstVisibleItemIndex, firstVisibleItemScrollOffset)
    }
    drag.gap = next
}

@Composable
private fun KeyFace(colors: TerminalChromeColors, key: String, selected: Boolean, modifier: Modifier) {
    Surface(modifier.heightIn(min = 44.dp), shape = MaterialTheme.shapes.small,
        color = if (selected) colors.foreground else colors.terminalBackground,
        border = BorderStroke(1.dp, colors.border),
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
