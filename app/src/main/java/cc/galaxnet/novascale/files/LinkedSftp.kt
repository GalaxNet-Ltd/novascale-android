// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.files

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.ui.NovaModalSheet
import cc.galaxnet.novascale.ui.NovaPickerHeader
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Derived only from an authenticated live session, never from the OSC authority. */
internal class LinkedSftpHost(
    val config: RemoteConnectionConfig,
    val tailnet: TailnetBackend,
    val fingerprint: String,
) {
    fun aliases(): List<String> {
        if (config.transport != SshTransport.TAILNET) return emptyList()
        val peer = tailnet.currentPeers.firstOrNull {
            config.host in it.addresses || it.dnsName?.trimEnd('.').equals(config.host.trimEnd('.'), true) ||
                it.dnsName?.substringBefore('.').equals(config.host, true)
        } ?: return emptyList()
        return peer.addresses + listOfNotNull(peer.dnsName, peer.dnsName?.substringBefore('.'))
    }
}

internal class SftpLink(val host: LinkedSftpHost, val path: String, val limit: Long?)

/** Own a temporary SFTP browser without replacing the terminal or another window's browser. */
@Composable
internal fun LinkedSftp(link: SftpLink, settings: FilePreviewSettings, onClose: () -> Unit) {
    val owner = remember(link) {
        object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    }
    val host = link.host
    val model = viewModel<SftpViewModel>(
        viewModelStoreOwner = owner,
        factory = SftpViewModel.factory(LocalContext.current, host.tailnet),
    )
    val state by model.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirmExit by remember(model) { mutableStateOf(false) }
    DisposableEffect(owner) {
        onDispose {
            model.leaveScreen()
            owner.viewModelStore.clear()
        }
    }

    // Check the live editor state before the sheet can slide out of view.
    fun canDismiss(): Boolean {
        val current = model.state.value
        if (current.editingPath == null) return true
        if (current.busy) return false
        if (current.editorDirty) confirmExit = true
        return !current.editorDirty
    }

    NovaModalSheet(onDismiss = onClose, confirmDismiss = ::canDismiss) {
        NovaPickerHeader(stringResource(R.string.feature_files), host.config.host,
            onDismiss = { if (canDismiss()) onClose() }, dismissLabel = R.string.action_close)
        SftpContent(model, state, host.tailnet.currentState, host.config, settings,
            onEditSshSettings = null, initialLink = link)

        if (confirmExit) {
            SftpSaveChangesDialog(
                path = state.editingPath.orEmpty(),
                onCancel = { confirmExit = false },
                onDiscard = onClose,
                onSave = {
                    confirmExit = false
                    model.saveEditor()
                    scope.launch {
                        val result = model.state.first { !it.busy }
                        if (result.connected && !result.editorDirty) onClose()
                    }
                },
            )
        }
    }
}
