// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import cc.galaxnet.novascale.*
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.*
import cc.galaxnet.novascale.tailnet.TailnetPingSample
import cc.galaxnet.novascale.tailnet.TailnetPingUiState
import cc.galaxnet.novascale.ui.NovaScaleTheme

internal object DetailsUiChecks {
    fun run(test: Instrumentation, activity: ProxyTestActivity) {
        val state = mutableStateOf<TailnetState>(TailnetState.Running(
            TailnetIdentity("fixture", "dev-phone.tail.example", listOf("100.64.0.42", "fd7a:115c:a1e0::42"), "dev-phone", "owner@example.invalid"), 2))
        var loggedOut = false
        test.runOnMainSync {
            activity.setContent {
                NovaScaleTheme(darkTheme = false) {
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        TailnetDetailsScreen(state.value, {}, {}, { loggedOut = true; state.value = TailnetState.Stopped })
                    }
                }
            }
        }
        fun find(text: String): AccessibilityNodeInfo? {
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                node.refresh()
                if (node.text?.toString()?.contains(text) == true) return node
                for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
                return null
            }
            return visit(test.uiAutomation.rootInActiveWindow)
        }
        fun awaitLabel(label: String) {
            val deadline = android.os.SystemClock.uptimeMillis() + 8_000
            while (find(label) == null) {
                check(android.os.SystemClock.uptimeMillis() < deadline) { "Missing label $label" }
                Thread.sleep(100)
            }
        }
        for (label in listOf("dev-phone", "100.64.0.42", "fd7a:115c:a1e0::42", "owner@example.invalid")) {
            awaitLabel(label)
        }
        test.uiAutomation.takeScreenshot()?.let { bitmap ->
            java.io.File(activity.cacheDir, "tailnet-details-check.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        }
        val logout = find(activity.getString(R.string.log_out)) ?: error("Missing logout action")
        val rect = Rect(); logout.getBoundsInScreen(rect)
        val now = android.os.SystemClock.uptimeMillis()
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event = android.view.MotionEvent.obtain(now, android.os.SystemClock.uptimeMillis(), action, rect.exactCenterX(), rect.exactCenterY(), 0)
            test.sendPointerSync(event); event.recycle()
        }
        awaitLabel(activity.getString(R.string.connect_tailnet))
        check(loggedOut) { "Logout was not invoked" }
        check(find("owner@example.invalid") == null) { "Logged-out view kept stale identity" }
        test.runOnMainSync {
            activity.setContent { NovaScaleTheme(darkTheme = false) { Box(Modifier.fillMaxSize().safeDrawingPadding()) { VersionsScreen() } } }
        }
        awaitLabel(BuildConfig.VERSION_NAME)
        awaitLabel(BuildConfig.TAILSCALE_VERSION)

        val ip = "100.64.0.2"
        val peer = TailnetPeer("test", "Desktop", null, listOf(ip), online = true, sshAvailable = false)
        val ping = mutableStateOf(TailnetPingUiState())
        test.runOnMainSync {
            activity.setContent {
                NovaScaleTheme(darkTheme = false) {
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        TailnetPingContent(peer, ip, ping.value, onRetry = {})
                    }
                }
            }
        }
        val cases = listOf(
            TailnetWireGuardHandshake.HYBRID_POST_QUANTUM to R.string.ping_handshake_hybrid,
            TailnetWireGuardHandshake.CLASSIC to R.string.ping_handshake_classic,
            null to R.string.ping_handshake_unknown,
        )
        cases.forEachIndexed { index, (handshake, label) ->
            val sample = TailnetPingSample(index + 1, TailnetPingResult(
                ip, 12.5, null, TailnetConnectionPath.DERP_RELAY, relayRegion = "FRA",
                wireGuardHandshake = handshake,
            ))
            test.runOnMainSync {
                ping.value = ping.value.copy(samples = ping.value.samples + sample, currentRound = index + 1)
            }
            awaitLabel(activity.getString(label))
            for ((_, candidate) in cases) {
                check((find(activity.getString(candidate)) != null) == (candidate == label)) {
                    "Incorrect handshake label after round ${index + 1}"
                }
            }
        }
    }
}
