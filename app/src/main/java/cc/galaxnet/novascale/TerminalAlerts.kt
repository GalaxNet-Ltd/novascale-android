// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import cc.galaxnet.novascale.herdr.HerdrAlertTarget
import cc.galaxnet.novascale.herdr.HerdrController
import cc.galaxnet.novascale.remote.TraditionalHost
import cc.galaxnet.novascale.terminalfeature.TerminalConnectionController
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun terminalAlertText(reason: String): Int? = when (reason) {
    "attention" -> R.string.alert_attention
    "permission" -> R.string.alert_permission
    "question" -> R.string.alert_question
    "auth" -> R.string.alert_auth
    "completed" -> R.string.alert_completed
    "failed" -> R.string.alert_failed
    else -> null
}

/** Opaque, one-shot and valid only while this process still owns the original transport. */
internal class AlertReceipts<T>(private val clock: () -> Long) {
    private data class Entry<T>(val owner: Any, val created: Long, val destination: () -> T?)
    private val receipts = linkedMapOf<String, Entry<T>>()
    private val history = ArrayDeque<Long>()
    fun issue(owner: Any, destination: () -> T?): String? {
        val now = clock()
        while (history.isNotEmpty() && now - history.first() >= 60_000L) history.removeFirst()
        if (history.size >= 10 || receipts.size >= 24 ||
            receipts.values.any { it.owner === owner && now - it.created < 2_000L }) return null
        history.addLast(now)
        return UUID.randomUUID().toString().also { receipts[it] = Entry(owner, now, destination) }
    }
    fun redeem(token: String): T? {
        val entry = receipts.remove(token) ?: return null
        return if (clock() - entry.created < LIFETIME) entry.destination() else null
    }
    fun drop(token: String) { receipts.remove(token) }
    fun contains(token: String) = token in receipts
    fun ownedBy(owner: Any?) = receipts.filterValues { owner == null || it.owner === owner }.keys.toList()
    companion object { const val LIFETIME = 300_000L }
}

internal data class TerminalBanner(
    val token: String, val title: Int, val description: Int, val host: String?, val remoteTitle: String?,
)

private fun String.withDetail(detail: String?) = if (detail == null) this else "$this · $detail"

internal class TerminalAlerts(private val app: NovaScaleApplication, private val scope: CoroutineScope) {
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val receipts = AlertReceipts<AppDestination>(SystemClock::elapsedRealtime)
    private val mutableBanner = MutableStateFlow<TerminalBanner?>(null)
    val banner = mutableBanner.asStateFlow()
    private val mutableTap = MutableStateFlow<String?>(null)
    val tap = mutableTap.asStateFlow()
    private var enabled = false
    private var showTitles = false
    private val titledNotifications = mutableSetOf<String>()

    init {
        // Process recreation invalidates all previous destinations.
        runCatching {
            notifications.activeNotifications.filter { it.notification.channelId == CHANNEL }
                .forEach { notifications.cancel(it.tag, it.id) }
        }
        scope.launch {
            combine(app.preferences.terminalAlerts, app.preferences.terminalSettings) { alerts, settings ->
                alerts to settings.remoteTitlesEnabled
            }.catch { emit(false to false) }.distinctUntilChanged().collect { (alerts, titles) ->
                enabled = alerts
                showTitles = titles
                if (!alerts) invalidate(null)
                else if (!titles) {
                    mutableBanner.value = mutableBanner.value?.copy(remoteTitle = null)
                    // Remove previews already carrying private titles when the user disables them.
                    titledNotifications.toList().forEach(::dismiss)
                }
            }
        }
    }

    fun shell(controller: TerminalConnectionController, reason: String, title: String? = null, current: () -> Boolean) {
        if (!enabled || controller.isPresented || !current()) return
        val (group, tab) = app.terminalSessions.findTab(controller) ?: return
        publish(controller, R.string.alert_ssh, reason, terminalAlertHost(group.summary().peer), title) {
            if (!current() || app.terminalSessions.findTab(controller) != (group to tab)) return@publish null
            val session = group.summary()
            group.selectTab(tab)
            if (session.hostId.startsWith("traditional:")) AppDestination.TraditionalTerminal(
                TraditionalHost(session.hostId, session.hostDisplayName), session.peer, session.key,
            ) else AppDestination.Terminal(session.peer, session.key, returnToHost = false)
        }
    }

    fun herdr(controller: HerdrController, target: HerdrAlertTarget, reason: String, title: String?) {
        if (!enabled || controller.isViewingAlert(target)) return
        val entry = app.herdrControllers.entries.firstOrNull { it.value.controller === controller } ?: return
        val key = entry.key
        val attachment = entry.value
        val host = when (val route = attachment.destination) {
            is AppDestination.Herdr -> terminalAlertHost(route.peer, attachment.hostName)
            is AppDestination.TraditionalHerdr -> terminalAlertHost(route.peer, attachment.hostName)
            else -> safeTerminalTitle(attachment.hostName)
        }
        val provider = if (controller.core) R.string.herdr_core_title else R.string.herdr_title
        publish(controller, provider, reason, host, title) {
            val live = app.herdrControllers[key]
            if (live?.controller === controller && controller.canOpenAlert(target) && controller.openAlert(target))
                live.destination else null
        }
    }

    private fun publish(owner: Any, title: Int, reason: String, host: String?, reportedTitle: String?,
        destination: () -> AppDestination?) {
        val description = terminalAlertText(reason) ?: return
        val visible = app.terminalLifecycle.visible
        if (!visible && !canPost()) return
        val token = receipts.issue(owner, destination) ?: return
        val remoteTitle = if (showTitles) safeTerminalTitle(reportedTitle)?.takeUnless { it == host } else null
        if (visible) {
            mutableBanner.value?.let { dismiss(it.token) }
            mutableBanner.value = TerminalBanner(token, title, description, host, remoteTitle)
        } else {
            // Only an opaque, single-use receipt enters the intent. Preview text cannot change its route.
            val action = Intent(app, MainActivity::class.java).apply {
                setAction(ACTION)
                data = Uri.fromParts(SCHEME, token, null)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pending = PendingIntent.getActivity(app, 0, action, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            val provider = app.getString(title)
            val status = app.getString(description)
            val text = status.withDetail(remoteTitle)
            val redacted = Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_terminal_notification)
                .setContentTitle(provider).setContentText(status).build()
            val message = Notification.Builder(app, CHANNEL)
                // The system-generated app summary opens the launcher, losing the receipt.
                // Keep task alerts separate from the ongoing service and proxy notifications.
                .setGroup(CHANNEL)
                .setSmallIcon(R.drawable.ic_terminal_notification)
                .setContentTitle(host ?: provider).setSubText(provider.takeIf { host != null })
                .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(redacted)
                .setTimeoutAfter(AlertReceipts.LIFETIME)
                .setContentIntent(pending).setAutoCancel(true).build()
            if (runCatching { notifications.notify(token, ID, message) }.isFailure) {
                receipts.drop(token)
                return
            }
            if (remoteTitle != null) titledNotifications.add(token)
        }
        scope.launch {
            delay(if (visible) 7_000L else AlertReceipts.LIFETIME)
            dismiss(token)
        }
    }

    fun canPost(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        if (!notifications.areNotificationsEnabled()) return false
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.alert_setting),
            NotificationManager.IMPORTANCE_DEFAULT))
        notifications.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    fun consumeIntent(intent: Intent) {
        if (intent.action != ACTION || intent.data?.scheme != SCHEME) return
        val token = intent.data?.schemeSpecificPart ?: return
        if (receipts.contains(token)) mutableTap.value = token
    }

    fun invalidate(owner: Any?) = receipts.ownedBy(owner).forEach(::dismiss)

    fun dismiss(token: String) {
        titledNotifications.remove(token)
        if (mutableBanner.value?.token == token) mutableBanner.value = null
        if (mutableTap.value == token) mutableTap.value = null
        receipts.drop(token)
        runCatching { notifications.cancel(token, ID) }
    }

    fun open(token: String): AppDestination? {
        val destination = if (enabled) receipts.redeem(token) else null
        dismiss(token)
        return destination
    }

    companion object {
        const val CHANNEL = "terminal_program_alerts"
        private const val ID = 1843
        private const val ACTION = "cc.galaxnet.novascale.TERMINAL_ALERT"
        private const val SCHEME = "novascale-alert"
    }
}

@Composable
internal fun TerminalAlertsHost(alerts: TerminalAlerts, receiveTaps: Boolean = true, navigate: (AppDestination) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentNavigate by rememberUpdatedState(navigate)
    if (receiveTaps) LaunchedEffect(lifecycle, alerts) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            alerts.tap.filterNotNull().collect { alerts.open(it)?.let(currentNavigate) }
        }
    }
    val banner by alerts.banner.collectAsStateWithLifecycle()
    if (androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused) banner?.let { item ->
        Popup(alignment = Alignment.TopCenter, onDismissRequest = { alerts.dismiss(item.token) }) {
            Surface(Modifier.statusBarsPadding().padding(12.dp).widthIn(max = 520.dp),
                shadowElevation = 8.dp, shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(item.title).withDetail(item.host), style = MaterialTheme.typography.titleSmall,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(item.description).withDetail(item.remoteTitle),
                            style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { alerts.open(item.token)?.let(navigate) }) {
                        Text(stringResource(R.string.alert_open), color = MaterialTheme.colorScheme.inversePrimary)
                    }
                }
            }
        }
    }
}
