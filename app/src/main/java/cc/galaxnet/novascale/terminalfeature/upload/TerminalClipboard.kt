// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature.upload

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import cc.galaxnet.novascale.R

private const val UPLOAD_PATH = "cc.galaxnet.novascale.herdr.upload_path"
private val safeShellPath = Regex("[a-zA-Z0-9_./+-]+")

/** Copy a literal path for use in any app. Only an explicit terminal paste quotes it for a shell. */
internal fun copyUploadPath(context: Context, path: String): Boolean {
    if (!validUploadPath(path)) return false
    val clip = ClipData.newPlainText(context.getString(R.string.herdr_core_uploaded), path)
    clip.description.extras = PersistableBundle().apply {
        putBoolean(UPLOAD_PATH, true)
        if (Build.VERSION.SDK_INT >= 33) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    }
    return try {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        true
    } catch (_: SecurityException) {
        false
    }
}

internal fun uploadPathForPaste(path: String): String? = when {
    !validUploadPath(path) -> null
    safeShellPath.matches(path) -> path
    else -> "'" + path.replace("'", "'\\''") + "'"
}

/** Never coerce a content URI into terminal text. Providers need not advertise a filename. */
internal fun ClipData.attachmentUri(): Uri? {
    if (itemCount != 1) return null
    val item = getItemAt(0)
    return item.uri?.takeIf { it.scheme == "content" && !it.authority.isNullOrEmpty() }
}

/** A provider URI is local data. Never turn it into a terminal string via coerceToText(). */
internal fun terminalClipboardPaste(clip: ClipData, onAttachment: (Uri?, Boolean) -> Unit): CharSequence? {
    if (clip.itemCount == 0) return null
    val item = clip.getItemAt(0)
    val image = clip.description.hasMimeType("image/*")
    if (clip.itemCount == 1 && !image && item.intent == null) {
        val text = item.text?.toString()
        if (text != null && item.uri == null) {
            return if (clip.description.extras?.getBoolean(UPLOAD_PATH) == true) uploadPathForPaste(text) else text
        }
        val uri = item.uri
        if (uri?.scheme == "https" || uri?.scheme == "http") return text ?: uri.toString()
    }
    onAttachment(clip.attachmentUri()?.takeIf { item.intent == null }, image)
    return null
}
