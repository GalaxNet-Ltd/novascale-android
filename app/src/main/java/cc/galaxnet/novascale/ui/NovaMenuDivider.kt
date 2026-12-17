// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Separate groups of related menu actions, aligned with the menu text. */
@Composable
internal fun NovaMenuDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(MenuDefaults.DropdownMenuItemContentPadding).padding(vertical = NovaSpacing.xs),
        color = NovaTheme.colors.borderSubtle,
    )
}
