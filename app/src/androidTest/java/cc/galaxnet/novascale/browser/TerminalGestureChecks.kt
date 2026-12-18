// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import cc.galaxnet.novascale.terminal.TerminalLink
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import cc.galaxnet.novascale.core.GhosttySnapshotParser
import cc.galaxnet.novascale.core.TerminalCellTextLayout
import cc.galaxnet.novascale.core.TerminalRenderSnapshot
import cc.galaxnet.novascale.core.TerminalRowSnapshot
import cc.galaxnet.novascale.nativecore.NativeCore
import cc.galaxnet.novascale.terminal.NovaTerminalView

/** Real Android gesture detectors and Canvas view, with captured SSH input bytes. */
internal object TerminalGestureChecks {
    fun run(instrumentation: Instrumentation, activity: Activity) {
        val probe = GhosttySnapshotParser.parse(NativeCore.nativeTerminalProbe())
        check(probe.accessibleText().contains("Ghostty")) { "Native mouse-mode snapshot probe failed" }
        val sent = mutableListOf<String>()
        var scrolled = 0
        lateinit var view: NovaTerminalView
        var down = SystemClock.uptimeMillis()
        fun event(action: Int, x: Float, y: Float, secondX: Float? = null, secondY: Float? = null) {
            val count = if (secondX == null) 1 else 2
            val pointers = Array(count) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val coords = Array(count) { i -> MotionEvent.PointerCoords().apply {
                this.x = if (i == 0) x else secondX!!; this.y = if (i == 0) y else secondY!!; pressure = 1f; size = 1f
            } }
            if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, pointers, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            view.onTouchEvent(e); e.recycle()
        }
        instrumentation.runOnMainSync {
            // Keep the synthetic grid fixed for the drag after the first tap.
            // A cold IME can otherwise resize it mid-gesture, which correctly
            // cancels the hold before the fixture sends its motion events.
            activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            view = NovaTerminalView(activity)
            activity.setContentView(view)
            view.layout(0, 0, 800, 600)
            view.submitSnapshot(TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = 4 or 16))
            view.setTerminalCallbacks(onInput = { sent += it.decodeToString() }, onResize = { _, _ -> }, onScroll = { scrolled += it })
        }
        val links = mutableListOf<TerminalLink>()
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            view.submitSnapshot(probe.copy(mouseFlags = 4 or 16))
            view.setTerminalCallbacks({ sent += it.decodeToString() }, null, onLink = { links += it })
            event(MotionEvent.ACTION_DOWN, 3f, 3f)
            event(MotionEvent.ACTION_UP, 3f, 3f)
        }
        SystemClock.sleep(400)
        instrumentation.runOnMainSync {
            val link = links.single()
            check(!link.direct && link.uri == "https://fixture.invalid/docs" && sent.isEmpty())
            checkNotNull(link.sendClick).invoke()
            check(sent == listOf("\u001b[<0;1;1M", "\u001b[<0;1;1m"))
            sent.clear()
            val node = view.createAccessibilityNodeInfo()
            val text = node.text as android.text.Spanned
            val targets = text.getSpans(0, text.length, android.text.style.ClickableSpan::class.java)
            check(targets.size == 1 && text.getSpanStart(targets[0]) == 0 && text.getSpanEnd(targets[0]) == 7)
            check(!text.contains("fixture.invalid"))
            val hover = NovaTerminalView::class.java.getDeclaredField("hover").apply { isAccessible = true }
            for (action in listOf(MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_EXIT)) {
                val now = SystemClock.uptimeMillis()
                val move = MotionEvent.obtain(now, now, action, 3f, 3f, 0)
                move.source = InputDevice.SOURCE_MOUSE
                view.dispatchGenericMotionEvent(move)
                move.recycle()
                if (action == MotionEvent.ACTION_HOVER_MOVE) check(hover.get(view) == 0..6)
                if (action == MotionEvent.ACTION_HOVER_EXIT) check(hover.get(view) == null)
            }
            fun mouse(button: Int, meta: Int) {
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
                    val coords = MotionEvent.PointerCoords().apply { x = 3f; y = 3f }
                    val e = MotionEvent.obtain(now, now, action, 1, arrayOf(props), arrayOf(coords), meta,
                        if (action == MotionEvent.ACTION_DOWN) button else 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
                    view.dispatchTouchEvent(e)
                    e.recycle()
                }
            }
            mouse(MotionEvent.BUTTON_PRIMARY, KeyEvent.META_CTRL_ON)
            mouse(MotionEvent.BUTTON_SECONDARY, 0)
            check(links.map { it.direct } == listOf(false, true, false) && sent.isEmpty())
            event(MotionEvent.ACTION_DOWN, 3f, 3f)
            event(MotionEvent.ACTION_UP, 3f, 3f)
            // An identical-looking new row must not receive either delayed action.
            view.submitSnapshot(GhosttySnapshotParser.parse(NativeCore.nativeTerminalProbe()).copy(mouseFlags = 4 or 16))
            checkNotNull(link.sendClick).invoke()
        }
        SystemClock.sleep(400)
        instrumentation.runOnMainSync {
            check(links.size == 3 && sent.isEmpty())
            view.submitSnapshot(TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = 4 or 16))
            view.setTerminalCallbacks(onInput = { sent += it.decodeToString() }, onResize = { _, _ -> }, onScroll = { scrolled += it })
        }
        // Input belongs to the settled viewport; the surface cancels gestures across a resize.
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            event(MotionEvent.ACTION_DOWN, 30f, 40f); event(MotionEvent.ACTION_UP, 30f, 40f)
        }
        SystemClock.sleep(400)
        instrumentation.runOnMainSync {
            check(sent.size == 2 && sent[0].startsWith("\u001b[<0;") && sent[0].endsWith("M") && sent[1].endsWith("m")) { "Tap did not emit a balanced SGR click: $sent" }
            sent.clear()
            event(MotionEvent.ACTION_DOWN, 30f, 40f)
            event(MotionEvent.ACTION_MOVE, 30f, 160f)
            event(MotionEvent.ACTION_UP, 30f, 160f)
            check(sent.isNotEmpty() && sent.all { it.startsWith("\u001b[<64;") }) { "Swipe must scroll, never select: $sent" }
            sent.clear()
            event(MotionEvent.ACTION_DOWN, 30f, 40f)
        }
        SystemClock.sleep(650)
        instrumentation.runOnMainSync {
            event(MotionEvent.ACTION_MOVE, 100f, 100f)
            event(MotionEvent.ACTION_MOVE, 160f, 140f)
            event(MotionEvent.ACTION_CANCEL, 160f, 140f)
            check(sent.first().startsWith("\u001b[<0;") && sent.any { it.startsWith("\u001b[<32;") } && sent.last().endsWith("m")) { "Drag/cancel failed: $sent" }
            sent.clear()
            event(MotionEvent.ACTION_DOWN, 30f, 40f)
            event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 30f, 40f, 130f, 40f)
            event(MotionEvent.ACTION_MOVE, 30f, 160f, 130f, 160f)
            event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 30f, 160f, 130f, 160f)
            event(MotionEvent.ACTION_UP, 30f, 160f)
            check(sent.first().startsWith("\u001b[<2;") && sent.last().startsWith("\u001b[<2;") && sent.last().endsWith("m")) { "Two-finger right-button hold/release failed: $sent" }
            check(scrolled == 0) { "Mouse mode changed local scrollback" }
            sent.clear()
            event(MotionEvent.ACTION_DOWN, 30f, 40f)
        }
        SystemClock.sleep(650)
        instrumentation.runOnMainSync {
            event(MotionEvent.ACTION_MOVE, 100f, 100f)
            sent.clear()
            view.submitSnapshot(TerminalRenderSnapshot(80, 24, emptyList()))
            event(MotionEvent.ACTION_UP, 100f, 100f)
            check(sent.isEmpty()) { "Mode reset leaked an old mouse release to the shell" }
            scrolled = 0
            event(MotionEvent.ACTION_DOWN, 30f, 40f)
            event(MotionEvent.ACTION_MOVE, 30f, 160f)
            event(MotionEvent.ACTION_UP, 30f, 160f)
            check(sent.isEmpty() && scrolled != 0) { "Normal shell must retain local scrolling" }
            sent.clear()
            view.requestFocus()
            view.copyRemoteText("copied from terminal\nsecond line")
            view.setOneShotModifiers(control = true, alt = true)
            check(view.pasteFromClipboard()) { "Clipboard paste returned empty" }
            check(sent.single() == "copied from terminal\rsecond line") { "Paste was modified by Ctrl/Alt" }
            sent.clear()
            view.submitSnapshot(TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = 256))
            check(view.pasteFromClipboard())
            check(sent.single() == "\u001b[200~copied from terminal\rsecond line\u001b[201~") { "Bracketed paste missing" }
            sent.clear()
            view.preferLocalTouchSelection = true
        }
        fun screen(word: String, status: String) = TerminalRenderSnapshot(20, 2,
            listOf(word, status).mapIndexed { index, text ->
                TerminalRowSnapshot(index, emptyList(), TerminalCellTextLayout.fromCells(text.padEnd(20).map { it.toString() }))
            }, mouseFlags = 4 or 16)
        fun holdWord() {
            instrumentation.runOnMainSync { event(MotionEvent.ACTION_DOWN, 3f, 3f) }
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 200)
            instrumentation.runOnMainSync { event(MotionEvent.ACTION_UP, 3f, 3f) }
        }
        instrumentation.runOnMainSync { view.submitSnapshot(screen("alpha beta", "idle")) }
        holdWord()
        instrumentation.runOnMainSync {
            view.submitSnapshot(screen("alpha beta", "busy"))
            check(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            check(clipboard.primaryClip?.getItemAt(0)?.text.toString() == "alpha")
            clipboard.clearPrimaryClip()
        }
        holdWord()
        instrumentation.runOnMainSync {
            view.submitSnapshot(screen("replaced", "busy"))
            check(!view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
            check(sent.isEmpty()) { "Selecting text sent a remote mouse event" }
            view.releaseTerminalInput()
        }
    }
}
