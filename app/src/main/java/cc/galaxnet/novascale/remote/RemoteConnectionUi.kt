/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.remote

import cc.galaxnet.novascale.ui.NovaSecondaryButton

import cc.galaxnet.novascale.ui.NovaPrimaryButton

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaModalSheet
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.nativecore.ShellOptions

@Composable
internal fun SshFormSheet(
    title: String,
    saving: Boolean,
    saveEnabled: Boolean,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    error: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Flinging a long form to its edge should never drag the sheet away.
    NovaModalSheet(onDismiss, gesturesEnabled = false, dismissEnabled = !saving) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = NovaSpacing.md, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onDismiss, enabled = !saving) {
                Icon(NovaIcons.Close, stringResource(R.string.action_close))
            }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            NovaPrimaryButton(onClick = onSave, enabled = saveEnabled && !saving) {
                Text(stringResource(R.string.action_save))
            }
        }
        if (error != null) {
            Text(error, Modifier.padding(horizontal = NovaSpacing.md).padding(bottom = NovaSpacing.sm),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        HorizontalDivider()
        Column(Modifier.weight(1f).fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(NovaSpacing.md), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SshSecretField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    passphrase: Boolean = false,
) {
    var visible by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { visible = false }
    val action = if (passphrase) {
        if (visible) R.string.ssh_hide_passphrase else R.string.ssh_show_passphrase
    } else {
        if (visible) R.string.ssh_hide_password else R.string.ssh_show_password
    }
    OutlinedTextField(
        value, onValueChange, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(stringResource(if (passphrase) R.string.label_key_passphrase else R.string.label_password)) },
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, enabled = enabled) {
                Icon(if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, stringResource(action))
            }
        },
    )
}

@Composable
internal fun RemoteConnectionForm(
    config: RemoteConnectionConfig,
    onConfigChange: (RemoteConnectionConfig) -> Unit,
    peers: List<TailnetPeer>,
    enabled: Boolean,
    showHostField: Boolean = true,
) {
    var peerMenu by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (peers.isNotEmpty()) {
            Box {
                TextButton(onClick = { peerMenu = true }, enabled = enabled) {
                    Text(stringResource(R.string.choose_tailnet_peers, peers.size))
                }
                DropdownMenu(expanded = peerMenu, onDismissRequest = { peerMenu = false }) {
                    peers.forEach { peer ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(peer.displayName)
                                    Text(
                                        peer.dnsName ?: peer.addresses.firstOrNull().orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            },
                            onClick = {
                                val host = peer.dnsName ?: peer.addresses.firstOrNull().orEmpty()
                                if (host.isNotEmpty()) onConfigChange(config.copy(host = host.trimEnd('.')))
                                peerMenu = false
                            },
                        )
                    }
                }
            }
        }
        @Composable
        fun Username(modifier: Modifier) {
            OutlinedTextField(
                value = config.username,
                onValueChange = { onConfigChange(config.copy(username = it)) },
                modifier = modifier, enabled = enabled, singleLine = true,
                label = { Text(stringResource(R.string.label_ssh_username)) },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (showHostField) {
                OutlinedTextField(
                    value = config.host,
                    onValueChange = { onConfigChange(config.copy(host = it)) },
                    modifier = Modifier.weight(1f), enabled = enabled, singleLine = true,
                    label = { Text(stringResource(R.string.label_host)) },
                )
            } else {
                Username(Modifier.weight(1f))
            }
            OutlinedTextField(
                value = config.port,
                onValueChange = { onConfigChange(config.copy(port = it.filter(Char::isDigit).take(5))) },
                modifier = Modifier.width(100.dp), enabled = enabled, singleLine = true,
                label = { Text(stringResource(R.string.label_port)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        if (showHostField) Username(Modifier.fillMaxWidth())
        Text(stringResource(R.string.label_authentication), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AuthenticationKind.entries.forEach { kind ->
                FilterChip(
                    selected = config.authenticationKind == kind,
                    onClick = { onConfigChange(config.copy(authenticationKind = kind)) },
                    enabled = enabled,
                    label = {
                        Text(stringResource(
                            when (kind) {
                                AuthenticationKind.NONE -> R.string.auth_none
                                AuthenticationKind.PASSWORD -> R.string.auth_password
                                AuthenticationKind.PRIVATE_KEY -> R.string.auth_key_short
                            },
                        ))
                    },
                )
            }
        }
        if (config.authenticationKind == AuthenticationKind.NONE) {
            Text(
                stringResource(R.string.auth_none_description),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (config.authenticationKind == AuthenticationKind.PASSWORD) {
            SshSecretField(config.password, { onConfigChange(config.copy(password = it)) }, enabled)
        }
        if (config.authenticationKind == AuthenticationKind.PRIVATE_KEY) {
            OutlinedTextField(
                value = config.privateKey,
                onValueChange = { onConfigChange(config.copy(privateKey = it)) },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                minLines = 4,
                maxLines = 8,
                label = { Text(stringResource(R.string.label_openssh_private_key)) },
                supportingText = { Text(stringResource(R.string.private_key_storage_description)) },
            )
            SshSecretField(config.passphrase, { onConfigChange(config.copy(passphrase = it)) }, enabled, passphrase = true)
        }
        val options = config.shellOptions
        fun changeOptions(value: ShellOptions) = onConfigChange(config.copy(shellOptions = value))
        Text(stringResource(R.string.shell_startup), style = MaterialTheme.typography.labelLarge)
        Text(stringResource(R.string.shell_startup_help), style = MaterialTheme.typography.bodySmall)
        ShellDetectionSetting(
            tool = "tmux", enabled = enabled, checked = options.tmux, path = options.tmuxPath,
            onChecked = { changeOptions(options.copy(tmux = it)) },
            onPath = { changeOptions(options.copy(tmuxPath = it)) },
        )
        ShellDetectionSetting(
            tool = stringResource(R.string.shell_herdr_tui), enabled = enabled, checked = options.herdr, path = options.herdrPath,
            onChecked = { changeOptions(options.copy(herdr = it)) },
            onPath = { changeOptions(options.copy(herdrPath = it)) },
        )
    }
}

@Composable
private fun ShellDetectionSetting(
    tool: String, enabled: Boolean, checked: Boolean, path: String,
    onChecked: (Boolean) -> Unit, onPath: (String) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(
            value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChecked,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.shell_detect, tool), Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
    if (checked) {
        val invalid = !ShellOptions.validPath(path)
        OutlinedTextField(
            path, { onPath(it.take(4096)) }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
            label = { Text(stringResource(R.string.shell_path, tool)) },
            isError = invalid,
            supportingText = { Text(stringResource(if (invalid) R.string.shell_path_invalid else R.string.shell_path_hint)) },
        )
    }
}

@Composable
internal fun HostKeyConfirmationDialog(
    prompt: HostKeyPrompt,
    endpoint: String,
    onTrust: () -> Unit,
    onReject: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onReject,
        title = {
            Text(stringResource(
                if (prompt.changed) R.string.host_key_changed_title else R.string.trust_host_key_title,
            ))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (prompt.changed) {
                        stringResource(R.string.host_key_changed_description, endpoint)
                    } else {
                        stringResource(R.string.host_key_verify_description, endpoint)
                    },
                )
                prompt.algorithm?.let { Text(stringResource(R.string.host_key_algorithm, it)) }
                Text(prompt.fingerprint, style = MaterialTheme.typography.bodySmall)
                prompt.expectedFingerprint?.let {
                    Text(
                        stringResource(R.string.host_key_previously_trusted, it),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            NovaPrimaryButton(onClick = onTrust) {
                Text(stringResource(
                    if (prompt.changed) R.string.trust_new_key else R.string.trust_and_reconnect,
                ))
            }
        },
        dismissButton = {
            NovaSecondaryButton(onClick = onReject) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
