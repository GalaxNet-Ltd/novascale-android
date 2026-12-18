// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.ui

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.view.WindowManager.LayoutParams
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.core.view.WindowCompat

/** Compose paints behind the system bars. The theme makes them transparent before Android 15. */
internal fun Activity.configureNovaWindow() {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    if (Build.VERSION.SDK_INT >= 30) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }
    val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    val light = nightMode != Configuration.UI_MODE_NIGHT_YES
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = light
        isAppearanceLightNavigationBars = light
    }
}

/** Keep controls clear of system UI. Terminals and editors handle the IME themselves. */
internal val WindowInsets.Companion.novaContent: WindowInsets
    @Composable get() = systemBars.union(displayCutout)
