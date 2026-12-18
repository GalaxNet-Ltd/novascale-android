// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.SshSettingsSheet
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.remote.AuthenticationKind
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshProfileStore
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.remote.TraditionalHost
import cc.galaxnet.novascale.remote.TraditionalHostEditSheet
import cc.galaxnet.novascale.terminalfeature.TerminalSystemBars
import cc.galaxnet.novascale.terminalfeature.TerminalThemeCatalog
import cc.galaxnet.novascale.terminalfeature.chromeColors
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import java.util.UUID
import kotlinx.coroutines.runBlocking

/** Real sheet window, edge-to-edge layout, Keystore and system keyboard, using only a synthetic host. */
internal object InsetsUiChecks {
    private fun checkTerminalBars(test: Instrumentation, activity: ProxyTestActivity) {
        val background = mutableStateOf<Color?>(null)
        fun checkIcons(dark: Boolean) {
            repeat(40) {
                var matches = false
                test.runOnMainSync {
                    val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    matches = bars.isAppearanceLightStatusBars == dark && bars.isAppearanceLightNavigationBars == dark
                }
                if (matches) return
                Thread.sleep(50)
            }
            error("Incorrect terminal system icon contrast (dark icons expected = $dark)")
        }
        var original = false
        test.runOnMainSync {
            activity.configureNovaWindow()
            original = WindowCompat.getInsetsController(activity.window, activity.window.decorView).isAppearanceLightStatusBars
            activity.setContent {
                background.value?.let { TerminalSystemBars(TerminalThemeCatalog.default.chromeColors().copy(background = it)) }
            }
        }
        for (dark in listOf(original, !original)) {
            test.runOnMainSync { background.value = if (dark) Color.White else Color.Black }
            checkIcons(dark)
        }
        test.runOnMainSync { background.value = null }
        checkIcons(original)
    }

    fun run(test: Instrumentation, activity: ProxyTestActivity) {
        checkTerminalBars(test, activity)
        val id = "insets-" + UUID.randomUUID()
        val peer = TailnetPeer(id, "keyboard-fixture", "keyboard-fixture.example.ts.net", listOf("100.64.0.43"), true, true, "linux")
        val store = SshProfileStore(activity)
        val open = mutableStateOf(true)
        var saves = 0
        var removals = 0
        val repository = (activity.applicationContext as NovaScaleApplication).traditionalHosts
        val editing = mutableStateOf<TraditionalHost?>(null)
        test.runOnMainSync {
            activity.setContent {
                NovaScaleTheme(darkTheme = false) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Behind the SSH sheet")
                    }
                    editing.value?.let { host ->
                        TraditionalHostEditSheet(repository, host, onDismiss = { editing.value = null }) {
                            saves++
                            editing.value = null
                        }
                    }
                    if (open.value) SshSettingsSheet(peer, onDismiss = { open.value = false }, onRemoved = { removals++ }) {
                        saves++
                        open.value = false
                    }
                }
            }
        }
        val automation = test.uiAutomation
        val oldFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        fun nodes(): List<AccessibilityNodeInfo> {
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) {
                if (node == null) return
                node.refresh()
                if (node.isVisibleToUser) result += node
                for (i in 0 until node.childCount) visit(node.getChild(i))
            }
            visit(automation.rootInActiveWindow)
            return result
        }
        fun awaitNode(description: String, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            repeat(45) {
                nodes().firstOrNull(match)?.let { return it }
                Thread.sleep(100)
            }
            error("Missing SSH sheet control: $description")
        }
        fun find(res: Int): AccessibilityNodeInfo {
            val label = activity.getString(res)
            return awaitNode(label) { it.text?.toString() == label || it.contentDescription?.toString() == label }
        }
        fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
        fun tap(node: AccessibilityNodeInfo) {
            val box = bounds(node)
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, box.exactCenterX(), box.exactCenterY(), 0)
                test.sendPointerSync(event)
                event.recycle()
            }
            Thread.sleep(300)
        }
        try {
            find(R.string.feature_ssh_settings)
            Thread.sleep(600)
            val title = bounds(find(R.string.feature_ssh_settings))
            val save = bounds(find(R.string.action_save))
            var statusInset = 0
            test.runOnMainSync {
                statusInset = ViewCompat.getRootWindowInsets(activity.window.decorView)!!.getInsets(WindowInsetsCompat.Type.statusBars()).top
            }
            check(statusInset > 0 && title.top >= statusInset) { "Sheet overlaps status bar" }
            check(save.left >= title.right && save.centerY() in title.top..title.bottom) { "Save is outside the header" }
            tap(find(R.string.auth_password))
            tap(awaitNode("masked password") { it.isEditable && it.isPassword })
            // A modal sheet has a separate window, so inspect the actual IME bounds.
            fun imeTop() = automation.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?.let { Rect().apply { it.getBoundsInScreen(this) }.top }
            repeat(35) { if (imeTop() == null) Thread.sleep(100) }
            Thread.sleep(550)
            val keyboard = checkNotNull(imeTop()) { "System keyboard did not open" }
            val field = awaitNode("focused password") { it.isEditable && it.isFocused && it.isPassword }
            val fieldBounds = bounds(field)
            check(fieldBounds.top >= statusInset && fieldBounds.bottom <= keyboard) {
                "Password field covered by IME: $fieldBounds, keyboard top=$keyboard"
            }
            check(bounds(find(R.string.action_save)).bottom < fieldBounds.top) { "Save scrolled away" }
            tap(find(R.string.action_save))
            find(R.string.validation_password)
            check(!store.contains(id))
            val fixture = "temporary-fixture"
            val password = awaitNode("password") { it.isEditable && it.isPassword }
            check(password.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fixture)
            }))
            tap(find(R.string.ssh_show_password))
            find(R.string.ssh_hide_password)
            awaitNode("visible input") { it.isEditable && it.text?.contains(fixture) == true }
            tap(find(R.string.ssh_hide_password))
            awaitNode("hidden input") { it.isEditable && it.isPassword }
            tap(find(R.string.action_save))
            awaitNode("original screen") { it.text?.toString() == "Behind the SSH sheet" }
            check(saves == 1 && store.load(id)?.password == fixture) { "Save did not persist the input exactly once" }

            test.runOnMainSync { open.value = true }
            find(R.string.ssh_show_password)
            Thread.sleep(450)
            awaitNode("saved password") { it.isEditable && it.isPassword }
            tap(find(R.string.ssh_show_password))
            tap(find(R.string.auth_none))
            tap(find(R.string.auth_password))
            find(R.string.ssh_show_password)
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            awaitNode("dismissed sheet") { it.text?.toString() == "Behind the SSH sheet" }
            check(saves == 1 && store.load(id)?.password == fixture)

            test.runOnMainSync { open.value = true }
            find(R.string.ssh_show_password)
            Thread.sleep(450)
            tap(find(R.string.remove_saved_settings))
            find(R.string.ssh_settings_removed)
            check(removals == 1 && !store.contains(id))
            tap(find(R.string.action_close))
            awaitNode("closed sheet") { it.text?.toString() == "Behind the SSH sheet" }

            // The direct host editor must persist a password-only edit even when
            // the display name, route and endpoint are identical after saving.
            val config = RemoteConnectionConfig(host = "fixture.invalid", username = "fixture",
                password = fixture, authenticationKind = AuthenticationKind.PASSWORD, transport = SshTransport.DIRECT)
            val host = runBlocking { repository.save(null, "Keyboard fixture", config) }
            try {
                test.runOnMainSync { editing.value = host }
                find(R.string.traditional_host_edit)
                Thread.sleep(500)
                val direct = awaitNode("saved host password") { it.isEditable && it.isPassword && it.isEnabled }
                val replacement = "updated-fixture"
                check(direct.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replacement)
                }))
                tap(find(R.string.ssh_show_password))
                awaitNode("revealed direct host password") { it.isEditable && it.text?.contains(replacement) == true }
                tap(find(R.string.action_save))
                awaitNode("saved direct host") { it.text?.toString() == "Behind the SSH sheet" }
                check(saves == 2 && runBlocking { repository.load(host) } == config.copy(password = replacement))
            } finally {
                runBlocking { repository.delete(host) }
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
            store.removeDurably(id)
        }
    }
}
