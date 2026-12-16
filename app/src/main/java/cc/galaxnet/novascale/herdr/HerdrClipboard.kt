// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.herdr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import cc.galaxnet.novascale.terminalfeature.upload.attachmentUri
import cc.galaxnet.novascale.terminalfeature.upload.terminalClipboardPaste

/** Called only by the visible overflow menu. No clipboard listeners or background reads. */
internal fun HerdrController.uploadClipboardImage(context: Context) {
    val target = uploadTarget() ?: return
    val uri = try {
        context.getSystemService(ClipboardManager::class.java).primaryClip?.attachmentUri()
    } catch (_: SecurityException) { null }
    uploads.clipboardImage(target, uri)
}

internal fun herdrClipboardPaste(clip: ClipData, onImage: (Uri?) -> Unit): CharSequence? =
    terminalClipboardPaste(clip) { uri, _ -> onImage(uri) }
