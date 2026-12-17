// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.text.format.DateFormat
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.*
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SshKeysScreen() {
    val repository = SshKeyRepository.get(LocalContext.current)
    val keys by repository.keys.collectAsStateWithLifecycle()
    val storageError by repository.storageError.collectAsStateWithLifecycle()
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    var editor by remember { mutableStateOf<KeyAction?>(null) }
    Column(Modifier.fillMaxSize()) {
        KeyActions(keys.isEmpty()) { editor = it }
        KeyList(keys, storageError, Modifier.weight(1f)) { detailId = it.id }
    }
    keys.firstOrNull { it.id == detailId }?.let { key ->
        KeyDetails(repository, key, onDismiss = { detailId = null })
    }
    editor?.let { action ->
        SshKeyEditor(action, repository, onDismiss = { editor = null }, onSaved = {
            editor = null
            detailId = it.id
        })
    }
}

internal fun RemoteConnectionConfig.selectKey(key: SshKeyInfo): RemoteConnectionConfig {
    require(key.available)
    return copy(authenticationKind = AuthenticationKind.PRIVATE_KEY, savedKey = key.ref,
        privateKey = "", passphrase = "", password = "")
}

/** Selection changes the local form only. Both host editors keep their own Save and continuation. */
@Composable
internal fun SshKeySelection(
    config: RemoteConnectionConfig,
    onChange: (RemoteConnectionConfig) -> Unit,
    enabled: Boolean,
) {
    val repository = SshKeyRepository.get(LocalContext.current)
    val keys by repository.keys.collectAsStateWithLifecycle()
    val storageError by repository.storageError.collectAsStateWithLifecycle()
    val legacy = config.savedKey == null && config.privateKey.isNotBlank()
    val selected = keys.firstOrNull { it.ref == config.savedKey && it.available }
    var picking by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<KeyAction?>(null) }
    fun use(key: SshKeyInfo) {
        editor = null
        picking = false
        if (enabled && key.available) onChange(config.selectKey(key))
    }
    val title = when {
        selected != null -> selected.label
        legacy -> stringResource(R.string.ssh_key_legacy)
        config.savedKey != null -> stringResource(R.string.ssh_key_replace)
        else -> stringResource(R.string.ssh_key_choose)
    }
    if (config.savedKey != null && selected == null) KeyError(R.string.ssh_key_unavailable)
    NovaGroupedCard(Modifier.fillMaxWidth()) {
        NovaActionRow(
            title, NovaIcons.Ssh, NovaTheme.colors.primary,
            Modifier.clickable(enabled, onClickLabel = stringResource(R.string.ssh_key_choose), role = Role.Button) {
                picking = true
            },
            description = selected?.let { keyAlgorithmName(it.algorithm) + "\n" + it.fingerprint },
            descriptionMaxLines = Int.MAX_VALUE, titleMaxLines = 2,
        )
    }
    if (legacy) {
        NovaSecondaryButton(onClick = { editor = KeyAction.FROM_HOST }, enabled = enabled) {
            Text(stringResource(R.string.ssh_key_add_existing))
        }
    }
    if (selected != null) {
        CopyKeyButton(selected.publicKey, R.string.ssh_key_copy_public)
        KeyHint(R.string.ssh_key_authorize)
    }
    if (picking && editor == null) {
        val dismiss = { picking = false }
        NovaPickerSheet(dismiss, allowMedium = false) {
            NovaPickerHeader(stringResource(R.string.ssh_key_choose), null, dismiss, R.string.action_close)
            KeyList(keys, storageError, Modifier.weight(1f, fill = false), config.savedKey, picker = true, onChoose = ::use)
            KeyActions(keys.isEmpty()) { editor = it }
        }
    }
    editor?.let { action ->
        SshKeyEditor(action, repository, onDismiss = { editor = null }, onSaved = ::use, host = config)
    }
}

@Composable
private fun KeyActions(empty: Boolean, onClick: (KeyAction) -> Unit) {
    NovaSheetActions(Modifier.height(IntrinsicSize.Max)) {
        val action = Modifier.weight(1f).fillMaxHeight()
        NovaSheetButton(stringResource(R.string.ssh_key_generate), { onClick(KeyAction.GENERATE) }, action,
            icon = NovaIcons.Add, style = if (empty) NovaSheetButtonStyle.Primary else NovaSheetButtonStyle.Tonal)
        NovaSheetButton(stringResource(R.string.ssh_key_import), { onClick(KeyAction.IMPORT) }, action,
            icon = Icons.Outlined.FileOpen)
    }
}

@Composable
private fun KeyList(
    keys: List<SshKeyInfo>,
    storageError: Boolean,
    modifier: Modifier,
    selectedKey: SshKeyRef? = null,
    picker: Boolean = false,
    onChoose: (SshKeyInfo) -> Unit,
) {
    LazyColumn(modifier.fillMaxWidth()) {
        if (storageError) item {
            Box(Modifier.padding(NovaSpacing.md)) { KeyError(R.string.ssh_key_storage_error) }
        }
        if (keys.isEmpty() && !storageError) item {
            Column(Modifier.fillMaxWidth().padding(NovaSpacing.md), verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                Text(stringResource(R.string.ssh_key_empty), style = MaterialTheme.typography.titleMedium)
                KeyHint(R.string.ssh_key_local_notice)
            }
        }
        items(keys, key = { it.id }) { key ->
            val active = key.ref == selectedKey
            Row(
                Modifier.fillMaxWidth().heightIn(min = NovaSizes.hostCardMinHeight)
                    .clickable(enabled = !picker || key.available, role = Role.Button) { onChoose(key) }
                    .semantics { if (picker) selected = active }
                    .padding(horizontal = NovaSpacing.screenMargin, vertical = NovaSpacing.rowSpacing),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NovaSpacing.rowSpacing),
            ) {
                Icon(NovaIcons.Ssh, null, Modifier.size(20.dp), tint = NovaTheme.colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(key.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (key.publicKey.isNotEmpty()) {
                        Text(keyAlgorithmName(key.algorithm), style = MaterialTheme.typography.bodySmall,
                            color = NovaTheme.colors.textSecondary)
                        Text(key.fingerprint, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                            color = NovaTheme.colors.textSecondary)
                    }
                    if (!key.available) KeyError(R.string.ssh_key_unavailable)
                }
                if (active) Icon(Icons.Outlined.Check, null, tint = NovaTheme.colors.primary)
                else if (!picker) Icon(NovaIcons.ChevronRight, null, tint = NovaTheme.colors.textSecondary)
            }
            HorizontalDivider(Modifier.padding(horizontal = NovaSpacing.screenMargin), color = NovaTheme.colors.borderSubtle)
        }
    }
}

@Composable
private fun KeyDetails(repository: SshKeyRepository, key: SshKeyInfo, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var usage by remember(key.id) { mutableStateOf<SshKeyUsage?>(null) }
    var usageFailed by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var load by remember { mutableIntStateOf(0) }
    LaunchedEffect(key.id, load) {
        usageFailed = false
        usage = null
        try { usage = repository.usage(key.id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { usageFailed = true }
    }
    NovaPickerSheet(onDismiss, allowMedium = false) {
        NovaPickerHeader(key.label, null, onDismiss, R.string.action_close)
        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(NovaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(NovaSpacing.rowSpacing),
        ) {
            if (!key.available) KeyError(R.string.ssh_key_unavailable)
            Text(stringResource(R.string.ssh_key_saved_date, DateFormat.getDateFormat(context).format(Date(key.createdAt))),
                style = MaterialTheme.typography.bodySmall, color = NovaTheme.colors.textSecondary)
            if (key.publicKey.isNotEmpty()) {
                KeySummary(keyAlgorithmName(key.algorithm), key.fingerprint)
                CopyKeyButton(key.fingerprint, R.string.ssh_key_copy_fingerprint)
                HorizontalDivider()
                Text(stringResource(R.string.ssh_key_public), style = MaterialTheme.typography.labelLarge)
                Text(key.publicKey, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                if (key.available) {
                    CopyKeyButton(key.publicKey, R.string.ssh_key_copy_public)
                    KeyHint(R.string.ssh_key_authorize)
                }
            }
            HorizontalDivider()
            Text(stringResource(R.string.ssh_key_used_by), style = MaterialTheme.typography.labelLarge)
            when {
                usageFailed -> {
                    KeyError(R.string.ssh_key_usage_error)
                    TextButton(onClick = { load++ }) { Text(stringResource(R.string.action_retry)) }
                }
                usage != null -> Usage(checkNotNull(usage))
                else -> LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            error?.let { KeyError(it) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                NovaSecondaryButton(onClick = { error = null; rename = true }) {
                    Text(stringResource(R.string.action_rename))
                }
                NovaDestructiveButton(onClick = { error = null; confirm = true }, enabled = usage != null) {
                    Text(stringResource(R.string.action_delete))
                }
            }
        }
    }
    if (rename) {
        var label by remember { mutableStateOf(key.label) }
        AlertDialog(
            onDismissRequest = { if (!busy) rename = false },
            title = { Text(stringResource(R.string.ssh_key_rename)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    KeyLabel(label, !busy) { label = it }
                    error?.let { KeyError(it) }
                }
            },
            confirmButton = {
                NovaPrimaryButton(enabled = validKeyLabel(label) && !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            repository.rename(key.id, label.trim())
                            rename = false
                            error = null
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = R.string.ssh_key_save_error }
                        finally { busy = false }
                    }
                }) { Text(stringResource(R.string.action_save)) }
            },
            dismissButton = {
                NovaSecondaryButton(onClick = { rename = false; error = null }, enabled = !busy) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
    val links = usage
    if (confirm && links != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirm = false },
            title = { Text(stringResource(R.string.ssh_key_delete_title, key.label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                    Text(stringResource(R.string.ssh_key_delete_notice))
                    if (links.hosts.isNotEmpty() || links.incomplete) {
                        Text(stringResource(R.string.ssh_key_delete_hosts))
                        Usage(links)
                    }
                }
            },
            confirmButton = {
                NovaDestructiveButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            repository.delete(key.id, links)
                            onDismiss()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            error = R.string.ssh_key_delete_error
                            confirm = false
                            load++
                        } finally { busy = false }
                    }
                }) { Text(stringResource(R.string.ssh_key_delete)) }
            },
            dismissButton = {
                NovaSecondaryButton(onClick = { confirm = false }, enabled = !busy) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun Usage(usage: SshKeyUsage) {
    if (usage.incomplete) KeyError(R.string.ssh_key_usage_missing)
    else if (usage.hosts.isEmpty()) KeyHint(R.string.ssh_key_unused)
    usage.hosts.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun CopyKeyButton(value: String, @StringRes label: Int) {
    val context = LocalContext.current
    val name = stringResource(label)
    val copy = {
        val copied = runCatching {
            val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
            clipboard.setPrimaryClip(ClipData.newPlainText(name, value))
        }.isSuccess
        if (!copied || Build.VERSION.SDK_INT < 33) {
            Toast.makeText(context, if (copied) R.string.ssh_key_copied else R.string.ssh_key_copy_error, Toast.LENGTH_SHORT).show()
        }
    }
    if (label == R.string.ssh_key_copy_public) {
        NovaPrimaryButton(copy) {
            Icon(Icons.Outlined.ContentCopy, null, Modifier.size(18.dp))
            Spacer(Modifier.width(NovaSpacing.sm))
            Text(name)
        }
    } else {
        NovaNeutralButton(name, onClick = copy)
    }
}

@Composable
internal fun KeySummary(algorithm: String, fingerprint: String) {
    Text(algorithm, style = MaterialTheme.typography.titleMedium)
    Text(fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun KeyHint(@StringRes id: Int) {
    Text(stringResource(id), style = MaterialTheme.typography.bodySmall, color = NovaTheme.colors.textSecondary)
}

@Composable
internal fun KeyError(@StringRes id: Int) {
    Text(stringResource(id), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}
