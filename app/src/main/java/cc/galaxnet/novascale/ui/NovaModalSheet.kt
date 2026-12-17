// Copyright (C) 2026 NovaScale contributors; SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.ui

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy

/** A bounded large sheet keeps the backdrop and its fixed actions visible. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NovaModalSheet(
    onDismiss: () -> Unit,
    gesturesEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    confirmDismiss: () -> Boolean = { true },
    secure: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val canDismiss by rememberUpdatedState { dismissEnabled && confirmDismiss() }
    val sheetHeight = LocalConfiguration.current.screenHeightDp.dp * .9f
    ModalBottomSheet(onDismissRequest = { if (canDismiss()) onDismiss() },
        properties = ModalBottomSheetProperties(
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        ),
        sheetGesturesEnabled = gesturesEnabled,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || canDismiss() }),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = null) {
        Column(Modifier.height(sheetHeight)) {
            if (gesturesEnabled) BottomSheetDefaults.DragHandle(modifier = Modifier.align(androidx.compose.ui.Alignment.CenterHorizontally))
            content()
        }
    }
}
