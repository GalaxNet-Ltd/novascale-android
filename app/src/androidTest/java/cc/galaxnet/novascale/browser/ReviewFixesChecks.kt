// Copyright (C) 2026 NovaScale contributors; SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.OnboardingScreen
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.LocalProxyEndpoint
import cc.galaxnet.novascale.terminalfeature.TerminalCursorShapeChip
import cc.galaxnet.novascale.terminalfeature.TerminalCursorShapeOption
import cc.galaxnet.novascale.ui.*
import java.io.File
import java.net.ServerSocket

/** No account or real tailnet; exercises browser gating and the actual UI controls. */
internal object ReviewFixesChecks {
    fun run(test: Instrumentation, activity: ProxyTestActivity) {
        fun freshRoot(): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 34) test.uiAutomation.clearCache()
            return test.uiAutomation.rootInActiveWindow
        }
        fun find(text: String, root: AccessibilityNodeInfo? = freshRoot()): AccessibilityNodeInfo? {
            root ?: return null
            root.refresh()
            if (root.text?.toString() == text || root.contentDescription?.toString() == text) return root
            for (index in 0 until root.childCount) find(text, root.getChild(index))?.let { return it }
            return null
        }
        fun text(id: Int) = activity.getString(id)
        fun until(message: String, predicate: () -> Boolean) {
            repeat(80) { test.waitForIdleSync(); if (predicate()) return; Thread.sleep(100) }
            test.uiAutomation.takeScreenshot()?.let { image ->
                File(test.targetContext.cacheDir, "review-failure.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            error(message)
        }
        fun button(id: Int): AccessibilityNodeInfo? {
            var node = find(text(id))
            while (node != null) {
                // Text and its clickable ancestor are cached separately on API 33.
                node.refresh()
                if (node.isClickable) return node
                node = node.parent
            }
            return null
        }
        fun click(id: Int) = until("Missing action: ${text(id)}") {
            button(id)?.let { it.isEnabled && it.isVisibleToUser && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) } == true
        }
        fun screenshot(name: String) {
            test.waitForIdleSync(); Thread.sleep(400)
            test.uiAutomation.takeScreenshot()?.let { image ->
                File(test.targetContext.cacheDir, "review-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            } ?: error("Screenshot unavailable")
        }
        val dark = mutableStateOf(false)
        ServerSocket(0).use { listener ->
            // No page is navigated in this fixture. The full browser suite tests
            // authenticated HTTP/CONNECT with the same production identity factory.
            fun session(profile: String) = ProxyIdentity(profile, "device-node").session(
                LocalProxyEndpoint("endpoint-$profile", "127.0.0.1:${listener.localPort}", false), "fixture", "synthetic", "fixture-realm")
            val profile = mutableStateOf("work-tailnet")
            val proxy = mutableStateOf(ProxyUiState(stopReason = ProxyStopReason.INACTIVE))
            val visible = mutableStateOf(true)
            val model = BrowserViewModel().apply { address("http://dashboard:3000") }
            var retries = 0
            var managed = false
            test.runOnMainSync {
                activity.setContent { NovaScaleTheme(dark.value) { Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    BrowserContent(proxy.value.session, { proxy.value.session === it }, model, visible = visible.value,
                        profileId = profile.value, access = browserAccess(proxy.value, profile.value),
                        onRetryProxy = { retries++; proxy.value = ProxyUiState(ProxyStatus.RUNNING, session(profile.value)) },
                        onManageTailnets = { managed = true })
                } } }
            }
            until("Browser should wait for its connection") {
                find(text(R.string.browser_proxy_preparing)) != null && button(R.string.browser_go)?.isEnabled == false
            }
            check(find(text(R.string.browser_proxy_disabled_title)) == null)
            screenshot("proxy-preparing")
            test.runOnMainSync { proxy.value = ProxyUiState(ProxyStatus.RUNNING, session(profile.value)) }
            until("Go stayed disabled for a running proxy") { button(R.string.browser_go)?.isEnabled == true }
            check(model.active.requestedUrl == null) { "Starting the browser connection navigated without Go" }
            screenshot("proxy-ready")

            test.runOnMainSync { profile.value = "other-tailnet" }
            until("Old profile proxy was accepted") { button(R.string.browser_go)?.isEnabled == false }
            test.runOnMainSync { proxy.value = ProxyUiState(ProxyStatus.RUNNING, session(profile.value)) }
            until("New profile proxy did not become ready") { button(R.string.browser_go)?.isEnabled == true }
            test.runOnMainSync { proxy.value = ProxyUiState(ProxyStatus.FAILED) }
            click(R.string.action_retry)
            until("Retry did not recover Go") { button(R.string.browser_go)?.isEnabled == true }
            check(retries == 1)
            test.runOnMainSync { proxy.value = ProxyUiState() }
            click(R.string.browser_manage_tailnets)
            until("Disconnected browser did not open tailnet management") { managed && button(R.string.browser_go)?.isEnabled == false }
            test.runOnMainSync { visible.value = false; proxy.value = ProxyUiState(ProxyStatus.STARTING) }
            Thread.sleep(300)
            check(find(text(R.string.browser_proxy_preparing)) == null)
            test.runOnMainSync { visible.value = true; proxy.value = ProxyUiState(ProxyStatus.RUNNING, session(profile.value)) }
            until("Browser did not recover on re-entry") { button(R.string.browser_go)?.isEnabled == true }
            check(find(text(R.string.browser_proxy_disabled_title)) == null)
            test.runOnMainSync { activity.setContent {} }
        }

        val cursor = mutableStateOf(TerminalCursorShapeOption.APPLICATION)
        val dialog = mutableStateOf(false)
        test.runOnMainSync {
            activity.setContent { NovaScaleTheme(dark.value) { Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(text(R.string.appearance_cursor_shape), style = MaterialTheme.typography.titleLarge)
                    TerminalCursorShapeOption.entries.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            pair.forEach { option -> TerminalCursorShapeChip(option, option == cursor.value) { cursor.value = option } }
                        }
                    }
                    NovaDestructiveButton({ dialog.value = true }) { Text(text(R.string.close_terminal_title)) }
                    if (dialog.value) AlertDialog(onDismissRequest = { dialog.value = false },
                        title = { Text(text(R.string.close_terminal_title)) },
                        confirmButton = { NovaDestructiveButton({ dialog.value = false }) { Text(text(R.string.action_close)) } },
                        dismissButton = { NovaSecondaryButton({ dialog.value = false }) { Text(text(R.string.keep_session)) } })
                }
            } } }
        }
        screenshot("cursor-light")
        click(R.string.cursor_beam)
        until("Beam cursor was not selected") { cursor.value == TerminalCursorShapeOption.BEAM }
        test.runOnMainSync { dark.value = true }
        screenshot("cursor-dark")
        click(R.string.close_terminal_title)
        screenshot("destructive-dark")
        click(R.string.keep_session)
        test.runOnMainSync { dark.value = false; dialog.value = true }
        screenshot("destructive-light")
        click(R.string.keep_session)
        until("Dialog did not close") { find(text(R.string.keep_session)) == null }
        test.runOnMainSync {
            activity.configureNovaWindow()
            activity.setContent { NovaScaleTheme(false) { OnboardingScreen(false, false) {} } }
        }
        until("Missing Android source highlight") { find(text(R.string.onboard_source)) != null }
        // Exercise Back and capture the welcome page after the window transition has settled.
        click(R.string.onboard_next)
        click(R.string.onboard_back)
        until("Back did not return to the welcome page") { button(R.string.onboard_skip) != null }
        screenshot("onboarding-tailnets")
        for ((title, name) in listOf(
            R.string.onboard_tools_title to "tools",
            R.string.onboard_herdr_title to "herdr",
            R.string.desktop_title to "desktop",
            R.string.onboard_browser_title to "browser",
        )) {
            click(R.string.onboard_next)
            until("Missing onboarding page $name") { find(text(title)) != null }
            if (title == R.string.onboard_tools_title) {
                until("Missing libghostty highlight") { find(text(R.string.onboard_ghostty)) != null }
            }
            screenshot("onboarding-$name")
        }
        test.runOnMainSync { activity.setContent {} }
    }
}
