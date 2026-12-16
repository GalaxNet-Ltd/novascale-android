// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.terminal.NovaTerminalView

/** These checks only run on the synthetic SSH and Herdr fixtures. */
internal class TerminalFindChecks(private val test: Instrumentation, private val activity: ProxyTestActivity) {
    private val automation = test.uiAutomation

    fun ssh(frame: (String) -> Unit) {
        click(R.string.cd_terminal_actions)
        click(R.string.terminal_find)
        edit("nonexistent")
        status(activity.getString(R.string.browser_find_none))
        edit("milestone")
        status(activity.getString(R.string.browser_find_count, 2, 2))
        click(R.string.browser_find_previous)
        status(activity.getString(R.string.browser_find_count, 1, 2))
        frame("milestone first")
        highlighted()
        click(R.string.browser_find_next)
        status(activity.getString(R.string.browser_find_count, 2, 2))
        frame("milestone last")
        click(R.string.cd_close_search)
        waitUntil("terminal after Find") { node(R.string.cd_terminal_actions) != null }
        test.runOnMainSync {
            val terminal = checkNotNull(terminal(activity.window.decorView))
            terminal.requestTerminalInput(false)
            val event = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, 0,
                KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
            check(terminal.dispatchKeyShortcutEvent(event))
        }
        edit("milestone")
        status(activity.getString(R.string.browser_find_count, 2, 2))
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_ESCAPE)
        waitUntil("terminal after Escape") { node(R.string.cd_terminal_actions) != null }
    }

    fun herdr(marker: String, core: Boolean) = automation.withInteractiveWindows {
        click(R.string.herdr_actions)
        click(if (core) R.string.terminal_find else R.string.terminal_find_screen)
        edit(marker)
        highlighted()
        click(R.string.cd_close_search)
        waitUntil("Herdr after Find") { node(R.string.herdr_actions) != null }
    }

    private fun terminal(view: View): NovaTerminalView? {
        if (view is NovaTerminalView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) terminal(view.getChildAt(i))?.let { return it }
        return null
    }

    // Verify a real selected background pixel on the GPU surface, independent of row caches.
    private fun highlighted() {
        waitUntil("visible terminal highlight") {
            val bounds = Rect()
            test.runOnMainSync { terminal(activity.window.decorView)?.getGlobalVisibleRect(bounds) }
            if (bounds.isEmpty) return@waitUntil false
            val shot = automation.takeScreenshot() ?: return@waitUntil false
            try {
                if (!bounds.intersect(0, 0, shot.width, shot.height)) return@waitUntil false
                val row = IntArray(bounds.width())
                for (y in bounds.top until bounds.bottom step 3) {
                    shot.getPixels(row, 0, row.size, bounds.left, y, row.size, 1)
                    if (row.count { it == 0xffffd166.toInt() } >= 8) return@waitUntil true
                }
                false
            } finally {
                shot.recycle()
            }
        }
    }

    private fun edit(value: String) = waitUntil("Find field") {
        find { it.isEditable && it.isFocused }?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }) == true
    }
    private fun status(label: String) = waitUntil("Find result") { find { it.contentDescription?.toString() == label } != null }
    private fun click(id: Int) = waitUntil("Find action " + activity.getString(id)) {
        generateSequence(node(id)) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    private fun node(id: Int): AccessibilityNodeInfo? {
        val label = activity.getString(id)
        return find { it.text?.toString() == label || it.contentDescription?.toString() == label }
    }
    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser && predicate(node)) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        return visit(automation.focusedApplicationRoot())
    }
    private fun waitUntil(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(60)
        }
    }
}
