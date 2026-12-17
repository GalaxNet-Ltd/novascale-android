// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.core.net.toUri
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.files.FilePreviewSettings
import cc.galaxnet.novascale.files.LinkedSftp
import cc.galaxnet.novascale.files.LinkedSftpHost
import cc.galaxnet.novascale.files.SftpLink
import cc.galaxnet.novascale.terminal.NovaTerminalView
import cc.galaxnet.novascale.terminal.TerminalLink
import cc.galaxnet.novascale.terminalfeature.TerminalLinkTarget.Kind
import cc.galaxnet.novascale.ui.NovaPickerHeader
import cc.galaxnet.novascale.ui.NovaPickerSheet
import cc.galaxnet.novascale.ui.NovaSheetActions
import cc.galaxnet.novascale.ui.NovaSheetButton
import cc.galaxnet.novascale.ui.NovaSheetButtonStyle
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaTheme

internal class TerminalLinkOptions(
    val preview: FilePreviewSettings = FilePreviewSettings(),
    val openBrowser: ((String) -> Unit)? = null,
)

private class LinkMenu(
    val target: TerminalLinkTarget,
    val click: (() -> Unit)?,
    val sftp: TerminalLinkTarget.SftpDestination?,
)

/** The caller keys this composition to the presented shell or Herdr pane. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun terminalLinks(
    view: NovaTerminalView?,
    options: TerminalLinkOptions,
    fileHost: () -> LinkedSftpHost?,
): (TerminalLink) -> Unit {
    val context = LocalContext.current
    val ime = WindowInsets.isImeVisible
    val linkLabel = stringResource(R.string.terminal_link_title)
    var menu by remember { mutableStateOf<LinkMenu?>(null) }
    var file by remember { mutableStateOf<SftpLink?>(null) }
    var restoreFocus by remember { mutableStateOf(false) }
    var restoreKeyboard by remember { mutableStateOf(false) }

    fun close() {
        menu = null
        file = null
        if (restoreFocus || restoreKeyboard) view?.post {
            if (view.isAttachedToWindow && view.isShown) view.requestTerminalInput(restoreKeyboard)
        }
    }

    fun unavailable() = Toast.makeText(context, R.string.terminal_link_unavailable, Toast.LENGTH_SHORT).show()
    fun launch(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) { unavailable() }
        catch (_: SecurityException) { unavailable() }
    }

    fun copy(value: String) {
        val clip = ClipData.newPlainText(linkLabel, value)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        close()
    }

    fun open(current: LinkMenu) {
        menu = null
        val target = current.target
        when (target.kind) {
            Kind.WEB, Kind.MAIL -> {
                val action = if (target.kind == Kind.MAIL) Intent.ACTION_SENDTO else Intent.ACTION_VIEW
                launch(Intent(action, target.raw.toUri().normalizeScheme()))
            }
            Kind.FILE -> {
                val host = fileHost()?.takeIf { it.config.host == current.sftp?.address }
                if (host == null) { unavailable(); close() }
                else file = SftpLink(host, requireNotNull(target.path), options.preview.sizeLimit.maximumBytes)
            }
            Kind.COPY_ONLY -> Unit
        }
    }

    file?.let { LinkedSftp(it, options.preview, ::close) }
    menu?.let { current ->
        val target = current.target
        NovaPickerSheet(onDismiss = ::close, allowMedium = false) {
            NovaPickerHeader(linkLabel, current.sftp?.address, ::close, R.string.action_close)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(horizontal = NovaSpacing.screenMargin)) {
                // Keep the actual destination visible even when the terminal label says something else.
                Text(target.raw, Modifier.fillMaxWidth().padding(vertical = NovaSpacing.sm),
                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                    color = NovaTheme.colors.textSecondary)
                when (target.kind) {
                    Kind.WEB -> {
                        NovaSheetButton(stringResource(R.string.terminal_link_external), { open(current) },
                            Modifier.fillMaxWidth(), icon = Icons.AutoMirrored.Outlined.OpenInNew, style = NovaSheetButtonStyle.Tonal)
                        options.openBrowser?.let { browser ->
                            val address = remember(target) { target.browserAddress() }
                            NovaSheetButton(stringResource(R.string.terminal_link_browser),
                                onClick = {
                                    if (address != null) {
                                        menu = null
                                        browser(address)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(), style = NovaSheetButtonStyle.Tonal, enabled = address != null)
                            if (address == null) LinkNote(stringResource(R.string.terminal_link_browser_local))
                        }
                    }
                    Kind.MAIL -> NovaSheetButton(stringResource(R.string.terminal_link_mail), { open(current) },
                        Modifier.fillMaxWidth(), icon = Icons.Outlined.Email, style = NovaSheetButtonStyle.Primary)
                    Kind.FILE -> {
                        if (current.sftp != null) {
                            if (current.sftp.needsConfirmation) {
                                LinkNote(stringResource(R.string.terminal_link_confirm_host, current.sftp.address))
                            }
                            NovaSheetButton(stringResource(R.string.terminal_link_sftp), { open(current) },
                                Modifier.fillMaxWidth(), icon = Icons.Outlined.FolderOpen, style = NovaSheetButtonStyle.Primary)
                        } else LinkNote(stringResource(R.string.terminal_link_wrong_host))
                    }
                    Kind.COPY_ONLY -> Unit
                }
                current.click?.let { click ->
                    NovaSheetButton(stringResource(R.string.terminal_link_click), { click(); close() },
                        Modifier.fillMaxWidth(), icon = Icons.Outlined.TouchApp)
                }
            }
            NovaSheetActions(Modifier.height(IntrinsicSize.Max)) {
                val action = Modifier.weight(1f).fillMaxHeight()
                if (target.kind == Kind.FILE) {
                    NovaSheetButton(stringResource(R.string.copy_path),
                        onClick = { copy(requireNotNull(target.path)) }, modifier = action)
                }
                val copyOnly = target.kind == Kind.COPY_ONLY
                NovaSheetButton(stringResource(R.string.browser_copy_link),
                    icon = if (copyOnly) Icons.Outlined.Link else null,
                    onClick = { copy(target.raw) }, modifier = action,
                    style = if (copyOnly) NovaSheetButtonStyle.Primary else NovaSheetButtonStyle.Neutral)
                if (target.kind == Kind.WEB || target.kind == Kind.MAIL) {
                    NovaSheetButton(stringResource(R.string.browser_share), onClick = {
                        menu = null
                        launch(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, target.raw), null))
                    }, modifier = action)
                }
            }
        }
    }

    return { event ->
        val target = TerminalLinkTarget.parse(event.uri)
        if (target == null) unavailable()
        else {
            restoreFocus = view?.hasFocus() == true
            restoreKeyboard = ime
            val host = if (target.kind == Kind.FILE) fileHost() else null
            val sftp = host?.let { target.sftpDestination(it.config.host, it.aliases()) }
            val current = LinkMenu(target, event.sendClick, sftp)
            if (event.direct && (target.kind == Kind.WEB || target.kind == Kind.MAIL || sftp?.needsConfirmation == false))
                open(current)
            else menu = current
        }
    }
}

@Composable
private fun LinkNote(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(vertical = NovaSpacing.xs),
        style = MaterialTheme.typography.bodyMedium, color = NovaTheme.colors.textSecondary)
}
