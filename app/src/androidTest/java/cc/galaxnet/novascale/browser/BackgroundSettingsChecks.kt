// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import cc.galaxnet.novascale.BackgroundSettings
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.TerminalIntegrationSettings
import cc.galaxnet.novascale.terminalfeature.ServicePhase
import cc.galaxnet.novascale.ui.NovaScaleTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** Real Android service and settings, with synthetic connection counts on a disposable debug install. */
internal object BackgroundSettingsChecks {
    fun run(test: Instrumentation) {
        val app = test.targetContext.applicationContext as NovaScaleApplication
        check(app.packageName.endsWith(".debug") && app.terminalSessions.sessions.value.isEmpty() &&
            app.herdrControllers.isEmpty())
        val preferences = app.preferences
        val previous = runBlocking { preferences.keepTerminalSessionsInBackground.first() }
        val alerts = runBlocking { preferences.terminalAlerts.first() }
        val integration = runBlocking { preferences.terminalSettings.first() }
        val lifecycle = app.terminalLifecycle
        val window = test.startActivitySync(Intent(app, ProxyTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ProxyTestActivity
        fun waitFor(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (!condition()) {
                check(SystemClock.elapsedRealtime() < deadline) { "Background settings timeout waiting for $label" }
                SystemClock.sleep(70)
            }
        }
        fun find(text: String): AccessibilityNodeInfo? {
            fun search(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                node ?: return null
                if (node.text?.contains(text) == true && node.isVisibleToUser) return node
                for (i in 0 until node.childCount) search(node.getChild(i))?.let { return it }
                return null
            }
            return search(test.uiAutomation.rootInActiveWindow)
        }
        fun toggle(label: Int = R.string.keep_sessions_background) {
            val title = app.getString(label)
            waitFor("switch $title") { find(title) != null }
            var node = checkNotNull(find(title))
            while (!node.isClickable) node = checkNotNull(node.parent)
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            runBlocking { preferences.setKeepTerminalSessionsInBackground(false) }
            test.runOnMainSync {
                window.setContent {
                    NovaScaleTheme(darkTheme = false) {
                        Surface {
                            Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())) {
                                BackgroundSettings(preferences)
                            }
                        }
                    }
                }
            }
            toggle()
            waitFor("waiting status with no permission dialog") {
                find(app.getString(R.string.background_waiting)) != null && window.hasWindowFocus()
            }
            check(runBlocking { preferences.terminalAlerts.first() } == alerts)
            test.runOnMainSync { lifecycle.setSessionCount(2, 1) }
            waitFor("foreground service") { lifecycle.status.value.phase == ServicePhase.Active }
            val manager = app.getSystemService(NotificationManager::class.java)
            if (manager.areNotificationsEnabled()) waitFor("separate ongoing notification group") {
                manager.activeNotifications.any { it.notification.channelId == "terminal_sessions" &&
                    it.notification.group == "terminal_sessions" }
            }
            waitFor("mixed session counts") { find(app.getString(R.string.background_active, 2, 1)) != null }
            SessionResumeUiChecks.backgroundAndResume(test, window)
            waitFor("service survives background") {
                lifecycle.status.value.phase == ServicePhase.Active &&
                    find(app.getString(R.string.background_active, 2, 1)) != null
            }
            toggle()
            waitFor("service stop after opt-out") { lifecycle.status.value.phase == ServicePhase.Idle }
            runBlocking {
                preferences.setAdvancedTerminalIntegration(true)
                preferences.setShowRemoteTitles(true)
                preferences.setShowCommandProgress(true)
            }
            test.runOnMainSync {
                window.setContent {
                    NovaScaleTheme(darkTheme = false) {
                        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())) {
                            TerminalIntegrationSettings(preferences)
                        }
                    }
                }
            }
            fun current() = runBlocking { preferences.terminalSettings.first() }
            toggle(R.string.terminal_remote_titles)
            waitFor("independent title switch") { current().let { !it.remoteTitlesEnabled && it.commandProgressEnabled } }
            toggle(R.string.terminal_integration)
            waitFor("integration off") {
                !current().commandProgressEnabled && find(app.getString(R.string.terminal_remote_titles)) == null
            }
            toggle(R.string.terminal_integration)
            waitFor("remembered title preference") { current().let { !it.remoteTitlesEnabled && it.commandProgressEnabled } }
            toggle(R.string.terminal_command_progress)
            waitFor("progress switch") { !current().showCommandProgress }
            check(runBlocking { preferences.terminalAlerts.first() } == alerts)
        } finally {
            test.runOnMainSync { lifecycle.setSessionCount(0); window.finish() }
            runBlocking {
                preferences.setKeepTerminalSessionsInBackground(previous)
                preferences.setAdvancedTerminalIntegration(integration.advancedTerminalIntegration)
                preferences.setShowRemoteTitles(integration.showRemoteTitles)
                preferences.setShowCommandProgress(integration.showCommandProgress)
            }
        }
    }
}
