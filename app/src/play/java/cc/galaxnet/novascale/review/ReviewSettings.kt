// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.review

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.core.net.toUri
import cc.galaxnet.novascale.BuildConfig
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.SettingsDivider
import cc.galaxnet.novascale.SettingsExternalLink
import cc.galaxnet.novascale.SettingsGroup
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaTheme
import kotlinx.coroutines.launch

private const val SUPPORT_ADDRESS = "nova-support@galaxnet.cc"

@Composable
internal fun ReviewSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var storeUnavailable by remember { mutableStateOf(false) }
    var emailUnavailable by remember { mutableStateOf(false) }
    SettingsGroup(R.string.review_feedback) {
        SettingsExternalLink(R.string.review_on_play, Icons.Outlined.RateReview, NovaTheme.colors.menuSupport) {
            // Explicit actions must work even when Play suppresses the in-app card.
            val id = BuildConfig.APPLICATION_ID.removeSuffix(".debug")
            val listing = "https://play.google.com/store/apps/details?id=$id".toUri()
            storeUnavailable = !context.open(Intent(Intent.ACTION_VIEW, listing).setPackage("com.android.vending")) &&
                !context.open(Intent(Intent.ACTION_VIEW, listing))
            if (!storeUnavailable) scope.launch { context.rateManager().recordAttempt() }
        }
        if (storeUnavailable) Unavailable(stringResource(R.string.review_store_unavailable))
        SettingsDivider()
        SettingsExternalLink(R.string.review_email, Icons.Outlined.Email, NovaTheme.colors.menuPrimary, SUPPORT_ADDRESS) {
            emailUnavailable = !context.open(Intent(Intent.ACTION_SENDTO, "mailto:$SUPPORT_ADDRESS".toUri()))
        }
        if (emailUnavailable) Unavailable(stringResource(R.string.review_email_unavailable, SUPPORT_ADDRESS))
    }
}

@Composable
private fun Unavailable(message: String) {
    SelectionContainer {
        Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = NovaSpacing.md, vertical = NovaSpacing.sm)
                .semantics { liveRegion = LiveRegionMode.Polite })
    }
}

private fun Context.open(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
