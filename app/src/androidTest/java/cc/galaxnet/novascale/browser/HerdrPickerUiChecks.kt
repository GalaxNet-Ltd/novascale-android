// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.herdr.*
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** No network, purchase or persistent session required. Also run in landscape at 200% text. */
internal class HerdrPickerUiChecks(
    private val test: Instrumentation,
    private val activity: ProxyTestActivity,
) {
    private val automation = test.uiAutomation
    private val day = LocalDate.of(2026, 12, 15)
    private val host = "Studio"
    private val inventory = HerdrCoreInventory(
        "local", canCreate = true,
        terminals = listOf(
            HerdrCoreTerminal("t1", "shell"),
            HerdrCoreTerminal("remote/t1", "shell", machineCoreId = "remote-id"),
        ),
        machines = listOf(HerdrCoreMachine("remote", "remote-id", "connected")),
    )

    fun run() = automation.withInteractiveWindows {
        val app = activity.application as NovaScaleApplication
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = HerdrController(app, app.tailnetBackend, scope, core = true)
        try {
            test.runOnMainSync { activity.configureNovaWindow() }
            show {
                HerdrCorePicker(
                    controller, host, inventory, onDismiss = {}, busy = false, onRefresh = {},
                    onExecutable = {}, allowanceContent = { HerdrVisitSummary(2, 1, day.toEpochDay()) },
                )
            }
            val visits = activity.resources.getQuantityString(R.plurals.herdr_visits_left_today, 2, 2)
            val pin = text(R.string.herdr_core_pin, "shell (t1)")
            visible(pin)
            visible(text(R.string.herdr_core_new))
            click(visits)
            visible(text(R.string.herdr_visit_details))
            visible(text(R.string.pro_herdr_remaining, 2, 1))
            click(text(R.string.action_done))
            visible(pin)

            // Even when the screen is too short for two rows, the first choice must be usable.
            val config = activity.resources.configuration
            if (config.screenHeightDp >= 600 && config.fontScale <= 1.3f) {
                checkCoreNavigation(controller, pin)
            }
            show(dark = true) {
                HerdrSessionPicker(
                    host, listOf(HerdrRemoteSession("default", true, true)), "", "default", {},
                    onConnect = { error("Inspecting the name dialog started a session") },
                    onRefresh = {}, onExecutable = {}, onDismiss = {},
                    allowanceContent = { HerdrVisitSummary(0, 0, day.toEpochDay()) },
                )
            }
            visible(text(R.string.herdr_default_session))
            visible(text(R.string.herdr_connect))
            click(text(R.string.herdr_visits_none_today))
            visible(text(R.string.herdr_visit_details))
            if (config.screenHeightDp >= 600 && config.fontScale <= 1.3f) {
                visible(text(R.string.pro_herdr_reset, day.plusDays(1).toString()))
            }
            click(text(R.string.action_done))
            click(text(R.string.herdr_session_new))
            val field = await("session name input") { it.isEditable && bounds(it).height() >= minTouchHeight() }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "review-session")
            }))
            // With large text, the actions can be below the fold in the scrollable form.
            val cancel = text(R.string.action_cancel)
            await("scrollable name dialog") {
                if (matches(it, cancel)) true
                else {
                    if (it.isScrollable) it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    false
                }
            }
            click(cancel)
            visible(text(R.string.herdr_connect))
        } finally {
            test.runOnMainSync { controller.close() }
            scope.cancel()
        }
    }

    private fun checkCoreNavigation(controller: HerdrController, localPin: String) {
        val remotePin = text(R.string.herdr_core_pin, "shell (remote/t1)")
        visible(remotePin)
        val many = HerdrCoreInventory(
            inventory.coreId, canCreate = true, machines = inventory.machines,
            terminals = inventory.terminals + List(40) { HerdrCoreTerminal("demo-$it", "demo-$it") },
        )
        show {
            HerdrCorePicker(
                controller, host, many, onDismiss = {}, busy = false,
                current = many.target("t1"), initial = CoreSection.PINNED,
            )
        }
        visible(text(R.string.herdr_core_pins_empty))
        val pinned = text(R.string.herdr_core_pinned)
        click(pinned)
        click(text(R.string.herdr_core_machines))
        visible(text(R.string.herdr_core_new_on, host))
        visible(remotePin)
        val terminals = text(R.string.shell_provider_count, text(R.string.herdr_core_terminals), many.terminals.size)
        click(terminals)
        visible(localPin)
        visible(remotePin)
        // Compose exposes selection on an actionable button as a checked state.
        @Suppress("DEPRECATION")
        await("selected terminal") { (it.isChecked || it.isSelected) && containsLabel(it, "shell") }

        // A short section must fit its contents without losing the long section's scroll position.
        repeat(2) {
            val list = await("scrollable terminals") { it.isScrollable }
            check(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            automation.waitForIdle(400, 5_000)
        }
        // Read a complete row in the middle of the viewport. During an animated
        // scroll, Android can still expose the outgoing row at the top edge.
        val top = bounds(visible(terminals)).bottom
        val bottom = bounds(visible(text(R.string.herdr_core_new))).top
        val beforeSwitch = await("scrolled terminal") {
            val id = it.text?.toString()?.takeIf { value -> value.startsWith("demo-") } ?: return@await false
            val index = id.removePrefix("demo-").toIntOrNull() ?: return@await false
            index >= 5 && bounds(it).centerY() in (top + (bottom - top) / 4)..(bottom - (bottom - top) / 4)
        }.text.toString()
        click(text(R.string.herdr_core_more))
        click(pinned)
        visible(text(R.string.herdr_core_pins_empty))
        visible(text(R.string.herdr_core_new))
        click(terminals)
        visible(beforeSwitch)
        visible(text(R.string.herdr_core_new))
    }

    private fun show(dark: Boolean = false, content: @Composable () -> Unit) {
        test.runOnMainSync {
            activity.setContent {
                key(content) { NovaScaleTheme(darkTheme = dark) { content() } }
            }
        }
    }

    private fun text(id: Int, vararg args: Any) = activity.getString(id, *args)
    private fun minTouchHeight() = (48 * activity.resources.displayMetrics.density).toInt()
    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    private fun matches(node: AccessibilityNodeInfo, label: String) =
        node.text?.toString() == label || node.contentDescription?.toString() == label

    private fun containsLabel(node: AccessibilityNodeInfo, label: String): Boolean =
        matches(node, label) || (0 until node.childCount).any { i ->
            node.getChild(i)?.let { containsLabel(it, label) } == true
        }

    private fun await(description: String, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser && !bounds(node).isEmpty && match(node)) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        val deadline = SystemClock.uptimeMillis() + 8_000
        do {
            visit(automation.focusedApplicationRoot())?.let { return it }
            Thread.sleep(80)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Missing visible Herdr picker control $description")
    }

    private fun visible(label: String) = await(label) { matches(it, label) }

    private fun click(label: String) {
        var node: AccessibilityNodeInfo? = visible(label)
        while (node != null && !node.isClickable) node = node.parent
        check(node?.isEnabled == true && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "Cannot activate $label"
        }
        automation.waitForIdle(160, 5_000)
    }
}
