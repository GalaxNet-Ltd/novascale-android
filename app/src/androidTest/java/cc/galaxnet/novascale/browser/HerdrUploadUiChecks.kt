// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TerminalRenderSnapshot
import cc.galaxnet.novascale.herdr.*
import cc.galaxnet.novascale.remote.SshSecurity
import cc.galaxnet.novascale.terminal.NovaTerminalView
import cc.galaxnet.novascale.terminalfeature.TerminalThemeCatalog
import cc.galaxnet.novascale.terminalfeature.chromeColors
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploadReceipt
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploadState
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Isolated emulator only. Uses an app-owned PNG, synthetic transfer states and the real terminal view. */
internal object HerdrUploadUiChecks {
    private const val PATH = "/tmp/fixture image.png"

    fun clickPastePath(test: Instrumentation, activity: ProxyTestActivity) = test.uiAutomation.withInteractiveWindows {
        Controls(test, activity).click(R.string.herdr_upload_paste_path)
    }

    fun run(test: Instrumentation, activity: ProxyTestActivity) = test.uiAutomation.withInteractiveWindows {
        val clipboard = checkNotNull(activity.getSystemService(ClipboardManager::class.java))
        val file = File.createTempFile("herdr-", ".png", File(activity.cacheDir, "sftp-previews").apply { mkdirs() })
        var wroteClip = false
        try {
            val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try { file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { image.recycle() }
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".files", file)
            val core = mutableStateOf(true)
            val capable = mutableStateOf(false)
            val upload = mutableStateOf(TerminalUploadState())
            val canPaste = mutableStateOf(true)
            val colors = TerminalThemeCatalog.default.chromeColors()
            val sent = mutableListOf<String>()
            val images = mutableListOf<Uri?>()
            var cancellations = 0
            lateinit var terminal: NovaTerminalView
            val pick = { upload.value = TerminalUploadState(busy = true) }
            val fromClipboard = { upload.value = TerminalUploadState(path = PATH) }
            val cancel = { cancellations++; upload.value = TerminalUploadState() }
            onMain {
                activity.configureNovaWindow()
                activity.setContent { NovaScaleTheme(darkTheme = false) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        if (core.value) HerdrCoreBar(
                            "Fixture", "shell", false, colors, busy = false,
                            uploading = upload.value.busy, canUpload = capable.value, onUpload = pick,
                            onUploadClipboardImage = fromClipboard, onCancelUpload = cancel,
                            onBrowse = {}, attention = false, onDetach = {}, onKeyboard = {}, onReconnect = {}, onClose = {},
                            onFind = {}, security = SshSecurity(sessionId = 1, kex = "curve25519-sha256"),
                        ) else HerdrNativeControls(
                            HerdrNavigation(), false, "Fixture", "remote", colors,
                            onAction = { _, _ -> }, onDetach = {}, onKeyboard = {}, onReconnect = {}, onClose = {},
                            uploading = upload.value.busy, canUpload = capable.value, onUpload = pick,
                            onUploadClipboardImage = fromClipboard, onCancelUpload = cancel,
                        )
                        AndroidView(modifier = Modifier.fillMaxWidth().weight(1f), factory = { context ->
                            NovaTerminalView(context).also { view ->
                                terminal = view
                                view.setTerminalCallbacks(
                                    onInput = { sent += it.decodeToString() }, onResize = null,
                                    onClipboardPaste = { clip -> herdrClipboardPaste(clip) { images += it } },
                                )
                            }
                        })
                    }
                    TerminalUploadReceipt(upload.value, canPaste.value, onPaste = { text ->
                        terminal.pasteText(text) { bytes -> sent += bytes.decodeToString(); true }
                    }) { upload.value = TerminalUploadState() }
                } }
            }
            val ui = Controls(test, activity)
            ui.action(R.string.herdr_core_inbox)
            onMain {
                clipboard.setPrimaryClip(ClipData.newUri(activity.contentResolver, "Fixture", uri))
                wroteClip = true
            }
            fun checkImageIntact() = onMain {
                check(clipboard.primaryClip?.getItemAt(0)?.uri == uri) { "The image changed before Copy path" }
                check(sent.isEmpty() && images.isEmpty()) { "A menu action triggered terminal paste" }
            }
            for (isCore in listOf(true, false)) {
                onMain { core.value = isCore }
                val ready = if (isCore) R.string.herdr_core_inbox else R.string.herdr_workspaces
                ui.action(ready)
                val height = onMain { terminal.requestTerminalInput(false); terminal.height }
                ui.click(R.string.herdr_actions)
                if (isCore) {
                    ui.action(R.string.terminal_find)
                    ui.visible(R.string.ssh_security_classical)
                    ui.action(R.string.herdr_core_upload, enabled = false)
                    ui.action(R.string.herdr_upload_clipboard, enabled = false)
                    onMain { capable.value = true }
                } else {
                    // This TUI has neither Find nor connection metadata.
                    ui.action(R.string.herdr_agents)
                }
                test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                ui.action(ready)
                check(onMain { terminal.height == height && terminal.hasFocus() }) { "Menu dismissal changed the terminal" }
                checkImageIntact()
                ui.click(R.string.herdr_actions)
                ui.click(R.string.herdr_core_upload)
                ui.visible(R.string.herdr_core_uploading)
                ui.action(R.string.herdr_core_upload_cancel)
                check(onMain { terminal.height == height && height > 0 }) { "Upload progress resized the terminal" }
                ui.click(R.string.herdr_core_upload_cancel)
                ui.action(ready)
                check(onMain { cancellations == if (isCore) 1 else 2 })
                ui.click(R.string.herdr_actions)
                ui.click(R.string.herdr_upload_clipboard)
                ui.visible(R.string.herdr_core_uploaded)
                ui.visible(PATH)
                ui.action(R.string.copy_path)
                checkImageIntact()
                ui.click(R.string.herdr_upload_paste_path)
                ui.action(ready)
                onMain {
                    check(sent.single() == "'$PATH'") { "Direct paste must insert one quoted path and no Enter" }
                    sent.clear()
                    checkImageIntact()
                    canPaste.value = false
                    fromClipboard()
                }
                ui.visible(R.string.herdr_upload_paste_unavailable)
                ui.action(R.string.herdr_upload_paste_path, enabled = false)
                ui.action(R.string.copy_path)
                if (isCore) test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) else ui.click(R.string.copy_path)
                ui.action(ready)
                onMain { canPaste.value = true }
                if (isCore) {
                    checkImageIntact()
                    // Exercise the copy guard deterministically without revoking clipboard permission.
                    onMain { upload.value = TerminalUploadState(path = "invalid relative path") }
                    ui.click(R.string.copy_path)
                    ui.visible(R.string.herdr_upload_copy_failed)
                    checkImageIntact()
                    test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    ui.action(ready)
                    onMain { upload.value = TerminalUploadState(error = R.string.herdr_upload_clipboard_invalid) }
                    ui.visible(R.string.herdr_upload_clipboard_invalid)
                    ui.click(R.string.action_done)
                    ui.action(ready)
                    checkImageIntact()
                }
            }
            onMain {
                check(clipboard.primaryClip?.getItemAt(0)?.text?.toString() == PATH) { "Copy path changed the raw path" }
                check(sent.isEmpty() && images.isEmpty()) { "Copy path triggered terminal paste" }
                check(terminal.pasteFromClipboard())
                check(sent.single() == "'$PATH'") { "The uploaded path needs quoting only on explicit Paste" }
                sent.clear()
                clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", PATH))
                check(terminal.pasteFromClipboard() && sent.single() == PATH) { "Ordinary text was treated as an upload" }
                sent.clear()
                terminal.submitSnapshot(TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = 256))
                check(terminal.pasteText("'$PATH'") { bytes -> sent += bytes.decodeToString(); true })
                check(sent.single() == "\u001b[200~'$PATH'\u001b[201~")
                sent.clear()
                clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", "first\r\nsecond"))
                check(terminal.pasteFromClipboard() && sent.single() == "\u001b[200~first\rsecond\u001b[201~")
                sent.clear()
                clipboard.setPrimaryClip(ClipData.newUri(activity.contentResolver, "Fixture", uri))
                check(terminal.pasteFromClipboard())
                check(terminal.dispatchKeyShortcutEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0,
                    KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)))
                check(images == listOf(uri, uri) && sent.isEmpty()) { "Image paste must consume the URI without typing it" }
                terminal.setTerminalCallbacks(null, null)
                terminal.releaseTerminalInput()
            }
        } finally {
            try { if (wroteClip) onMain { clipboard.clearPrimaryClip() } }
            finally { file.delete() }
        }
    }

    private fun <T> onMain(block: () -> T): T = runBlocking(Dispatchers.Main.immediate) { block() }

    private class Controls(private val test: Instrumentation, private val activity: ProxyTestActivity) {
        fun visible(id: Int) = visible(activity.getString(id))
        fun visible(label: String) = await(label, enabled = null)
        fun action(id: Int, enabled: Boolean = true) = await(activity.getString(id), enabled)
        fun click(id: Int) {
            check(action(id).performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot activate ${activity.getString(id)}" }
        }

        private fun await(label: String, enabled: Boolean?): AccessibilityNodeInfo {
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || !node.refresh()) return null
                if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label)) {
                    if (enabled == null) return node
                    return generateSequence(node) { it.parent }.firstOrNull {
                        it.refresh() && it.isVisibleToUser && it.isClickable
                    }?.takeIf { it.isEnabled == enabled }
                }
                for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
                return null
            }
            val deadline = SystemClock.uptimeMillis() + 8_000
            do {
                visit(test.uiAutomation.focusedApplicationRoot())?.let { return it }
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < deadline)
            error("Missing Herdr upload control $label, enabled=$enabled")
        }
    }
}
