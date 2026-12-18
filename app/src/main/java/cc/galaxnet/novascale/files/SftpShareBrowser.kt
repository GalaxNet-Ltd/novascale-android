// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.files

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.sharing.IncomingShare
import cc.galaxnet.novascale.terminalfeature.upload.validUploadFileName
import cc.galaxnet.novascale.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SftpFavoriteButton(folder: SftpFavorite?) {
    val context = LocalContext.current
    val store = (context.applicationContext as NovaScaleApplication).sftpFavorites
    val scope = rememberCoroutineScope()
    val existing = rememberSftpFavorites().firstOrNull { it.copy(id = "") == folder }
    var saving by remember { mutableStateOf(false) }
    val label = if (existing == null) R.string.sftp_favorite_add else R.string.sftp_favorite_remove
    IconButton(enabled = folder != null && !saving, onClick = {
        if (folder == null || saving) return@IconButton
        saving = true
        scope.launch {
            try {
                if (existing != null) store.remove(existing) else store.add(folder)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, R.string.sftp_favorite_failed, Toast.LENGTH_SHORT).show()
            } finally {
                saving = false
            }
        }
    }) {
        Icon(if (existing == null) Icons.Outlined.StarOutline else Icons.Outlined.Star, stringResource(label),
            tint = if (existing == null) androidx.compose.material3.LocalContentColor.current else NovaTheme.colors.menuFile)
    }
}

@Composable
internal fun SftpShareBrowser(
    state: SftpConnectionState, model: SftpViewModel, config: RemoteConnectionConfig,
    hostId: String, incoming: IncomingShare,
) {
    val folder = state.reviewedFolder(hostId, config)
    val entries = state.displayedEntries.filter { it.isDirectory && validShareDirectory(it.path) }
    var review by remember(folder, state.security?.sessionId) { mutableStateOf(false) }
    BackHandler(enabled = state.transfer != null || (!state.busy && state.currentPath != "/")) {
        if (state.transfer != null) model.cancelTransfer() else model.parentDirectory()
    }
    if (review && folder != null) {
        SftpUploadReview(incoming, folder, state.entries,
            onConfirm = { model.uploadShare(incoming, folder, it, state.security?.sessionId) },
            onDismiss = { review = false })
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = NovaSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SftpBreadcrumbs(state.currentPath, !state.busy, model::list) }
            SftpFavoriteButton(folder)
            IconButton(onClick = { model.setShowHiddenFiles(!state.showHiddenFiles) }, enabled = !state.busy) {
                Icon(if (state.showHiddenFiles) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    stringResource(if (state.showHiddenFiles) R.string.hide_hidden_files else R.string.show_hidden_files))
            }
            IconButton(onClick = { model.list(state.currentPath) }, enabled = !state.busy) {
                Icon(Icons.Outlined.Refresh, stringResource(R.string.action_refresh))
            }
        }
        if (state.transfer != null) {
            TransferCard(state.transfer, model::cancelTransfer)
        } else if (state.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (folder == null) {
            Text(stringResource(R.string.sftp_share_unverified), Modifier.padding(NovaSpacing.screenMargin),
                color = MaterialTheme.colorScheme.error)
        }
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (entries.isEmpty() && !state.busy) item {
                Text(stringResource(R.string.sftp_share_no_folders), Modifier.padding(NovaSpacing.screenMargin),
                    color = NovaTheme.colors.textSecondary)
            }
            items(entries, key = { it.path }) { entry ->
                SftpEntryRow(entry, enabled = !state.busy, onOpen = { model.open(entry) })
                HorizontalDivider(Modifier.padding(start = 64.dp), color = NovaTheme.colors.borderSubtle)
            }
        }
        if (state.transfer == null) {
            Text(incoming.name, Modifier.padding(horizontal = NovaSpacing.screenMargin),
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            NovaSheetActions {
                NovaSheetButton(stringResource(R.string.sftp_share_here), { review = true }, Modifier.weight(1f),
                    Icons.Outlined.Upload, NovaSheetButtonStyle.Primary, enabled = incoming.pending && folder != null)
            }
        }
    }
}

internal fun sharedNameError(folder: String, name: String, entries: List<SftpEntry>): Int? = when {
    !validUploadFileName(name) || name.trim() != name ||
        joinRemotePath(folder, name).toByteArray().size > 4095 -> R.string.sftp_share_invalid_name
    entries.any { it.name == name } -> R.string.sftp_share_exists
    else -> null
}

@Composable
private fun SftpUploadReview(
    incoming: IncomingShare, folder: SftpFavorite, entries: List<SftpEntry>,
    onConfirm: (String) -> Boolean, onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(incoming.name) }
    var stale by remember { mutableStateOf(false) }
    val error = if (stale) R.string.sftp_share_stale else sharedNameError(folder.resolvedPath, name, entries)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.upload_file)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                Text("${folder.username}@${folder.endpoint}", fontFamily = FontFamily.Monospace)
                Text(folder.path, fontFamily = FontFamily.Monospace)
                if (folder.resolvedPath != folder.path) {
                    Text(stringResource(R.string.sftp_share_resolved, folder.resolvedPath),
                        fontFamily = FontFamily.Monospace, color = NovaTheme.colors.textSecondary)
                }
                OutlinedTextField(value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.label_name)) },
                    singleLine = true, isError = error != null)
                if (error != null) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            NovaPrimaryButton(
                onClick = { if (onConfirm(name)) onDismiss() else stale = true },
                enabled = error == null && incoming.pending,
            ) { Text(stringResource(R.string.share_upload)) }
        },
        dismissButton = {
            NovaSecondaryButton(onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
