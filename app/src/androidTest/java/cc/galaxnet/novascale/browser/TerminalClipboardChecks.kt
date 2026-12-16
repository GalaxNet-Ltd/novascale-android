// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import cc.galaxnet.novascale.terminalfeature.upload.terminalClipboardPaste

/** Exercise Android clipboard representations without consulting the system clipboard. */
internal object TerminalClipboardChecks {
    fun run() {
        val link = "https://example.invalid/a?path=hello%20world"
        fun text(clip: ClipData, expected: String) {
            check(terminalClipboardPaste(clip) { _, _ -> error("Unexpected attachment") } == expected)
        }
        fun attachment(clip: ClipData, uri: Uri?, image: Boolean = false) {
            var calls = 0
            val input = terminalClipboardPaste(clip) { actual, isImage ->
                calls++
                check(actual == uri && isImage == image)
            }
            check(calls == 1 && input == null) { "Clipboard attachment became terminal input" }
        }
        text(ClipData.newPlainText("fixture", "hello world"), "hello world")
        text(ClipData.newPlainText("fixture", link), link)
        text(ClipData.newRawUri("fixture", Uri.parse(link)), link)
        val file = Uri.parse("content://fixture/document/42")
        attachment(ClipData.newRawUri("fixture", file), file)
        attachment(ClipData("fixture", arrayOf("text/plain"), ClipData.Item(file)), file)
        attachment(ClipData("fixture", arrayOf("image/jpeg"), ClipData.Item(file)), file, image = true)
        attachment(ClipData.newRawUri("fixture", Uri.parse("file:///local/fixture")), null)
        attachment(ClipData.newRawUri("fixture", Uri.parse("content:///missing-authority")), null)
        attachment(ClipData.newIntent("fixture", Intent(Intent.ACTION_VIEW, file)), null)
        attachment(ClipData.newRawUri("fixture", file).apply { addItem(ClipData.Item(file)) }, null)
    }
}
