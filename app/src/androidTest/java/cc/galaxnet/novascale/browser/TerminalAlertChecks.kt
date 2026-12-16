// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.Manifest
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.setContent
import cc.galaxnet.novascale.AlertReceipts
import cc.galaxnet.novascale.AppDestination
import cc.galaxnet.novascale.MainActivity
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.TerminalAlertsHost
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.terminalfeature.TerminalConnectionController
import cc.galaxnet.novascale.ui.NovaScaleTheme
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** Exercise real Android notifications and registry ownership without dialing a network endpoint. */
internal object TerminalAlertChecks {
    fun run(test: Instrumentation, expectedPermission: String): String {
        val app = test.targetContext.applicationContext as NovaScaleApplication
        val notifications = app.getSystemService(NotificationManager::class.java)
        val permission = if (Build.VERSION.SDK_INT < 33 ||
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) "granted" else "denied"
        require(expectedPermission == "current" || permission == expectedPermission) { "Unexpected POST_NOTIFICATIONS state" }
        if (permission == "granted") check(notifications.areNotificationsEnabled()) { "App notifications disabled" }
        val previous = runBlocking { app.preferences.terminalAlerts.first() }
        val settings = runBlocking { app.preferences.terminalSettings.first() }
        val alerts = app.terminalAlerts
        val sentinel = "private-fixture-" + UUID.randomUUID()
        val key = "ssh-$sentinel"
        val peer = TailnetPeer(sentinel, "Work", "$sentinel.invalid", listOf("192.0.2.1"), false, true)
        val config = RemoteConnectionConfig("$sentinel.invalid", SshTransport.DIRECT, username = sentinel)
        val target = AppDestination.Terminal(peer, key, returnToHost = false)
        val navigation = AtomicReference<AppDestination?>()
        var activity: ProxyTestActivity? = null

        fun <T> main(block: () -> T): T {
            val answer = AtomicReference<Result<T>>()
            test.runOnMainSync { answer.set(runCatching(block)) }
            return answer.get().getOrThrow()
        }
        fun waitFor(label: String, block: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (!block()) {
                check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
                Thread.sleep(40)
            }
        }
        fun posted() = notifications.activeNotifications.filter { it.notification.channelId == "terminal_program_alerts" }
        fun foreground() {
            val window = test.startActivitySync(Intent(app, ProxyTestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ProxyTestActivity
            activity = window
            main {
                window.setContent {
                    NovaScaleTheme(darkTheme = false) {
                        TerminalAlertsHost(alerts) { navigation.set(it) }
                    }
                }
            }
            waitFor("foreground") { main { app.terminalLifecycle.visible } }
        }
        fun background() {
            main { activity?.finish() }
            waitFor("background") { main { !app.terminalLifecycle.visible } }
            activity = null
        }
        fun tap(token: String) = Intent(app, MainActivity::class.java).apply {
            action = "cc.galaxnet.novascale.TERMINAL_ALERT"
            data = Uri.fromParts("novascale-alert", token, null)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        try {
            foreground()
            val group = main {
                app.terminalSessions.getOrCreate(key, sentinel, peer, config).also {
                    it.renameTab(1, sentinel)
                    it.addTab(connectImmediately = false)
                }
            }
            val first = group.tabs.value.first().runtime as TerminalConnectionController
            val second = group.tabs.value.last().runtime as TerminalConnectionController
            runBlocking {
                app.preferences.setAdvancedTerminalIntegration(true)
                app.preferences.setShowRemoteTitles(true)
                app.preferences.setTerminalAlerts(true)
            }
            waitFor("enabled foreground alerts") {
                main {
                    if (alerts.banner.value == null) alerts.shell(first, "permission", "Build\nApp") { true }
                    alerts.banner.value != null
                }
            }
            main {
                val item = checkNotNull(alerts.banner.value)
                check(item.title == R.string.alert_ssh && item.description == R.string.alert_permission)
                check(item.host == "Work (192.0.2.1)" && item.remoteTitle == "Build App")
                check(!item.token.contains(sentinel))
                check(group.selectedTabId.value == 2 && alerts.open(item.token) == target)
                check(group.selectedTabId.value == 1 && alerts.open(item.token) == null)
                first.setPresented("visible", true, config)
                alerts.shell(first, "auth") { true }
                first.setPresented("visible", false, config)
                alerts.shell(first, "not-a-reason-$sentinel") { true }
                alerts.shell(first, "completed") { false }
                check(alerts.banner.value == null)
                group.selectTab(2)
            }
            check(posted().isEmpty())
            background()
            main {
                alerts.shell(first, "completed", "Release\u202E\tbuild") { true }
                alerts.shell(first, "failed") { true }
                check(alerts.banner.value == null)
                alerts.consumeIntent(tap(UUID.randomUUID().toString()))
                check(alerts.tap.value == null)
            }
            if (permission == "denied") {
                Thread.sleep(500)
                check(posted().isEmpty()) { "Posted without permission" }
                foreground()
            } else {
                waitFor("a single background notification") { posted().size == 1 }
                val postedAlert = posted().single()
                val token = checkNotNull(postedAlert.tag)
                check(UUID.fromString(token).toString() == token)
                val notice = postedAlert.notification
                check(notice.visibility == Notification.VISIBILITY_PRIVATE)
                check(notice.timeoutAfter == AlertReceipts.LIFETIME)
                // An ungrouped service and alert can be folded into a launcher-only system summary.
                check(notice.group == "terminal_program_alerts" && postedAlert.overrideGroupKey == null)
                check(notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Work (192.0.2.1)")
                check(notice.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() == app.getString(R.string.alert_ssh))
                check(notice.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ==
                    app.getString(R.string.alert_completed) + " · Release build")
                val redacted = checkNotNull(notice.publicVersion)
                check(redacted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.alert_ssh))
                check(redacted.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == app.getString(R.string.alert_completed))
                check(redacted.contentIntent == null)
                check(sentinel !in notice.extras.toString() && sentinel !in notice.toString())
                val content = checkNotNull(notice.contentIntent)
                check(content.creatorPackage == app.packageName && content.creatorUid == app.applicationInfo.uid)
                if (Build.VERSION.SDK_INT >= 31) check(content.isImmutable)
                // Resolve the system's exact PendingIntent identity. Dispatch the verified intent
                // into the production host locally so the test never starts a real terminal dial.
                val intent = tap(token)
                val existing = PendingIntent.getActivity(app, 0, intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
                check(existing == content) { "Unexpected pending intent for terminal alert" }
                main {
                    alerts.consumeIntent(Intent(intent).setAction("wrong"))
                    alerts.consumeIntent(Intent(intent).setData(Uri.fromParts("wrong", token, null)))
                    check(alerts.tap.value == null)
                    alerts.consumeIntent(intent)
                    check(alerts.tap.value == token)
                }
                foreground()
                waitFor("exact tab navigation") {
                    navigation.get() == target && group.selectedTabId.value == 1 && alerts.tap.value == null
                }
                waitFor("notification dismissal") { posted().isEmpty() }
                main {
                    alerts.consumeIntent(intent)
                    check(alerts.tap.value == null && alerts.open(token) == null)
                }
                background()
                runBlocking { app.preferences.setShowRemoteTitles(false) }
                test.waitForIdleSync()
                main { alerts.shell(second, "question", "Hidden title") { true } }
                waitFor("second owner's alert") { posted().size == 1 }
                val untitled = posted().single().notification.extras
                check(untitled.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Work (192.0.2.1)")
                check(untitled.getCharSequence(Notification.EXTRA_TEXT)?.toString() == app.getString(R.string.alert_question))
                val stale = checkNotNull(posted().single().tag)
                main {
                    group.closeTab(2)
                    check(group.tabs.value.single().runtime === first && !group.isClosed.value)
                    alerts.consumeIntent(tap(stale))
                    check(alerts.tap.value == null && alerts.open(stale) == null)
                }
                waitFor("session close invalidation") { posted().isEmpty() }
                foreground()
            }
            main { alerts.shell(first, "attention") { true } }
            val disabled = checkNotNull(alerts.banner.value).token
            runBlocking { app.preferences.setTerminalAlerts(false) }
            waitFor("in-app opt-out") { alerts.banner.value == null }
            main {
                check(alerts.open(disabled) == null)
                alerts.shell(first, "auth") { true }
                check(alerts.banner.value == null)
            }
            return permission
        } finally {
            main {
                app.terminalSessions.closeGroup(key)
                activity?.finish()
            }
            runBlocking {
                app.preferences.setTerminalAlerts(previous)
                app.preferences.setShowRemoteTitles(settings.showRemoteTitles)
                app.preferences.setAdvancedTerminalIntegration(settings.advancedTerminalIntegration)
            }
        }
    }
}
