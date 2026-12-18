// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.sharing

import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Process
import android.provider.OpenableColumns
import android.view.WindowManager
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.core.content.IntentCompat
import cc.galaxnet.novascale.AppLanguage
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.terminalfeature.upload.validUploadFileName
import cc.galaxnet.novascale.ui.NovaScaleTheme

/** No external launch data is passed to the launcher, an SSH request or terminal input. */
class IncomingShareActivity : ComponentActivity() {
    private val model by viewModels<ShareModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_NovaScale)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        // A retained model survives a configuration change. Never reopen a source
        // or replay a transfer after a process restart or launch from Recents.
        if (!model.started) {
            val fresh = savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
            model.start(if (fresh) runCatching { validatedSource(intent) }.getOrNull() else null)
        }
        setIntent(Intent())
        val app = application as NovaScaleApplication
        setContent {
            AppLanguage(app.preferences) {
                NovaScaleTheme(darkTheme = isSystemInDarkTheme()) {
                    if (model.finished) LaunchedEffect(Unit) { finish() }
                    else IncomingShareScreen(app, model)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (model.share != null) (application as NovaScaleApplication).billing.manager.refresh()
    }

    private fun validatedSource(source: Intent): Uri? {
        if (source.action != Intent.ACTION_SEND || source.type.isNullOrBlank() || source.selector != null) return null
        val stream = IntentCompat.getParcelableExtra(source, Intent.EXTRA_STREAM, Uri::class.java)
        if (stream == null && source.hasExtra(Intent.EXTRA_STREAM)) return null
        val clip = source.clipData
        if (clip != null && clip.itemCount != 1) return null
        val item = clip?.getItemAt(0)
        if (item?.intent != null) return null
        val uri = singleAttachment(stream, item?.uri) ?: return null
        val authority = uri.authority ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || !externalAuthority(authority, packageName)) return null
        return uri.takeIf(::hasReadGrant)
    }

    private fun hasReadGrant(uri: Uri): Boolean {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (checkUriPermission(uri, Process.myPid(), Process.myUid(), read) != PackageManager.PERMISSION_GRANTED) return false
        return Build.VERSION.SDK_INT < 35 ||
            initialCaller.checkContentUriPermission(uri, read) == PackageManager.PERMISSION_GRANTED
    }
}

internal fun externalAuthority(authority: String, packageName: String) =
    authority.isNotBlank() && '@' !in authority && '/' !in authority &&
        !authority.equals(packageName, ignoreCase = true) && !authority.startsWith("$packageName.", ignoreCase = true)

// Android commonly mirrors EXTRA_STREAM into ClipData. Never select one of two different URIs.
internal fun <T : Any> singleAttachment(stream: T?, clip: T?): T? =
    if (stream != null && clip != null && stream != clip) null else stream ?: clip

internal fun shareLeafName(displayName: String?, extension: String?): String {
    if (displayName != null && displayName.length <= 255 && displayName == displayName.trim() &&
        validUploadFileName(displayName)) return displayName
    val suffix = extension?.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) } ?: "bin"
    return "attachment.$suffix"
}

internal class IncomingShare(
    val uri: Uri,
    val name: String,
    val size: Long?,
    private val onCancel: () -> Unit,
    private val onFinish: () -> Unit,
    private val onResolved: () -> Unit,
) {
    var pending by mutableStateOf(true)
        private set

    fun consume(): Boolean {
        if (!pending) return false
        pending = false
        return true
    }
    fun cancel() = if (pending) onCancel() else onFinish()
    fun finish() = onFinish()
    fun receiptDismissed() { if (!pending) onResolved() }
}

internal fun ContentResolver.describeShare(uri: Uri, signal: CancellationSignal): Pair<String, Long?> {
    var name: String? = null
    var size: Long? = null
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    try {
        readShareResource(uri, signal, open = { it.query(uri, columns, null, null, null, signal) }) { cursor ->
            if (cursor.moveToFirst()) {
                val label = cursor.getColumnIndex(columns[0])
                val length = cursor.getColumnIndex(columns[1])
                if (label >= 0) name = cursor.getString(label)
                if (length >= 0 && !cursor.isNull(length)) size = cursor.getLong(length).takeIf { it >= 0 }
            }
        }
    } catch (_: IllegalArgumentException) {
        // Providers can support a stream without OpenableColumns.
    } catch (_: UnsupportedOperationException) { }
    signal.throwIfCanceled()
    val extension = if (name == null || !validUploadFileName(name.orEmpty()))
        MimeTypeMap.getSingleton().getExtensionFromMimeType(getType(uri)) else null
    return shareLeafName(name, extension) to size
}
