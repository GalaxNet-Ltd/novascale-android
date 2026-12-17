// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.NovaPickerHeader
import cc.galaxnet.novascale.ui.NovaPickerSheet
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaTheme

private val SshExchange.summary: Int get() = when (this) {
    SshExchange.HYBRID -> R.string.ssh_security_hybrid
    SshExchange.CLASSICAL -> R.string.ssh_security_classical
    SshExchange.UNCONFIRMED -> R.string.ssh_security_unknown
}

@Composable
internal fun SshSecurityIndicator(
    security: SshSecurity?,
    hybrid: Color = NovaTheme.colors.statusConnected,
    other: Color = NovaTheme.colors.textSecondary,
    size: Int = 14,
) {
    if (security == null) return
    val isHybrid = security.exchange == SshExchange.HYBRID
    Icon(
        if (isHybrid) Icons.Outlined.VerifiedUser else Icons.Outlined.Shield,
        stringResource(security.exchange.summary),
        modifier = Modifier.size(size.dp),
        tint = if (isHybrid) hybrid else other,
    )
}

@Composable
internal fun SshSecurityMenuItem(security: SshSecurity?, onClick: () -> Unit) {
    if (security == null) return
    DropdownMenuItem(
        trailingIcon = { SshSecurityIndicator(security, size = 22) },
        text = {
            Column(Modifier.padding(vertical = NovaSpacing.xs)) {
                Text(stringResource(R.string.ssh_security_title))
                val subtitle = if (security.exchange == SshExchange.HYBRID) R.string.ssh_security_pqc
                    else security.exchange.summary
                Text(stringResource(subtitle), style = MaterialTheme.typography.bodySmall,
                    color = NovaTheme.colors.textSecondary)
            }
        },
        onClick = onClick,
    )
}

/** Recomposition follows rekeys while a tab change or reconnect dismisses the old sheet. */
@Composable
internal fun rememberSshSecuritySheet(security: SshSecurity?, host: String): () -> Unit {
    var showing by remember(security?.sessionId) { mutableStateOf(false) }
    if (showing && security != null) {
        SshSecuritySheet(security, host, onDismiss = { showing = false })
    }
    return { showing = true }
}

@Composable
private fun SshSecuritySheet(info: SshSecurity, host: String, onDismiss: () -> Unit) {
    NovaPickerSheet(onDismiss, allowMedium = false) {
        NovaPickerHeader(stringResource(R.string.ssh_security_title), host, onDismiss, R.string.action_close)
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(horizontal = NovaSpacing.screenMargin).padding(top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SshSecurityIndicator(info, size = 28)
                Text(stringResource(info.exchange.summary), modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
            }
            Text(stringResource(when (info.exchange) {
                SshExchange.HYBRID -> R.string.ssh_security_hybrid_help
                SshExchange.CLASSICAL -> R.string.ssh_security_classical_help
                SshExchange.UNCONFIRMED -> R.string.ssh_security_unknown_help
            }), style = MaterialTheme.typography.bodyMedium, color = NovaTheme.colors.textSecondary)
            HorizontalDivider()
            SecurityField(R.string.ssh_security_kex, info.kex)
            if (info.initialKex.isNotBlank() && info.initialKex != info.kex) {
                val initial = sshExchange(info.initialKex)
                val value = if (initial == info.exchange) info.initialKex
                    else stringResource(initial.summary) + "\n" + info.initialKex
                SecurityField(R.string.ssh_security_initial, value)
            }
            SecurityField(R.string.ssh_security_host, info.hostKeyAlgorithm)
            SecurityField(R.string.ssh_security_fingerprint, info.hostFingerprint)
            HorizontalDivider()
            SecurityField(R.string.ssh_security_cipher, info.clientCipher, info.serverCipher)
            SecurityField(R.string.ssh_security_integrity, sshIntegrity(info.clientCipher, info.clientMac),
                sshIntegrity(info.serverCipher, info.serverMac))
            SecurityField(R.string.ssh_security_compression, info.clientCompression, info.serverCompression)
            SecurityField(R.string.ssh_security_strict, when (info.strictKex) {
                true -> stringResource(R.string.ssh_security_enabled)
                false -> stringResource(R.string.ssh_security_disabled)
                null -> ""
            })
            if (info.strictKex != null) SecurityField(R.string.ssh_security_rekeys, info.rekeyCount.toString())
        }
    }
}

@Composable
private fun SecurityField(@StringRes label: Int, outgoing: String, incoming: String = outgoing) {
    val unknown = stringResource(R.string.ssh_security_no_value)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = NovaTheme.colors.textSecondary)
        val value = if (outgoing == incoming) outgoing.ifEmpty { unknown } else
            stringResource(R.string.ssh_security_directions, outgoing.ifEmpty { unknown }, incoming.ifEmpty { unknown })
        SelectionContainer {
            Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        }
    }
}
