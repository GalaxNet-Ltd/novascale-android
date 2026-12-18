/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale

import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import kotlinx.coroutines.Job

open class MainActivity : ComponentActivity() {
    // A return to the host is only idle until the next touch, scroll, key or pause.
    internal var pendingReview: Job? = null

    override fun onUserInteraction() {
        super.onUserInteraction()
        pendingReview?.cancel()
        pendingReview = null
    }

    override fun onPause() {
        pendingReview?.cancel()
        pendingReview = null
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        (application as NovaScaleApplication).terminalAlerts.consumeIntent(intent)
    }
    override fun onResume() {
        super.onResume()
        (application as NovaScaleApplication).billing.manager.refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The system starting window uses the launch theme; app windows use the UI theme.
        setTheme(R.style.Theme_NovaScale)
        super.onCreate(savedInstanceState)
        configureNovaWindow()
        val novaScale = application as NovaScaleApplication
        if (savedInstanceState == null) novaScale.terminalAlerts.consumeIntent(intent)
        setContent {
            AppLanguage(novaScale.preferences) {
                NovaScaleTheme(darkTheme = isSystemInDarkTheme()) {
                    NovaScaleApp(
                        tailnetBackend = novaScale.tailnetBackend,
                        terminalSessions = novaScale.terminalSessions,
                        preferences = novaScale.preferences,
                        initialTerminalPeer = TerminalWindowIntent.peer(intent),
                        initialTerminalSessionKey = TerminalWindowIntent.sessionKey(intent),
                    )
                }
            }
        }
    }
}
