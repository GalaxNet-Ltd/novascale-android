// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration

/** Exercise both layouts even when the emulator always reports an alphabetic keyboard. */
@Composable
internal fun keyboardConfiguration(connected: Boolean) =
    LocalConfiguration provides Configuration(LocalConfiguration.current).apply {
        keyboard = if (connected) Configuration.KEYBOARD_QWERTY else Configuration.KEYBOARD_NOKEYS
        hardKeyboardHidden = if (connected) Configuration.HARDKEYBOARDHIDDEN_NO else Configuration.HARDKEYBOARDHIDDEN_YES
    }
