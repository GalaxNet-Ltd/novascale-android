// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** On API 28 the active root can still point to a dialog that has just closed. */
internal fun UiAutomation.withInteractiveWindows(checks: () -> Unit) {
    val service = serviceInfo
    val original = service.flags
    try {
        service.flags = original or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        serviceInfo = service
        checks()
    } finally {
        serviceInfo = service.apply { flags = original }
    }
}

internal fun UiAutomation.focusedApplicationRoot(): AccessibilityNodeInfo? =
    windows.firstOrNull { it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root
        ?: rootInActiveWindow
