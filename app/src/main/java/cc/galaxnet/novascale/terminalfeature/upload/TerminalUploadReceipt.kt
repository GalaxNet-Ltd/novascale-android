/* Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale.terminalfeature.upload

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.NovaSheetButton
import cc.galaxnet.novascale.ui.NovaSheetButtonStyle
import cc.galaxnet.novascale.ui.NovaSpacing
import kotlinx.coroutines.launch

/** Upload, Copy path and Paste are independent user actions. Keep the path out of saved state. */
@Composable
internal fun TerminalUploadReceipt(
    upload: TerminalUploadState,
    canPaste: Boolean,
    onPaste: (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val error = upload.error
    val path = upload.path.takeIf { error == null }
    if (path == null && error == null) return
    val context = LocalContext.current
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val pasteText = remember(path) { path?.let(::uploadPathForPaste) }
    var actionError by remember(upload) { mutableStateOf<Int?>(null) }
    fun showError(message: Int) {
        actionError = message
        scope.launch { scroll.scrollTo(0) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (path != null) R.string.herdr_core_uploaded else R.string.herdr_core_upload)) },
        text = {
            Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(NovaSpacing.rowSpacing)) {
                if (error != null) Text(stringResource(error))
                if (path != null) {
                    val message = actionError ?: R.string.herdr_upload_paste_unavailable.takeUnless { canPaste }
                    if (message != null) Text(
                        stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                    )
                    Text(path, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        },
        confirmButton = {
            if (path == null) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
            } else {
                NovaSheetButton(
                    label = stringResource(R.string.herdr_upload_paste_path),
                    icon = Icons.Outlined.ContentPaste,
                    style = NovaSheetButtonStyle.Primary,
                    enabled = canPaste && pasteText != null,
                    onClick = {
                        if (pasteText != null && onPaste(pasteText)) onDismiss()
                        else showError(R.string.herdr_upload_paste_unavailable)
                    },
                )
            }
        },
        dismissButton = {
            if (path != null) NovaSheetButton(
                label = stringResource(R.string.copy_path),
                icon = Icons.Outlined.ContentCopy,
                onClick = {
                    if (copyUploadPath(context, path)) onDismiss()
                    else showError(R.string.herdr_upload_copy_failed)
                },
            )
        },
    )
}
