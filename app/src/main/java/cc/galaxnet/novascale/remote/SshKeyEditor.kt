// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.NovaNeutralButton
import cc.galaxnet.novascale.ui.NovaPrimaryButton
import cc.galaxnet.novascale.ui.NovaSpacing

internal enum class KeyAction { GENERATE, IMPORT, FROM_HOST }

private val generationAlgorithms = listOf("ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "ssh-ed25519")

internal fun keyAlgorithmName(wire: String) = when (wire) {
    "ecdsa-sha2-nistp256" -> "ECDSA P-256"
    "ecdsa-sha2-nistp384" -> "ECDSA P-384"
    "ecdsa-sha2-nistp521" -> "ECDSA P-521"
    "ssh-ed25519" -> "Ed25519"
    "ssh-rsa" -> "RSA"
    else -> wire
}

internal fun validKeyLabel(text: String) = text.length in 1..128 && text.isNotBlank() && text.none(Char::isISOControl)

@Composable
internal fun KeyLabel(value: String, enabled: Boolean, onEdit: (String) -> Unit) {
    val invalid = value.isNotEmpty() && !validKeyLabel(value)
    OutlinedTextField(
        value, onEdit, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(stringResource(R.string.ssh_key_label)) },
        isError = invalid,
        supportingText = if (invalid) ({ Text(stringResource(R.string.ssh_key_label_error)) }) else null,
    )
}

@Composable
internal fun SshKeyEditor(
    action: KeyAction,
    repository: SshKeyRepository,
    onDismiss: () -> Unit,
    onSaved: (SshKeyInfo) -> Unit,
    host: RemoteConnectionConfig? = null,
) {
    // A cancelled sheet must not retain decrypted material in the activity's ViewModelStore.
    val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
    DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
    val model = viewModel<SshKeyEditorViewModel>(viewModelStoreOwner = owner) { SshKeyEditorViewModel(repository) }
    val state by model.state.collectAsStateWithLifecycle()
    var label by remember { mutableStateOf("") }
    var algorithm by remember { mutableStateOf(generationAlgorithms.first()) }
    val generate = action == KeyAction.GENERATE
    val duplicate = state.duplicate
    val busy = state.saving || state.reading || state.savedKey != null

    LaunchedEffect(state.savedKey) { state.savedKey?.let(onSaved) }
    LaunchedEffect(model) {
        if (action == KeyAction.FROM_HOST) model.fromHost(checkNotNull(host))
    }
    SshFormSheet(
        title = stringResource(when (action) {
            KeyAction.GENERATE -> R.string.ssh_key_generate_title
            KeyAction.IMPORT -> R.string.ssh_key_import_title
            KeyAction.FROM_HOST -> R.string.ssh_key_add_existing
        }),
        saving = state.saving,
        saveEnabled = !busy && (duplicate?.available ?: (validKeyLabel(label) && (generate || state.algorithm != null))),
        onDismiss = onDismiss,
        onSave = { model.save(label, algorithm.takeIf { generate }) },
        error = state.error?.let { stringResource(it) },
        saveLabel = stringResource(when {
            duplicate == null -> R.string.action_save
            host == null -> R.string.ssh_key_view
            else -> R.string.ssh_key_use
        }),
        secure = !generate,
    ) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (generate) {
            KeyLabel(label, !busy) { label = it }
            Text(stringResource(R.string.ssh_key_algorithm), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                generationAlgorithms.forEach { type ->
                    FilterChip(
                        selected = type == algorithm, enabled = !busy, onClick = { algorithm = type },
                        label = { Text(keyAlgorithmName(type)) },
                    )
                }
            }
            KeyHint(R.string.ssh_key_generation_notice)
        } else {
            if (action == KeyAction.IMPORT || state.error != null && !state.locked) {
                ImportSource(model, !busy)
            }
            if (state.locked) UnlockKey(model)
            if (state.algorithm != null) {
                KeySummary(keyAlgorithmName(checkNotNull(state.algorithm)), checkNotNull(state.fingerprint))
                if (duplicate != null) {
                    Text(stringResource(R.string.ssh_key_duplicate, duplicate.label))
                    if (!duplicate.available) KeyError(R.string.ssh_key_duplicate_unavailable)
                } else {
                    KeyLabel(label, !busy) { label = it }
                    KeyHint(if (state.encrypted) R.string.ssh_key_encrypted_notice else R.string.ssh_key_local_notice)
                }
            }
        }
    }
}

@Composable
private fun ImportSource(model: SshKeyEditorViewModel, enabled: Boolean) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.openDocument(context, uri)
    }
    KeyHint(R.string.ssh_key_import_formats)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
    ) {
        NovaPrimaryButton(enabled = enabled, onClick = {
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                model.readFailed()
            } catch (_: SecurityException) {
                model.readFailed()
            }
        }) { Text(stringResource(R.string.ssh_key_choose_file)) }
        NovaNeutralButton(stringResource(R.string.ssh_key_paste), onClick = { model.paste(context) }, enabled = enabled)
    }
}

@Composable
private fun UnlockKey(model: SshKeyEditorViewModel) {
    // Intentionally unsaved and always masked. Discard even a failed attempt.
    var passphrase by remember { mutableStateOf("") }
    fun unlock() {
        if (passphrase.isNotEmpty()) {
            model.unlock(passphrase)
            passphrase = ""
        }
    }
    OutlinedTextField(
        passphrase, { passphrase = it }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(stringResource(R.string.ssh_key_passphrase)) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { unlock() }),
    )
    NovaPrimaryButton(onClick = ::unlock, enabled = passphrase.isNotEmpty()) {
        Text(stringResource(R.string.ssh_key_unlock))
    }
}
