// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.setContent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import cc.galaxnet.novascale.R
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import cc.galaxnet.novascale.core.TerminalRenderSnapshot
import cc.galaxnet.novascale.terminal.NovaTerminalView
import cc.galaxnet.novascale.terminalfeature.TerminalAccessoryKeyboard
import cc.galaxnet.novascale.terminalfeature.DefaultTerminalKeys
import cc.galaxnet.novascale.terminalfeature.TerminalChromeColors
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow

/** Production Compose controls and Android input, using synthetic data and no SSH connection. */
internal object TerminalAccessoryChecks {
    fun run(test: Instrumentation, activity: ProxyTestActivity) {
        val accessibility = test.uiAutomation.serviceInfo
        accessibility.flags = accessibility.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        test.uiAutomation.serviceInfo = accessibility
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val modes = mutableIntStateOf(0)
        val tab = mutableIntStateOf(1)
        val order = mutableStateOf(DefaultTerminalKeys)
        var orderWrites = 0
        val pasteEnabled = mutableStateOf(false)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        lateinit var terminal: NovaTerminalView
        test.runOnMainSync {
            owner.registry.currentState = Lifecycle.State.RESUMED
            activity.configureNovaWindow()
            activity.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalDensity provides Density(density.density, 1.15f)) {
                    NovaScaleTheme(darkTheme = true) {
                        var control by remember(tab.intValue) { mutableStateOf(false) }
                        var alt by remember(tab.intValue) { mutableStateOf(false) }
                        var shift by remember(tab.intValue) { mutableStateOf(false) }
                        val snapshot = TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = modes.intValue)
                        Column(Modifier.width(339.dp).fillMaxHeight().systemBarsPadding()) {
                            AndroidView(factory = { context ->
                                NovaTerminalView(context).also { terminal = it }
                            }, update = { view ->
                                view.hardwareKeyboardConnected = false
                                view.setOneShotModifiers(control, alt, shift)
                                view.setTerminalCallbacks(onInput = { sent += it.decodeToString() }, onResize = null,
                                    onModifiersConsumed = { control = false; alt = false; shift = false })
                                view.submitSnapshot(snapshot)
                            }, modifier = Modifier.weight(1f).fillMaxWidth())
                            key(tab.intValue) {
                                TerminalAccessoryKeyboard(
                                    colors = TerminalChromeColors(Color(0xFF10151B), Color.Black, Color.White,
                                        Color.LightGray, Color.Gray, Color.Cyan, Color.Green, Color.Red),
                                    controlActive = control, altActive = alt, shiftActive = shift,
                                    bracketedPasteEnabled = pasteEnabled.value, keyboardFlags = snapshot.keyboardEnhancementFlags,
                                    onDetach = {}, onCloseSession = {},
                                    onModifiersChanged = { c, a, s ->
                                        control = c; alt = a; shift = s
                                        terminal.setOneShotModifiers(c, a, s)
                                    },
                                    keyOrder = order.value, onKeyOrder = { orderWrites++; order.value = it },
                                    onShowKeyboard = { terminal.requestTerminalInput(true) },
                                    onSend = { terminal.sendAccessoryInput(it) }, onPaste = {},
                                    onKeepTerminalFocus = { terminal.requestTerminalInput(showSoftwareKeyboard = false) },
                                    onCollapseInput = { terminal.releaseTerminalInput() },
                                )
                            }
                        }
                    }
                }
            }
        }
        test.waitForIdleSync()

        fun find(node: AccessibilityNodeInfo?, label: String, below: Int = -1): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) {
                val rect = Rect().also(node::getBoundsInScreen)
                if (!rect.isEmpty && rect.centerY() > below) return node
            }
            for (i in 0 until node.childCount) find(node.getChild(i), label, below)?.let { return it }
            return null
        }
        fun localized(label: String): String = when (label) {
            "Shift" -> activity.getString(R.string.terminal_shift)
            "Arrow navigation" -> activity.getString(R.string.terminal_navigation)
            "Left arrow" -> activity.getString(R.string.terminal_arrow_left)
            "Insert newline (requires bracketed paste)" -> activity.getString(R.string.terminal_insert_newline)
            else -> label
        }
        fun bounds(label: String, below: Int = -1): Rect {
            val target = localized(label)
            repeat(40) {
                (find(test.uiAutomation.focusedApplicationRoot(), target, below) ?: test.uiAutomation.windows.firstNotNullOfOrNull { find(it.root, target, below) })?.let { node ->
                    return Rect().also(node::getBoundsInScreen)
                }
                SystemClock.sleep(100)
            }
            test.uiAutomation.takeScreenshot()?.let { bitmap ->
                java.io.File(activity.cacheDir, "terminal-accessory-failure.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
            error("Missing accessory control: $label below $below")
        }
        var downTime = 0L
        fun pointer(action: Int, x: Float, y: Float) {
            if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            test.sendPointerSync(event)
            event.recycle()
        }
        fun click(label: String, below: Int = -1) {
            val rect = bounds(label, below)
            pointer(MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY())
            pointer(MotionEvent.ACTION_UP, rect.exactCenterX(), rect.exactCenterY())
            test.waitForIdleSync()
        }
        fun settle() { test.waitForIdleSync(); SystemClock.sleep(150) }

        // Wait for the accessibility tree to replace the preceding Canvas fixture.
        bounds("Shift")
        settle()
        // The complete primary row must fit on the S24's 339 dp viewport at 1.15 font scale.
        val primary = listOf("Esc", "Ctl", "Alt", "Tab", "Arrow navigation", activity.getString(R.string.cd_paste))
        val primaryBounds = primary.map(::bounds)
        val end = bounds(activity.getString(R.string.cd_hide_keyboard)).right
        check(primaryBounds.all { it.left >= 0 && it.right <= end + 2 }) { "Primary keys overflow the compact viewport: $primaryBounds vs $end" }
        val density = activity.resources.displayMetrics.density
        val detach = bounds(activity.getString(R.string.cd_detach_terminal))
        val paste = bounds(activity.getString(R.string.cd_paste))
        check(detach.exactCenterX() <= 24 * density && end - paste.exactCenterX() <= 24 * density) {
            "Primary row leaves unused space at its outer edges"
        }
        // Accessibility may expand a 36 dp key to a 48 dp hit target. Compare row centers.
        val rowSpacing = bounds("Shift").exactCenterY() - bounds("Esc").exactCenterY()
        check(rowSpacing <= 42 * activity.resources.displayMetrics.density) { "Accessory rows are too far apart: $rowSpacing" }
        // Fixed input keys are accessible while symbols scroll. Newline must fail closed.
        val initialNewline = find(test.uiAutomation.rootInActiveWindow, localized("Insert newline (requires bracketed paste)"))
        test.uiAutomation.takeScreenshot()?.let { bitmap ->
            java.io.File(activity.cacheDir, "terminal-accessory-initial.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        check(initialNewline?.isEnabled == false) { "Newline must start disabled" }
        click("Shift"); click("Tab")
        check(sent.toList() == listOf("\u001b[Z")) { "Legacy Shift+Tab: $sent" }
        sent.clear()
        // Xterm modifyOtherKeys mode 2 spans the accessory, IME and hardware paths.
        test.runOnMainSync { modes.intValue = 1 shl 15 }
        settle()
        click("Shift"); click("Tab")
        click("Shift")
        test.runOnMainSync {
            val input = terminal.onCreateInputConnection(EditorInfo())
            input.performEditorAction(EditorInfo.IME_ACTION_NONE)
            input.performEditorAction(EditorInfo.IME_ACTION_NONE)
            terminal.onKeyDown(KeyEvent.KEYCODE_ENTER,
                KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_CTRL_ON))
        }
        check(sent.toList() == listOf("\u001b[27;2;9~", "\u001b[27;2;13~", "\r", "\u001b[27;5;13~")) {
            "Xterm modified keys or one-shot consumption failed"
        }
        sent.clear()
        test.runOnMainSync { modes.intValue = 1 shl 9 }
        settle()
        click("Shift"); click("Tab")
        check(sent.toList() == listOf("\u001b[9;2u")) { "Enhanced Shift+Tab: $sent" }
        sent.clear()
        test.runOnMainSync { pasteEnabled.value = true }
        settle()
        click("Insert newline (requires bracketed paste)")
        check(sent.single() == "\u001b[200~\n\u001b[201~") { "Newline submitted the prompt" }
        sent.clear()

        // Tap offers discrete arrows without submitting a navigation key itself.
        click("Arrow navigation")
        check(sent.isEmpty())
        click("Left arrow")
        check(sent.single() == "\u001b[D")
        sent.clear()

        val pad = bounds("Arrow navigation")
        val x = pad.exactCenterX(); val y = pad.exactCenterY()
        val travel = 28f * activity.resources.displayMetrics.density
        click("Shift")
        pointer(MotionEvent.ACTION_DOWN, x, y)
        pointer(MotionEvent.ACTION_MOVE, x + travel, y)
        SystemClock.sleep(200)
        check(sent.single() == "\u001b[1;2C") { "Drag ignored Shift or repeated too early: $sent" }
        SystemClock.sleep(650)
        check(sent.size >= 2 && sent.drop(1).all { it == "\u001b[C" }) { "Drag repeat/one-shot state: $sent" }
        pointer(MotionEvent.ACTION_MOVE, x, y - travel)
        SystemClock.sleep(100)
        check(sent.last() == "\u001b[A") { "Drag did not change direction: $sent" }
        pointer(MotionEvent.ACTION_MOVE, x, y)
        val centeredCount = sent.size
        SystemClock.sleep(750)
        check(sent.size == centeredCount) { "Center dead zone kept repeating" }
        pointer(MotionEvent.ACTION_UP, x, y)
        settle()
        check(sent.size == centeredCount) { "Drag release generated a tap or key" }
        sent.clear()

        // Cancellation and tab disposal must stop repeat jobs.
        pointer(MotionEvent.ACTION_DOWN, x, y)
        pointer(MotionEvent.ACTION_MOVE, x - travel, y)
        pointer(MotionEvent.ACTION_CANCEL, x - travel, y)
        val canceledCount = sent.size
        SystemClock.sleep(750)
        check(sent.size == canceledCount) { "Canceled gesture kept repeating" }
        sent.clear()
        pointer(MotionEvent.ACTION_DOWN, x, y)
        pointer(MotionEvent.ACTION_MOVE, x, y + travel)
        test.runOnMainSync { tab.intValue++ }
        settle()
        val oldTabCount = sent.size
        SystemClock.sleep(750)
        pointer(MotionEvent.ACTION_UP, x, y + travel)
        check(sent.size == oldTabCount) { "Old tab leaked repeat input" }
        sent.clear()

        pointer(MotionEvent.ACTION_DOWN, x, y)
        pointer(MotionEvent.ACTION_MOVE, x + travel, y)
        settle()
        val backgroundCount = sent.size
        test.runOnMainSync { owner.registry.currentState = Lifecycle.State.CREATED }
        SystemClock.sleep(750)
        check(sent.size == backgroundCount) { "Suspended lifecycle kept repeating" }
        test.runOnMainSync { owner.registry.currentState = Lifecycle.State.RESUMED }
        settle()
        pointer(MotionEvent.ACTION_UP, x + travel, y)
        sent.clear()

        // One-shot Shift reaches IME text, editor actions and hardware navigation too.
        test.runOnMainSync {
            val input = terminal.onCreateInputConnection(EditorInfo())
            terminal.setOneShotModifiers(false, false, true)
            input.commitText("abc", 1)
            input.commitText("d", 1)
            terminal.setOneShotModifiers(false, false, true)
            input.performEditorAction(EditorInfo.IME_ACTION_NONE)
            terminal.setOneShotModifiers(false, false, true)
            terminal.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            terminal.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        }
        check(sent.toList() == listOf("Abc", "d", "\u001b[13;2u", "\u001b[1;2D", "\u001b[D")) { "Android input modifier paths: $sent" }
        sent.clear()

        fun waitIme(visible: Boolean) {
            repeat(60) {
                var matched = false
                test.runOnMainSync {
                    matched = ViewCompat.getRootWindowInsets(activity.window.decorView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == visible
                }
                if (matched) { SystemClock.sleep(350); settle(); return }
                SystemClock.sleep(100)
            }
            error("IME visibility did not reach $visible")
        }
        fun hold(label: String) {
            val r = bounds(label)
            pointer(MotionEvent.ACTION_DOWN, r.exactCenterX(), r.exactCenterY())
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout() + 250L)
            pointer(MotionEvent.ACTION_UP, r.exactCenterX(), r.exactCenterY())
            settle()
        }
        fun capture(name: String) {
            test.uiAutomation.takeScreenshot()?.let { bitmap ->
                java.io.File(activity.cacheDir, "terminal-accessory-$name.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
        }
        val keys = activity.getString(R.string.terminal_special_keys)
        val reorder = activity.getString(R.string.terminal_key_reorder)
        val hide = activity.getString(R.string.cd_hide_keyboard)
        val show = activity.getString(R.string.terminal_show_keyboard)
        val enter = activity.getString(R.string.terminal_enter_key)

        // A normal punctuation tap must finish pending text once, before the key.
        test.runOnMainSync { modes.intValue = 0 }
        settle()
        lateinit var oldInput: android.view.inputmethod.InputConnection
        test.runOnMainSync {
            oldInput = terminal.onCreateInputConnection(EditorInfo())
            oldInput.setComposingText("你好", 1)
        }
        click("/")
        test.runOnMainSync { check(!oldInput.commitText("你好", 1)) }
        check(sent.toList() == listOf("你好/")) { "Composing word and accessory tap were not atomic" }
        sent.clear()

        // The grid takes the IME's space and preserves both the editor and one-shot modifiers.
        test.runOnMainSync { terminal.requestTerminalInput(true) }
        waitIme(true)
        val beforeGrid = terminal.height
        click("Ctl")
        click(keys)
        waitIme(false)
        check(terminal.isFocused && kotlin.math.abs(terminal.height - beforeGrid) <= 3 * density) {
            "Grid changed viewport or editor focus: $beforeGrid -> ${terminal.height}"
        }
        capture("grid")
        click("_", bounds(reorder).centerY())
        waitIme(true)
        check(sent.single() == "\u001f" && terminal.isFocused)
        sent.clear()
        click("/")
        check(sent.single() == "/")
        sent.clear()

        click(keys)
        waitIme(false)
        val gridTop = bounds(reorder).bottom
        fun keyGrid(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isScrollable && Rect().also(node::getBoundsInScreen).centerY() > gridTop) return node
            return (0 until node.childCount).firstNotNullOfOrNull { keyGrid(node.getChild(it)) }
        }
        for (attempt in 1..6) {
            val root = test.uiAutomation.focusedApplicationRoot()
            if (find(root, "^", gridTop) != null) break
            check(keyGrid(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) {
                "Cannot scroll the special key grid"
            }
            SystemClock.sleep(460)
        }
        capture("navigation")
        click("^", gridTop)
        waitIme(true)
        check(sent.single() == "^")
        sent.clear()
        click(keys)
        waitIme(false)
        click(reorder)
        val header = bounds(activity.getString(R.string.action_done))
        fun cell(key: String) = bounds(key, header.centerY())
        fun beginDrag(key: String) {
            val source = cell(key)
            pointer(MotionEvent.ACTION_DOWN, source.exactCenterX(), source.exactCenterY())
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout() + 100L)
            // Wait for the source to become a gap before sending a large motion.
            // Otherwise a busy emulator can interpret the move as a swipe.
            repeat(20) {
                val root = test.uiAutomation.focusedApplicationRoot()
                if (find(root, activity.getString(R.string.action_done)) != null &&
                    find(root, key, header.centerY()) == null) return
                SystemClock.sleep(50)
            }
            error("Key was not picked up: $key")
        }
        fun dragTo(action: Int, x: Float, y: Float) {
            pointer(action, x, y)
            // A finger held in the edge region keeps the scroll animation active.
            if (action != MotionEvent.ACTION_MOVE) test.waitForIdleSync()
            SystemClock.sleep(250)
        }
        val slash = cell("/")
        val dash = cell("-")
        val bar = cell("|")
        val rowY = slash.exactCenterY()
        // Drag right into the gap between _ and |. Neighbors move before the finger lifts.
        beginDrag("/")
        dragTo(MotionEvent.ACTION_MOVE, bar.left + density, rowY)
        capture("insert")
        check(cell("-").centerX() == slash.centerX() && cell("_").centerX() == dash.centerX())
        check(cell("|").centerX() == bar.centerX() && orderWrites == 0 && sent.isEmpty())
        dragTo(MotionEvent.ACTION_UP, bar.left + density, rowY)
        check(order.value.take(5) == listOf("-", "_", "/", "|", "~") && orderWrites == 1)
        capture("moved")

        // Drag back from the other side. A canceled preview must restore the original positions.
        val gapX = cell("-").right - density
        beginDrag("~")
        dragTo(MotionEvent.ACTION_MOVE, gapX, rowY)
        check(cell("_").centerX() > dash.centerX())
        dragTo(MotionEvent.ACTION_CANCEL, gapX, rowY)
        check(cell("_").centerX() == dash.centerX() && orderWrites == 1)
        beginDrag("~")
        dragTo(MotionEvent.ACTION_MOVE, gapX, rowY)
        dragTo(MotionEvent.ACTION_UP, gapX, rowY)
        check(order.value.take(5) == listOf("-", "~", "_", "/", "|") && orderWrites == 2)

        beginDrag("_")
        dragTo(MotionEvent.ACTION_MOVE, slash.exactCenterX(), rowY)
        dragTo(MotionEvent.ACTION_UP, slash.exactCenterX(), rowY)
        check(order.value.take(5) == listOf("_", "-", "~", "/", "|") && orderWrites == 3)
        click(activity.getString(R.string.action_done))
        waitIme(true)
        check(bounds("_").centerX() < bounds("/").centerX() && sent.isEmpty())
        click(keys)
        waitIme(false)
        click(reorder)
        settle()
        // Cross several rows without lifting. The empty tail of the last row accepts the key.
        val beforeScroll = order.value
        val scrollable = checkNotNull(keyGrid(test.uiAutomation.focusedApplicationRoot()))
        val viewport = Rect().also(scrollable::getBoundsInScreen)
        val endX = viewport.right - 12 * density
        val endY = viewport.bottom - 16 * density
        beginDrag("_")
        dragTo(MotionEvent.ACTION_MOVE, endX, endY)
        cell("^")
        SystemClock.sleep(220)
        capture("end")
        check(orderWrites == 3 && sent.isEmpty())
        dragTo(MotionEvent.ACTION_UP, endX, endY)
        check(order.value == beforeScroll.drop(1) + "_" && orderWrites == 4) { "Edge drag missed the final position" }
        click(activity.getString(R.string.terminal_key_reset))
        settle()
        check(order.value == DefaultTerminalKeys && sent.isEmpty())
        click("/", header.centerY())
        click("_", header.centerY())
        settle()
        check(order.value.take(4) == listOf("-", "_", "/", "|") && sent.isEmpty())
        click(activity.getString(R.string.terminal_key_reset))
        settle()
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitIme(true)
        check(sent.isEmpty())

        // Holding consumes the eventual up event. Quick Enter is a real Return.
        hold(hide)
        waitIme(false)
        capture("quick")
        click("2")
        click(activity.getString(R.string.terminal_arrow_down))
        click(enter)
        check(sent.toList() == listOf("2", "\u001b[B", "\r"))
        sent.clear()
        click(show)
        waitIme(true)
        hold(hide)
        waitIme(false)
        hold(show)
        check(!terminal.isFocused && sent.isEmpty())

        // Switch tabs during the grid tap. No callback from the old presentation may run.
        click(keys)
        settle()
        val target = bounds("_", bounds(reorder).centerY())
        pointer(MotionEvent.ACTION_DOWN, target.exactCenterX(), target.exactCenterY())
        test.runOnMainSync { tab.intValue++ }
        settle()
        pointer(MotionEvent.ACTION_UP, target.exactCenterX(), target.exactCenterY())
        settle()
        check(sent.isEmpty() && find(test.uiAutomation.rootInActiveWindow, reorder) == null)

        test.runOnMainSync { modes.intValue = 1 shl 16 }
        settle()
        click("Arrow navigation")
        click("Left arrow")
        test.runOnMainSync {
            terminal.onKeyDown(KeyEvent.KEYCODE_MOVE_HOME, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_HOME))
        }
        check(sent.toList() == listOf("\u001bOD", "\u001bOH"))
        capture("check")
    }
}
