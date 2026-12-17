// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.ui.NovaPickerHeader
import cc.galaxnet.novascale.ui.NovaPickerSheet
import cc.galaxnet.novascale.ui.NovaSheetActions
import cc.galaxnet.novascale.ui.NovaSheetButton
import cc.galaxnet.novascale.ui.NovaSheetButtonStyle
import cc.galaxnet.novascale.ui.NovaSizes
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaTheme
import cc.galaxnet.novascale.ui.NovaVisitSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun DesktopConnectionSheet(
    controller: DesktopController, port: String, setPort: (String) -> Unit, setupError: Boolean, exit: () -> Unit,
) {
    val target = controller.target
    val allowance by controller.app.desktopUsage.state.collectAsStateWithLifecycle()
    val entitlement by controller.app.billing.manager.state.collectAsStateWithLifecycle()
    val number = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val secrets = controller.secrets
    val scope = rememberCoroutineScope()
    var help by remember { mutableStateOf(false) }
    // These are scoped to one port in one open sheet. Never put a password
    // or the permission to store one into saved state.
    var password by remember(port) { mutableStateOf("") }
    var rememberPassword by remember(port) { mutableStateOf(false) }
    var saved by remember(port) { mutableStateOf(false) }
    var useSaved by remember(port) { mutableStateOf(false) }
    var any by remember { mutableStateOf(false) }
    var ready by remember(port) { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf(false) }
    var storageError by remember(port) { mutableStateOf(false) }
    LaunchedEffect(port) {
        try {
            any = secrets.any(target)
            saved = number != null && secrets.has(target, number)
            useSaved = saved && controller.error != R.string.desktop_wrong && password.isEmpty()
            ready = true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { storageError = true }
    }

    NovaPickerSheet(exit, allowMedium = false) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        fun finishEditing() {
            keyboard?.hide()
            focus.clearFocus()
        }
        val scroll = rememberScrollState()
        val error = if (setupError || allowance.storageError || storageError) R.string.desktop_storage else controller.error
        LaunchedEffect(error) { if (error != null) scroll.scrollTo(0) }
        // Scroll the header with the form so a landscape IME can leave room
        // for a whole input field above the fixed Connect action.
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll)) {
            NovaPickerHeader(stringResource(R.string.desktop_title), target.label, exit, R.string.desktop_close) {
                IconButton(onClick = { finishEditing(); help = true }) {
                    Icon(Icons.AutoMirrored.Outlined.HelpOutline, stringResource(R.string.desktop_setup_help), Modifier.size(20.dp))
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = NovaSpacing.screenMargin),
                verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
            ) {
                val direct = target.transport == SshTransport.DIRECT
                val route = stringResource(if (direct) R.string.desktop_direct else R.string.desktop_tailnet)
                Text("${target.address} · $route", style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, color = NovaTheme.colors.textSecondary)
                error?.let {
                    Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.desktop_guide), style = MaterialTheme.typography.bodySmall,
                    color = if (direct) NovaTheme.colors.statusWarning else NovaTheme.colors.textSecondary)

                DesktopFields(port, setPort, number == null && port.isNotEmpty(), !forgetting, useSaved) {
                    if (saved) DesktopCheck(R.string.desktop_saved, useSaved, !forgetting) {
                        useSaved = it
                        password = ""
                        rememberPassword = false
                    }
                    if (!useSaved) {
                        key(port) {
                            DesktopPassword(password, enabled = !forgetting && number != null, onDone = ::finishEditing) {
                                password = it
                                if (it.isEmpty()) rememberPassword = false
                            }
                        }
                        if (password.isNotEmpty()) {
                            DesktopCheck(R.string.desktop_save, rememberPassword, !forgetting) { rememberPassword = it }
                        }
                    }
                }
                if (any) TextButton(enabled = ready && !forgetting, onClick = {
                    finishEditing()
                    forgetting = true
                    scope.launch {
                        try {
                            secrets.forget(target)
                            saved = false
                            useSaved = false
                            any = false
                            password = ""
                            rememberPassword = false
                            storageError = false
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { storageError = true }
                        finally { forgetting = false }
                    }
                }) { Text(stringResource(R.string.desktop_forget)) }
            }
            if (!entitlement.hasPro && entitlement.initialized && allowance.loaded) {
                val remaining = allowance.remaining
                NovaVisitSummary(
                    pluralStringResource(R.plurals.desktop_visits_left_today, remaining, remaining),
                    exhausted = remaining == 0, details = stringResource(R.string.desktop_visit_details),
                    explanation = stringResource(R.string.desktop_remaining, remaining, allowance.reserved), day = allowance.day,
                )
            }
        }
        NovaSheetActions {
            NovaSheetButton(
                stringResource(R.string.desktop_connect), icon = Icons.Outlined.DesktopWindows,
                onClick = {
                    finishEditing()
                    number?.let { controller.connect(it, password, useSaved, rememberPassword && password.isNotEmpty()) }
                    password = ""
                    rememberPassword = false
                },
                modifier = Modifier.weight(1f), style = NovaSheetButtonStyle.Primary,
                enabled = ready && !forgetting && number != null && entitlement.initialized && allowance.loaded,
            )
        }
        if (help) DesktopSetupHelp(target.savedHost) { help = false }
    }
}

@Composable
private fun DesktopFields(
    port: String, setPort: (String) -> Unit, invalid: Boolean, enabled: Boolean, useSaved: Boolean,
    login: @Composable ColumnScope.() -> Unit,
) {
    @Composable
    fun Port(modifier: Modifier) {
        OutlinedTextField(
            port, { if (it.length <= 5 && it.all { digit -> digit in '0'..'9' }) setPort(it) },
            modifier, singleLine = true, enabled = enabled, isError = invalid,
            label = { Text(stringResource(R.string.desktop_port)) },
            supportingText = if (invalid) ({ Text(stringResource(R.string.validation_port)) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number,
                imeAction = if (useSaved) ImeAction.Done else ImeAction.Next),
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        if (maxWidth >= 430.dp * scale) {
            Row(horizontalArrangement = Arrangement.spacedBy(NovaSpacing.rowSpacing)) {
                Port(Modifier.width(164.dp * scale))
                Column(Modifier.weight(1f), content = login)
            }
        } else {
            Column {
                Port(Modifier.fillMaxWidth())
                Spacer(Modifier.height(NovaSpacing.sm))
                login()
            }
        }
    }
}

@Composable
private fun DesktopPassword(value: String, enabled: Boolean, onDone: () -> Unit, update: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { visible = false }
    OutlinedTextField(
        value, { if (it.length <= 4096) update(it) }, Modifier.fillMaxWidth(), singleLine = true, enabled = enabled,
        label = { Text(stringResource(R.string.desktop_password)) },
        supportingText = if (value.isEmpty()) ({ Text(stringResource(R.string.desktop_prompt)) }) else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false,
            imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, enabled = enabled) {
                Icon(if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    stringResource(if (visible) R.string.ssh_hide_password else R.string.ssh_show_password))
            }
        },
    )
}

@Composable
private fun DesktopCheck(label: Int, checked: Boolean, enabled: Boolean, toggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = toggle)
            .heightIn(min = NovaSizes.minimumTouchTarget),
        horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun DesktopSetupHelp(savedHost: Boolean, dismiss: () -> Unit) {
    val context = LocalContext.current
    fun open(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
            .onFailure { Toast.makeText(context, R.string.legal_link_unavailable, Toast.LENGTH_SHORT).show() }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.desktop_setup_help)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.desktop_setup_instructions))
                TextButton(onClick = {
                    open(if (savedHost) "https://rustdesk.com/docs/en/self-host/client-configuration/advanced-settings/#direct-server"
                        else "https://tailscale.com/docs/solutions/access-remote-desktops-with-rustdesk")
                }) { Text(stringResource(R.string.desktop_setup)) }
                if (!savedHost) TextButton(onClick = { open("https://www.youtube.com/watch?v=27apZcZrwks") }) {
                    Text(stringResource(R.string.desktop_tutorial))
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.action_done)) } },
    )
}
