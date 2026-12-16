// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TerminalFindResult
import cc.galaxnet.novascale.nativecore.NativeCore
import cc.galaxnet.novascale.terminal.NovaTerminalView
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.selects.select

private val findOwners = AtomicLong()
private const val OLDER = 1
private const val NEWER = -1

/** Owned by one visible terminal. The query is deliberately absent from saved state and session metadata. */
@Stable
internal class TerminalFind {
    var active by mutableStateOf(false)
        private set
    var result by mutableStateOf<TerminalFindResult?>(null)
    private var restoreFocus = false
    private var restoreKeyboard = false

    fun open(view: NovaTerminalView?, imeVisible: Boolean) {
        if (active || view == null) return
        restoreFocus = view.hasFocus()
        restoreKeyboard = imeVisible
        view.setFindMode(true, null, null)
        active = true
    }

    fun close(view: NovaTerminalView?) {
        active = false
        result = null
        view?.setFindMode(false, null, null)
        if (restoreFocus || restoreKeyboard) view?.requestTerminalInput(restoreKeyboard)
    }
}

@Composable
internal fun TerminalFindItem(screenOnly: Boolean, enabled: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(if (screenOnly) R.string.terminal_find_screen else R.string.terminal_find)) },
        leadingIcon = { Icon(Icons.Outlined.Search, null) },
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
internal fun TerminalFindBar(
    find: TerminalFind,
    colors: TerminalChromeColors,
    sessionId: Long?,
    epoch: Long?,
    frameRevision: Long,
    screenOnly: Boolean = false,
    onClose: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val frames = remember { Channel<Unit>(Channel.CONFLATED) }
    val steps = remember { Channel<Int>(8) }
    val currentFrame by rememberUpdatedState(frameRevision)
    val close = { keyboard?.hide(); onClose() }
    fun escape(key: KeyEvent): Boolean {
        if (key.keyCode != KeyEvent.KEYCODE_ESCAPE) return false
        if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) close()
        return true
    }
    BackHandler(onBack = close)
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(frameRevision) { frames.trySend(Unit) }

    // Each pass yields the terminal mutex. Coalesce redraws separately so that a
    // stream of incoming frames cannot starve a query or swallow a navigation tap.
    LaunchedEffect(sessionId, epoch) {
        find.result = null
        if (sessionId == null || epoch == null) return@LaunchedEffect
        val owner = findOwners.incrementAndGet()
        suspend fun search(text: String, direction: Int): ByteArray = withContext(Dispatchers.IO) {
            NativeCore.nativeTerminalSearch(sessionId, epoch, owner, text, direction)
        }
        try {
            snapshotFlow { query }.collectLatest { text ->
                while (steps.tryReceive().isSuccess) { /* discard taps for the previous query */ }
                if (text.isEmpty()) {
                    search("", 0)
                    return@collectLatest
                }
                delay(120)
                var direction = 0
                while (isActive) {
                    var packet = search(text, direction)
                    while (TerminalFindResult.pending(packet)) {
                        delay(16)
                        packet = search(text, direction)
                    }
                    if (query != text) return@collectLatest
                    val next = TerminalFindResult.parse(packet)
                    find.result = next
                    failed = next == null
                    if (next == null) return@collectLatest
                    do {
                        direction = select {
                            steps.onReceive { it }
                            frames.onReceive { 0 }
                        }
                    } while (direction == 0 && currentFrame == next.frameRevision)
                    if (direction == 0) delay(48)
                }
            }
        } finally {
            withContext(NonCancellable) { search("", 0) }
        }
    }

    val result = find.result
    val canStep = result != null && result.total > 0
    fun step(direction: Int) { if (canStep) steps.trySend(direction) }
    val hint = stringResource(if (screenOnly) R.string.terminal_find_screen else R.string.terminal_find)
    val status = when {
        query.isEmpty() -> ""
        failed -> stringResource(R.string.terminal_find_failed)
        result == null -> "…"
        result.total == 0 -> stringResource(R.string.browser_find_none)
        else -> "${result.position}/${result.total}"
    }
    Surface(color = colors.background, contentColor = colors.foreground) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 12.dp, end = 4.dp)
                // Android keyboards can consume Escape before regular view key dispatch.
                .onPreInterceptKeyBeforeSoftKeyboard { escape(it.nativeKeyEvent) }
                .onPreviewKeyEvent {
                    val key = it.nativeKeyEvent
                    when (key.keyCode) {
                        KeyEvent.KEYCODE_ESCAPE -> escape(key)
                        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_F3 -> {
                            if (key.action == KeyEvent.ACTION_DOWN) step(if (key.isShiftPressed) OLDER else NEWER)
                            true
                        }
                        else -> false
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).heightIn(min = 48.dp).background(colors.foreground.copy(alpha = 0.09f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = query,
                    onValueChange = { value ->
                        if (value.length <= 256 && value != query) {
                            query = value.replace("\r", "").replace("\n", "")
                            find.result = null
                            failed = false
                        }
                    },
                    modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = hint },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.foreground),
                    singleLine = true,
                    cursorBrush = SolidColor(colors.foreground),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { step(NEWER) }),
                    decorationBox = { field ->
                        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) Text(hint, color = colors.secondary, style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            field()
                        }
                    },
                )
                if (status.isNotEmpty()) {
                    val spoken = if (canStep) {
                        stringResource(R.string.browser_find_count, result.position, result.total)
                    } else status
                    Text(status, Modifier.padding(start = 4.dp).widthIn(max = 104.dp).clearAndSetSemantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = spoken
                    }, color = if (failed) colors.warning else colors.secondary, style = MaterialTheme.typography.labelSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton({ step(OLDER) }, enabled = canStep) {
                Icon(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.browser_find_previous),
                    tint = if (canStep) colors.foreground else colors.foreground.copy(alpha = 0.38f))
            }
            IconButton({ step(NEWER) }, enabled = canStep) {
                Icon(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.browser_find_next),
                    tint = if (canStep) colors.foreground else colors.foreground.copy(alpha = 0.38f))
            }
            IconButton(close) { Icon(Icons.Outlined.Close, stringResource(R.string.cd_close_search)) }
        }
    }
}
