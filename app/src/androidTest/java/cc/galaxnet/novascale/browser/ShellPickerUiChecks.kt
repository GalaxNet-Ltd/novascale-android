// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.nativecore.ShellChoices
import cc.galaxnet.novascale.nativecore.ShellTarget
import cc.galaxnet.novascale.nativecore.ShellTool
import cc.galaxnet.novascale.terminalfeature.ShellSessionPicker
import cc.galaxnet.novascale.ui.NovaScaleTheme
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Exercise the real sheet with synthetic inventories. No access to a host or terminal. */
internal class ShellPickerUiChecks(private val test: Instrumentation, private val activity: ProxyTestActivity) {
    private val host = "Test host"
    private val herdr = activity.getString(R.string.shell_herdr_tui)
    private val newHerdr = activity.getString(R.string.shell_new, herdr)
    private val newTmux = activity.getString(R.string.shell_new, "tmux")
    private val plain = activity.getString(R.string.shell_plain)
    private val create = activity.getString(R.string.create)
    private val cancel = activity.getString(R.string.action_cancel)
    private val chosen = LinkedBlockingQueue<Pair<ShellTarget, Boolean>>()
    private val inventory = mutableStateOf(ShellChoices(mapOf(
        ShellTool.TMUX to listOf("shared") + List(511) { "work-$it" },
        ShellTool.HERDR to listOf("shared"),
    )))
    private val mounted = mutableStateOf(true)

    fun run() = test.uiAutomation.withInteractiveWindows {
        test.runOnMainSync {
            activity.setContent {
                val choices = inventory.value
                NovaScaleTheme(darkTheme = choices.failure != null) {
                    key(choices) {
                        val saved = rememberSaveableStateHolder()
                        if (mounted.value) saved.SaveableStateProvider("picker") {
                            ShellSessionPicker(host, choices) { target, creating ->
                                chosen.add(target to creating)
                                // On the final dismissal remove the prompt as the controller would.
                                if (choices.sessions.isEmpty()) mounted.value = false
                            }
                        }
                    }
                }
            }
        }
        checkTabs()
        checkCreation()
        checkSingleProvider()
        checkFallbacks()
    }

    private fun checkTabs() {
        visible(newTmux)
        visible("shared")
        visible(plain)
        visible(provider("tmux", 512))
        awaitLayout("shared")
        check(node(newHerdr) == null)
        checkNoHost()
        checkFooter(newTmux)
        checkSessionType("tmux", "shared")
        val list = checkNotNull(generateSequence(node("shared")) { it.parent }.firstOrNull { it.refresh() && it.isScrollable })
        val viewport = Rect().also(list::getBoundsInScreen)
        check(viewport.height() > 0 && viewport.height() <= 300 * density &&
            viewport.top >= bounds(provider("tmux", 512)).bottom && viewport.bottom <= actionBounds(plain).top) {
            "Long session list must fit between the provider tabs and the footer"
        }
        tap("shared")
        expect(ShellTarget(ShellTool.TMUX, "shared"))

        repeat(4) {
            val row = node("shared") ?: return@repeat
            val scroll = generateSequence(row) { it.parent }.firstOrNull { it.isScrollable }
            check(scroll?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true)
            Thread.sleep(350)
        }
        await("tmux list scroll") { node("shared") == null }
        visible(plain)
        visible(newTmux)
        checkFooter(newTmux)
        tapTab(herdr, 1)
        visible(newHerdr)
        checkWrapped("shared")
        checkFooter(newHerdr)
        checkSessionType(herdr, "shared")
        tap("shared")
        expect(ShellTarget(ShellTool.HERDR, "shared"))
        tapTab("tmux", 512)
        visible(newTmux)
        check(node("shared") == null) { "Lost the tmux list position" }
    }

    private fun checkCreation() {
        tap(newTmux)
        edit("shared")
        visible(activity.getString(R.string.shell_duplicate))
        checkNoHost()
        check(action(create)?.isEnabled != true)
        edit("x".repeat(300))
        visible(activity.getString(R.string.shell_tmux_name_hint))
        check(action(create)?.isEnabled != true) { "Truncated a paste into a valid session name" }
        edit("work 'one'")
        await("valid tmux name") { action(create)?.isEnabled == true }
        tap(cancel)
        tapTab(herdr, 1)
        tap(newHerdr)
        await("independent Herdr draft") { field() != null && action(create)?.isEnabled != true }
        checkNoHost()
        edit("build.1")
        await("valid Herdr name") { action(create)?.isEnabled == true }

        // Dispose and restore through Compose saved state without rotating the test device.
        test.runOnMainSync { mounted.value = false }
        await("picker disposal") { field() == null }
        test.runOnMainSync { mounted.value = true }
        await("saved Herdr name") { field()?.text?.contains("build.1") == true }
        checkNoHost()
        check(chosen.isEmpty()) { "Browsing, cancelling or restoring started a session" }
        tap(create)
        expect(ShellTarget(ShellTool.HERDR, "build.1"), creating = true)
    }

    private fun checkSingleProvider() {
        show(ShellChoices(mapOf(ShellTool.HERDR to listOf("build-42"))))
        val title = activity.getString(R.string.shell_provider_sessions, herdr)
        visible(title)
        visible(newHerdr)
        checkWrapped("build-42")
        checkNoHost()
        checkFooter(newHerdr)
        check(node(activity.getString(R.string.shell_choose)) == null && node(provider(herdr, 1)) == null && node(herdr) == null)
        val gap = (bounds("build-42").top - bounds(title).bottom) / density
        check(gap in 0f..48f) {
            "Expected the first session directly beneath the provider title, got a gap of $gap dp"
        }
        checkTouchTargets("build-42")
        checkKeyboardNavigation()
        tap("build-42")
        expect(ShellTarget(ShellTool.HERDR, "build-42"))
    }

    private fun checkFallbacks() {
        show(ShellChoices(mapOf(ShellTool.TMUX to emptyList(), ShellTool.HERDR to listOf("running"))))
        visible("running")
        tapTab("tmux", 0)
        checkWrapped(activity.getString(R.string.shell_empty, "tmux"))
        visible(newTmux)
        checkFooter(newTmux)
        tap(plain)
        expect(ShellTarget.plain)

        show(ShellChoices(mapOf(ShellTool.TMUX to listOf("work 'one'")), failure = "missing"))
        visible(activity.getString(R.string.shell_missing))
        val title = activity.getString(R.string.shell_provider_sessions, "tmux")
        visible(title)
        check(action(title) == null && node(provider("tmux", 1)) == null && node("tmux") == null) {
            "A single provider should be identified only in the heading"
        }
        tap("work 'one'")
        expect(ShellTarget(ShellTool.TMUX, "work 'one'"))

        show(ShellChoices(emptyMap()))
        checkWrapped(activity.getString(R.string.shell_unavailable))
        check(node(newTmux) == null && node(newHerdr) == null)
        check(chosen.isEmpty())
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        expect(ShellTarget.plain)
        // API 28 can retain the dismissed dialog's accessibility tree. Check
        // the Android window that actually receives the next key event.
        await("focus to return to the terminal window") {
            var focused = false
            test.runOnMainSync { focused = !mounted.value && activity.hasWindowFocus() }
            focused
        }
        test.waitForIdleSync()
        check(chosen.isEmpty()) { "Back dispatched a second session choice" }
    }

    private val density get() = activity.resources.displayMetrics.density
    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    private fun bounds(label: String) = bounds(checkNotNull(node(label)))
    private fun actionBounds(label: String) = bounds(checkNotNull(action(label)) { "Missing action $label" })

    private fun checkNoHost() {
        check(find { it.text?.contains(host) == true || it.contentDescription?.contains(host) == true } == null) {
            "The terminal already identifies the host"
        }
    }

    private fun checkFooter(newSession: String) {
        val left = actionBounds(newSession)
        val right = actionBounds(plain)
        check(left.right <= right.left && left.centerY() in right.top..right.bottom) {
            "Expected New session on the left and Plain shell on the right"
        }
        // The window reports physical pixels, rounded at both edges.
        check(abs(right.left - left.right - 8 * density) <= 2) { "Expected 8 dp between actions" }
        check(abs(left.width() - right.width()) <= 2 && abs(left.height() - right.height()) <= 2) {
            "Picker actions should grow together when labels wrap"
        }
        check(minOf(left.height(), right.height()) >= (48 * density).toInt() - 1) {
            "Both picker actions need at least 48 dp of touch height"
        }
    }

    private fun checkTouchTargets(lastSession: String) {
        val draft = actionBounds(newHerdr)
        val shell = actionBounds(plain)
        val normal = activity.resources.configuration.fontScale <= 1.05f && draft.width() >= 156 * density
        if (normal) {
            val endOfList = actionBounds(lastSession).bottom
            for (target in listOf(draft, shell)) {
                check(abs(target.top - endOfList - 4 * density) <= 2) { "Expected 4 dp before the touch target" }
                check(abs(target.height() - 48 * density) <= 2) { "Expected a 48 dp touch target" }
            }
        }
        tapAt((draft.right + shell.left) / 2f, draft.exactCenterY())
        test.uiAutomation.waitForIdle(240, 5_000)
        check(chosen.isEmpty() && field() == null && node(lastSession) != null) { "Tap between actions was handled" }

        // Mouse input, including forwarded desktop clicks, must reach the whole button too.
        for (y in listOf(shell.exactCenterY(), shell.top + 2 * density, shell.bottom - 2 * density)) {
            tapAt(shell.exactCenterX(), y, mouse = true)
            expect(ShellTarget.plain, action = "mouse click at ${(y - shell.top) / density} dp")
        }
        // Hit the middle of the 4 dp touch strips above and below each visible face.
        for (top in listOf(true, false)) {
            fun press(label: String) {
                val target = actionBounds(label)
                tapAt(target.exactCenterX(), if (top) target.top + 2 * density else target.bottom - 2 * density)
            }
            press(plain)
            expect(ShellTarget.plain, action = if (top) "top edge of Plain shell" else "bottom edge of Plain shell")
            press(newHerdr)
            await("new session dialog after edge tap") { field() != null }
            tap(cancel)
            visible(lastSession)
            test.uiAutomation.waitForIdle(300, 5_000)
            check(chosen.isEmpty()) { "Opening or cancelling a draft dispatched a session" }
        }
    }

    private fun checkSessionType(type: String, name: String) {
        val row = checkNotNull(action(name))
        val label = checkNotNull(find(row) { it.text?.toString() == type }) {
            "Missing $type label on the session row"
        }
        val prefix = bounds(label)
        val session = bounds(name)
        check(prefix.right <= session.left && prefix.centerY() in session.top..session.bottom) {
            "Expected the provider label to the left of its session name"
        }
    }

    // A sheet forced to half the window left a large gap above the actions.
    private fun checkWrapped(last: String) {
        visible(last)
        visible(plain)
        awaitLayout(last)
        val gap = (actionBounds(plain).top - bounds(last).bottom) / density
        check(gap in 0f..48f) { "Expected actions directly beneath the content, got a gap of $gap dp" }
    }

    private fun checkKeyboardNavigation() {
        // Compose may expose keyboard focus and the button label on different virtual nodes.
        fun focused(label: String) = find { it.isFocused }?.let(::bounds) == actionBounds(label)
        repeat(6) {
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            test.uiAutomation.waitForIdle(180, 5_000)
            if (focused(newHerdr)) {
                test.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
                await("Plain shell keyboard focus") { focused(plain) }
                test.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
                expect(ShellTarget.plain, action = "keyboard activation")
                return
            }
        }
        error("Tab did not reach New session")
    }

    private fun show(choices: ShellChoices) = test.runOnMainSync { inventory.value = choices }
    private fun provider(label: String, size: Int) = activity.getString(R.string.shell_provider_count, label, size)
    private fun expect(target: ShellTarget, creating: Boolean = false, action: String = target.tool.wireName) {
        val result = chosen.poll(3, TimeUnit.SECONDS)
        check(result == (target to creating) && chosen.isEmpty()) {
            "Unexpected selection after $action, received ${result?.first?.tool}, extra events ${chosen.size}"
        }
    }

    private fun find(
        root: AccessibilityNodeInfo? = test.uiAutomation.focusedApplicationRoot(),
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser && matches(node)) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        return visit(root)
    }

    private fun field() = find { it.isEditable }
    private fun node(label: String) = find {
        if (label == newTmux || label == newHerdr) it.contentDescription?.toString() == label
        else it.text?.toString() == label
    }

    // The sheet can still be sliding after accessibility events go idle. Wait for
    // the content and the footer to stop moving before measuring or tapping them.
    private fun awaitLayout(label: String) {
        var previous: Pair<Rect, Rect>? = null
        var since = 0L
        await("stable sheet layout for $label") {
            val item = node(label)?.let(::bounds) ?: return@await false
            val footer = action(plain)?.let(::bounds) ?: return@await false
            val current = item to footer
            if (current != previous) {
                previous = current
                since = SystemClock.uptimeMillis()
            }
            !item.isEmpty && !footer.isEmpty && SystemClock.uptimeMillis() - since >= 300
        }
    }

    // A selected Material tab can keep its previous accessibility click action
    // until the animation finishes. Hit the label like a user switching tools.
    private fun tapTab(tool: String, count: Int) {
        val label = provider(tool, count)
        visible(label)
        awaitLayout(label)
        val bounds = bounds(label)
        check(!bounds.isEmpty)
        tapAt(bounds.exactCenterX(), bounds.exactCenterY())
    }

    private fun tapAt(x: Float, y: Float, mouse: Boolean = false) {
        val down = SystemClock.uptimeMillis()
        val source = if (mouse) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        val pointer = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = if (mouse) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; size = 1f; pressure = 1f }
        for (eventType in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(
                down, SystemClock.uptimeMillis(), eventType, 1, arrayOf(pointer), arrayOf(coords),
                0, if (mouse && eventType == MotionEvent.ACTION_DOWN) MotionEvent.BUTTON_PRIMARY else 0,
                1f, 1f, 0, 0, source, 0,
            )
            test.sendPointerSync(event)
            event.recycle()
        }
    }

    // The label and the button are different Compose nodes. Editing a text field can
    // update only the button, leaving an otherwise valid cached parent disabled.
    private fun action(label: String) = generateSequence(node(label)) { it.parent }.firstOrNull {
        it.refresh() && it.isVisibleToUser && it.isClickable
    }
    private fun visible(label: String) = await(label) { node(label) != null }
    private fun tap(label: String) = await("tap $label") {
        action(label)?.takeIf { it.isEnabled }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    private fun edit(value: String) = await("edit name") {
        field()?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }) == true
    }

    private fun await(description: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready()) return
            Thread.sleep(80)
        }
        error("Timed out waiting for $description")
    }
}
