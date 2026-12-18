// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.herdr

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.remote.HostKeyConfirmationDialog
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.safeTerminalTitle
import cc.galaxnet.novascale.sharing.IncomingShare
import cc.galaxnet.novascale.sharing.ShareUploadDialog
import cc.galaxnet.novascale.ui.NovaPrimaryButton
import cc.galaxnet.novascale.ui.asString

/** A Core title is mutable. For TUI, session names identify the session but not its pane. */
internal class HerdrShareChoice(
    val terminal: HerdrCoreTarget? = null,
    val sessionName: String? = null,
    retained: HerdrUploadTarget? = null,
) {
    var bound by mutableStateOf(retained)
        private set

    fun accepts(current: HerdrUploadTarget?, name: String?): Boolean {
        if (current == null || current.terminal != terminal) return false
        if (terminal == null && (current.paneId.isBlank() || current.bootId.isBlank() ||
                (bound == null && (sessionName == null || name != sessionName)))) return false
        return bound?.matchesForPaste(current, current.frame) != false
    }

    // Store the first matching display on the choice. A reconnect may temporarily
    // remove the dialog from composition but must never rebind the pending file.
    fun bind(current: HerdrUploadTarget?, name: String?, displayed: HerdrInputTarget?) {
        if (bound == null && current?.frame == displayed && accepts(current, name)) bound = current
    }
}

@Composable
internal fun HerdrShareReview(
    share: IncomingShare, choice: HerdrShareChoice?, controller: HerdrController,
    config: RemoteConnectionConfig, host: String, state: HerdrState, displayed: HerdrInputTarget?,
) {
    val current = controller.uploadTarget()
    LaunchedEffect(current, displayed, choice, state.sessionName) {
        choice?.bind(current, state.sessionName, displayed)
    }
    val target = choice?.bound
    fun ready() = target != null && controller.uploads.availableForShare() &&
        target.matchesForPaste(controller.uploadTarget(), displayed) && controller.shareCurrent(target, config)
    val terminal = choice?.terminal
    val label = if (terminal != null) {
        val name = safeTerminalTitle(state.coreInventory?.byId?.get(terminal.terminalId)?.label)
        val machine = terminal.machineCoreId?.let { id ->
            safeTerminalTitle(state.coreInventory?.machines?.firstOrNull { it.id == id }?.name) ?: id
        }
        listOfNotNull(machine, name, terminal.terminalId).distinct().joinToString(" · ")
    } else {
        listOfNotNull(choice?.sessionName ?: safeTerminalTitle(state.sessionName), safeTerminalTitle(target?.paneId))
            .joinToString(" · ")
    }
    val destination = listOfNotNull(safeTerminalTitle(host), config.endpoint, label.takeIf { it.isNotBlank() })
        .distinct().joinToString(" · ")
    ShareUploadDialog(share, destination, ready()) {
        controller.uploads.shared(target?.takeIf { ready() }, share) {
            target != null && controller.shareCurrent(target, config)
        }
    }
}

@Composable
internal fun HerdrAllowance(controller: HerdrController) {
    val app = LocalContext.current.applicationContext as NovaScaleApplication
    controller.usageState?.let { usage ->
        val allowance by usage.collectAsStateWithLifecycle()
        val pro by app.billing.manager.state.collectAsStateWithLifecycle()
        if (!pro.hasPro && allowance.loaded && !allowance.storageError) {
            HerdrVisitSummary(allowance.remaining, allowance.reserved, allowance.day)
        }
    }
}

/** Browse on a temporary, discovery-only SSH connection so cancelling preserves this host's TUI. */
@Composable
internal fun HerdrTuiShareBrowser(
    controller: HerdrController, config: RemoteConnectionConfig, host: String,
    onDismiss: () -> Unit, onChosen: (HerdrShareChoice) -> Unit,
) {
    val browser = remember(controller) { controller.tuiSessionBrowser() }
    DisposableEffect(browser) {
        browser.discover(config, controller.executable)
        onDispose { browser.close() }
    }
    val state by browser.state.collectAsStateWithLifecycle()
    val retained by controller.state.collectAsStateWithLifecycle()
    var selected by remember(browser) { mutableStateOf(retained.sessionName.orEmpty()) }
    var confirm by remember(browser) { mutableStateOf<String?>(null) }
    HerdrSessionPicker(
        host, state.sessions, browser.executable, selected, onSelect = { selected = it },
        onConnect = { name ->
            val current = controller.state.value
            val target = controller.uploadTarget()
            if (name == current.sessionName && browser.executable == controller.executable &&
                target != null && controller.shareCurrent(target, config)) {
                onChosen(HerdrShareChoice(sessionName = name, retained = target))
            } else confirm = name
        },
        onRefresh = { browser.discover(config) }, onExecutable = { browser.discover(config, it) },
        onDismiss = onDismiss, ready = state.choosingSession, busy = state.busy, existingOnly = true,
        status = state.status.asString().takeUnless { state.choosingSession },
        allowanceContent = { HerdrAllowance(controller) },
    )
    state.hostKeyPrompt?.let {
        HostKeyConfirmationDialog(it, config.endpoint, browser::acceptHostKey, browser::rejectHostKey)
    }
    confirm?.let { name ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.herdr_share_switch_title)) },
            text = { Text(stringResource(R.string.herdr_share_switch, retained.sessionName.orEmpty(), name)) },
            confirmButton = {
                NovaPrimaryButton(onClick = {
                    if (browser.state.value.sessions.any { it.name == name && it.running } &&
                        controller.state.value.sessionName == retained.sessionName &&
                        controller.uploads.availableForShare()) {
                        controller.switchToRunningSession(config, browser.executable, name)
                        onChosen(HerdrShareChoice(sessionName = name))
                    } else onDismiss()
                }) { Text(stringResource(R.string.herdr_connect)) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}
