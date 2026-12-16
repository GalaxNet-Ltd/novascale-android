/* Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale.herdr

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaPickerHeader
import cc.galaxnet.novascale.ui.NovaPickerSheet
import cc.galaxnet.novascale.ui.NovaVisitSummary

// The status bar stays above the terminal while the navigation bar sits on the app sheet.
internal val LocalHerdrTerminalBackground = staticCompositionLocalOf<Color?> { null }

/** Keep the list flexible (weight with fill = false) and the footer inside the visible sheet. */
@Composable
internal fun HerdrPickerSheet(
    title: String,
    onDismiss: () -> Unit,
    dismissLabel: Int = R.string.action_done,
    hostName: String? = null,
    onRefresh: (() -> Unit)? = null,
    onAdvanced: (() -> Unit)? = null,
    busy: Boolean = false,
    allowanceContent: @Composable () -> Unit = {},
    allowMedium: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    NovaPickerSheet(onDismiss, statusBarBackground = LocalHerdrTerminalBackground.current, allowMedium = allowMedium) {
        NovaPickerHeader(title, hostName, onDismiss, dismissLabel) {
            if (onRefresh != null) IconButton(onClick = onRefresh, enabled = !busy) {
                Icon(Icons.Outlined.Refresh, stringResource(R.string.herdr_refresh), Modifier.size(20.dp))
            }
            if (onAdvanced != null) IconButton(onClick = onAdvanced, enabled = !busy) {
                Icon(NovaIcons.NavigationSettings, stringResource(R.string.herdr_advanced), Modifier.size(20.dp))
            }
        }
        allowanceContent()
        content()
    }
}

/** One accessible action opens the full shared visit policy without disturbing session selection. */
@Composable
internal fun HerdrVisitSummary(remaining: Int, reserved: Int, day: Long) {
    val summary = if (remaining == 0) stringResource(R.string.herdr_visits_none_today)
        else pluralStringResource(R.plurals.herdr_visits_left_today, remaining, remaining)
    NovaVisitSummary(
        summary, exhausted = remaining == 0, details = stringResource(R.string.herdr_visit_details),
        explanation = stringResource(R.string.pro_herdr_remaining, remaining, reserved), day = day,
    )
}
