// Copyright (C) 2026 NovaScale contributors; SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.*
import cc.galaxnet.novascale.files.*
import cc.galaxnet.novascale.remote.*
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.uiText
import java.io.File
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Actual Kotlin/JNI/Rust SFTP and Compose UI against a disposable OS-link fixture. */
internal object SftpSymlinkChecks {
    fun run(test: Instrumentation, activity: ProxyTestActivity, port: Int, fingerprint: String) {
        check(port > 0 && fingerprint.startsWith("SHA256:"))
        SftpFavoriteChecks.run(test)
        val backend = object : TailnetBackend {
            override val currentState = TailnetState.Running(TailnetIdentity("fixture", "fixture.invalid", emptyList()), 1)
            override val currentPeers = emptyList<TailnetPeer>()
            override fun addStateListener(listener: (TailnetState) -> Unit) = AutoCloseable {}
            override fun addPeerListener(listener: (List<TailnetPeer>) -> Unit) = AutoCloseable {}
            override suspend fun start(configuration: TailnetConfiguration) = Unit
            override suspend fun beginInteractiveLogin(): LoginRequest = error("Unused")
            override suspend fun peers() = currentPeers
            override suspend fun ping(address: String): TailnetPingResult = error("Unused")
            override suspend fun dial(destination: TailnetDestination) = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port).use { socket ->
                    DialedStream("sftp-fixture", ParcelFileDescriptor.fromSocket(socket).detachFd())
                }
            }
            override fun cancelDial(connectionId: String) = Unit
            override suspend fun startBrowserProxy(origins: List<TailnetOrigin>): BrowserProxyEndpoint = error("Unused")
            override fun stopBrowserProxy(proxyId: String) = Unit
            override suspend fun logout() = Unit
            override fun close() = Unit
        }
        val config = RemoteConnectionConfig("sftp-link-fixture.invalid", username = "fixture",
            authenticationKind = AuthenticationKind.PASSWORD, password = "fixture-correct")
        val known = KnownHostStore(test.targetContext)
        val previous = known.fingerprint(config)
        val dark = mutableStateOf(false)
        val linkedFile = mutableStateOf<SftpLink?>(null)
        lateinit var model: SftpViewModel
        var modelCreated = false
        var stage = "connecting"
        fun step(name: String) {
            stage = name
            test.sendStatus(0, android.os.Bundle().apply { putString("stream", "SFTP: $name\n") })
        }
        val download = File(test.targetContext.cacheDir, "sftp-link-download.txt")
        fun await(predicate: (SftpConnectionState) -> Boolean): SftpConnectionState = runBlocking {
            try { withTimeout(20_000) { model.state.first(predicate) } }
            catch (error: TimeoutCancellationException) {
                val state = model.state.value
                error("SFTP $stage: timed out; path=${state.currentPath}, busy=${state.busy}, status=${state.status}, editor=${state.editingPath}, preview=${state.preview}, transfer=${state.transfer}")
            }
        }
        fun entry(name: String) = model.state.value.entries.single { it.name == name }
        fun list(path: String) {
            test.runOnMainSync { model.list(path) }
            await { !it.busy && it.currentPath == path }
        }
        fun read(name: String): String {
            test.runOnMainSync { model.open(entry(name)) }
            val state = await { !it.busy }
            check(state.editingPath != null) { "Could not edit $name: ${state.status}" }
            return state.editingText.also { test.runOnMainSync { model.closeEditor() } }
        }
        fun node(text: String, root: AccessibilityNodeInfo? = test.uiAutomation.rootInActiveWindow): AccessibilityNodeInfo? {
            root ?: return null
            root.refresh()
            if (root.text?.toString() == text || root.contentDescription?.toString() == text) return root
            for (index in 0 until root.childCount) node(text, root.getChild(index))?.let { return it }
            return null
        }
        fun click(text: String) {
            repeat(60) {
                test.waitForIdleSync()
                var target = node(text)
                while (target != null && !target.isClickable) target = target.parent
                if (target?.isEnabled == true && target.isVisibleToUser && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    test.waitForIdleSync()
                    return
                }
                Thread.sleep(100)
            }
            test.uiAutomation.takeScreenshot()?.let { image ->
                File(test.targetContext.cacheDir, "sftp-link-failure.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            fun labels(root: AccessibilityNodeInfo?): List<String> = if (root == null) emptyList() else
                listOfNotNull(root.text?.toString()) + (0 until root.childCount).flatMap { labels(root.getChild(it)) }
            error("Missing SFTP action: $text; labels=${labels(test.uiAutomation.rootInActiveWindow).take(20)}; path=${model.state.value.currentPath}, busy=${model.state.value.busy}")
        }
        fun screenshot(name: String) {
            test.waitForIdleSync(); Thread.sleep(300)
            test.uiAutomation.takeScreenshot()?.let { image ->
                File(test.targetContext.cacheDir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
        }
        try {
            known.trust(config, fingerprint)
            test.runOnMainSync {
                model = ViewModelProvider(activity, SftpViewModel.factory(activity, backend))[
                    "sftp:${config.transport}:${config.tailnetProfileId}:${config.host}:${config.port}", SftpViewModel::class.java]
                modelCreated = true
                activity.setContent { NovaScaleTheme(darkTheme = dark.value) {
                    Surface(Modifier.safeDrawingPadding()) {
                        SftpScreen(backend, backend.currentState, config, FilePreviewSettings(tapToPreview = false), {}, {}, {})
                    }
                    linkedFile.value?.let { link ->
                        LinkedSftp(link, FilePreviewSettings()) { linkedFile.value = null }
                    }
                } }
            }
            await { it.connected && !it.busy && it.entries.isNotEmpty() }
            check(model.state.value.canonicalPath == "/")
            check(entry("A-folder").isDirectory && entry("A-folder").isSymbolicLink)
            check(entry("B-folder-chain").isDirectory)
            listOf("C-relative-file.txt", "D-file-chain.txt", "E-absolute-file.txt").forEach {
                check(entry(it).isSymbolicLink && entry(it).targetKind == "file")
                check(entry(it).size == "original target\n".toByteArray().size.toLong())
            }
            listOf("F-dangling", "G-loop", "H-denied").forEach { check(entry(it).isUnavailableLink) }
            screenshot("sftp-links-light.png")
            check(node(activity.getString(R.string.sftp_symbolic_link)) != null) { "Link icon has no accessible label" }
            test.runOnMainSync { dark.value = true }
            screenshot("sftp-links-dark.png")
            test.runOnMainSync { dark.value = false }
            step("folder navigation")
            click("A-folder")
            await { !it.busy && it.currentPath == "/A-folder" }
            check(read("child.txt") == "nested target\n")
            test.runOnMainSync { model.parentDirectory() }
            await { !it.busy && it.currentPath == "/" }
            click("B-folder-chain")
            await { !it.busy && it.currentPath == "/B-folder-chain" }
            check(model.state.value.canonicalPath == "/real-dir")
            check(entry("child.txt").path == "/B-folder-chain/child.txt")
            list("/")

            for (name in listOf("C-relative-file.txt", "D-file-chain.txt", "E-absolute-file.txt")) {
                step("save $name")
                val content = "Saved through $name\n"
                test.runOnMainSync { model.open(entry(name)) }
                await { !it.busy && it.editingPath != null }
                test.runOnMainSync { model.updateEditor(content); model.saveEditor(closeAfterSave = true) }
                val saved = await { !it.busy }
                check(saved.editingPath == null && !saved.editorDirty) { "Link save failed: ${saved.status}" }
                check(saved.completedRecentWork(SystemClock.elapsedRealtime()))
                list("/")
                check(model.state.value.completedWorkAt == null)
                check(entry(name).isSymbolicLink) { "Save replaced the link itself" }
                check(read("real-file.txt") == content) { "Save did not update the target" }
            }

            step("unresolved REALPATH")
            // A REALPATH implementation that leaves the link unresolved must fail
            // safely, leaving the link and the dirty editor contents intact.
            test.runOnMainSync { model.open(entry("I-unresolved-realpath.txt")) }
            await { !it.busy && it.editingPath != null }
            test.runOnMainSync { model.updateEditor("must not replace link"); model.saveEditor() }
            check(await { !it.busy }.editorDirty)
            test.runOnMainSync { model.closeEditor() }
            check(model.state.value.completedWorkAt == null)
            list("/")
            check(entry("I-unresolved-realpath.txt").isSymbolicLink)
            check(read("real-file.txt") == "Saved through E-absolute-file.txt\n")

            step("preview link")
            test.runOnMainSync { model.preview(entry("C-relative-file.txt"), 1024L * 1024) }
            // Text previews intentionally fall back to the quick editor after
            // downloading, retaining the link pathname for subsequent saves.
            val preview = await { !it.busy && it.editingPath == "/C-relative-file.txt" }
            check(preview.completedWorkAt == null)
            check(preview.editingText == "Saved through E-absolute-file.txt\n")
            test.runOnMainSync { model.closeEditor() }
            step("download link")
            test.runOnMainSync { model.download(entry("D-file-chain.txt"), Uri.fromFile(download)) }
            await { it.transfer != null || download.exists() }
            await { !it.busy && it.transfer == null }
            check(download.readText() == "Saved through E-absolute-file.txt\n")
            check(model.state.value.completedRecentWork(SystemClock.elapsedRealtime()))

            step("upload a document")
            test.runOnMainSync { model.upload(Uri.fromFile(download)) }
            val uploaded = await { !it.busy && it.entries.any { entry -> entry.name == download.name } }
            check(uploaded.completedRecentWork(SystemClock.elapsedRealtime()))

            step("unavailable link")
            test.runOnMainSync { model.open(entry("F-dangling")) }
            check(model.state.value.status == uiText(R.string.sftp_link_unavailable))
            check(!model.state.value.busy && model.state.value.preview == null && model.state.value.editingPath == null)
            test.runOnMainSync { check(model.create("F-dangling", false) == null) }
            await { !it.busy }
            list("/")
            check(entry("F-dangling").isSymbolicLink && entry("F-dangling").isUnavailableLink)
            check(model.state.value.entries.none { it.name == "missing-target.txt" })

            step("rename/unlink")
            test.runOnMainSync { check(model.rename(entry("E-absolute-file.txt"), "renamed-link.txt") == null) }
            await { !it.busy && it.entries.any { e -> e.name == "renamed-link.txt" } }
            check(entry("renamed-link.txt").isSymbolicLink)
            test.runOnMainSync { model.delete(entry("renamed-link.txt")) }
            await { !it.busy && it.entries.none { e -> e.name == "renamed-link.txt" } }
            check(read("real-file.txt") == "Saved through E-absolute-file.txt\n")
            test.runOnMainSync { model.delete(entry("A-folder")) }
            await { !it.busy && it.entries.none { e -> e.name == "A-folder" } }
            check(entry("real-dir").isDirectory)
            list("/real-dir")
            check(read("child.txt") == "nested target\n")
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = test.targetContext.contentResolver
                fun withDownload(name: String, mime: String, verify: (Uri) -> Unit) {
                    val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(OpenableColumns.DISPLAY_NAME, "novascale-${java.util.UUID.randomUUID()}-$name")
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    }))
                    try {
                        verify(uri)
                    } finally {
                        resolver.delete(uri, null, null)
                    }
                }
                fun verifyDownload(name: String, mime: String, expected: String) {
                    step("Downloads metadata and contents for $name")
                    withDownload(name, mime) { uri ->
                        test.runOnMainSync { model.download(entry(name), uri) }
                        await { !it.busy && it.status == uiText(R.string.download_complete, name) }
                        // Check the provider's index before opening the file for reading.
                        val expectedSize = expected.toByteArray().size.toLong()
                        fun indexedSize() = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                            ?.use { if (it.moveToFirst()) it.getLong(0) else null }
                        val indexed = runBlocking {
                            withTimeoutOrNull(5_000) {
                                while (indexedSize() != expectedSize) delay(100)
                                true
                            }
                        }
                        check(indexed == true) { "Downloads reports ${indexedSize()} bytes for $name, expected $expectedSize" }
                        check(resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } == expected)
                    }
                }
                verifyDownload("example.json", "application/json", "{\"id\":42}\n")
                verifyDownload("example.csv", "text/csv", "id,name\n42,fixture\n")
                for (cancel in listOf(false, true)) {
                    step(if (cancel) "cancel download" else "missing remote file")
                    withDownload("partial.json", "application/json") { uri ->
                        val source = entry("example.json")
                        test.runOnMainSync {
                            model.download(if (cancel) source else source.copy(path = "/missing.json"), uri)
                            if (cancel) model.cancelTransfer()
                        }
                        val finished = await { !it.busy && it.transfer == null }
                        val status = if (cancel) uiText(R.string.transfer_canceled_status, source.name)
                            else uiText(R.string.sftp_operation_failed)
                        check(finished.status == status)
                        check(finished.completedWorkAt == null)
                        val exists = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { it.moveToFirst() }
                        check(exists != true) { "Partial document remains after $stage" }
                    }
                }
            }
            step("many links")
            list("/many")
            check(model.state.value.entries.size == 24 && model.state.value.entries.all { it.targetKind == "file" })
            list("/")
            step("editor bound")
            test.runOnMainSync { model.open(entry("large.bin")) }
            check(await { !it.busy }.editingPath == null) { "Quick editor accepted an oversized file" }

            step("terminal file sheet")
            val host = LinkedSftpHost(config, backend, fingerprint)
            fun waitForSheet(predicate: () -> Boolean) = runBlocking {
                withTimeout(10_000) { while (!predicate()) delay(100) }
            }
            fun openSheet() {
                test.runOnMainSync { linkedFile.value = SftpLink(host, "/real-dir/child.txt", null) }
                waitForSheet { node(activity.getString(R.string.cd_back_to_files)) != null }
            }
            fun checkDismissed() {
                waitForSheet { linkedFile.value == null && node(activity.getString(R.string.cd_file_actions)) != null }
                check(model.state.value.connected && model.state.value.currentPath == "/") {
                    "Closing a terminal link replaced the original Files session"
                }
            }
            openSheet()
            click(activity.getString(R.string.action_close))
            checkDismissed()
            openSheet()
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            checkDismissed()

            step("unsaved terminal sheet edits")
            fun editSheet() {
                openSheet()
                waitForSheet { node("nested target\n") != null }
                val editor = requireNotNull(node("nested target\n"))
                if (!editor.isFocused) check(editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
                test.sendStringSync("x")
                waitForSheet { node("child.txt •") != null }
            }
            editSheet()
            click(activity.getString(R.string.action_close))
            click(activity.getString(R.string.action_cancel))
            waitForSheet { node("child.txt •") != null }
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            click(activity.getString(R.string.discard))
            checkDismissed()
            editSheet()
            click(activity.getString(R.string.action_close))
            waitForSheet { node(activity.getString(R.string.save_changes_title)) != null }
            click(activity.getString(R.string.action_save))
            checkDismissed()
            list("/real-dir")
            val saved = read("child.txt")
            check(saved.count { it == 'x' } == 1 && saved.replace("x", "") == "nested target\n")

            step("favorite folder")
            val app = activity.application as NovaScaleApplication
            val direct = config.copy(host = "127.0.0.1", port = port.toString(),
                transport = SshTransport.DIRECT, tailnetProfileId = null)
            check(known.fingerprint(direct) == null)
            val traditional = runBlocking { app.traditionalHosts.save(null, "SFTP share fixture", direct) }
            var closeBrowser: (() -> Boolean)? = null
            try {
                known.trust(direct, fingerprint)
                test.runOnMainSync {
                    activity.setContent { NovaScaleTheme(darkTheme = false) {
                        Surface(Modifier.safeDrawingPadding()) {
                            SftpScreen(app.tailnetBackend, TailnetState.Stopped, direct, FilePreviewSettings(),
                                onSessionCloser = { closeBrowser = it }, onContentFullScreen = {},
                                onEditSshSettings = null, hostId = traditional.id)
                        }
                    } }
                }
                click("J-downloads")
                waitForSheet { node("child.txt") != null }
                click(activity.getString(R.string.sftp_favorite_add))
                waitForSheet { node(activity.getString(R.string.sftp_favorite_remove)) != null }
                val savedFolder = runBlocking { app.sftpFavorites.load() }.single { it.hostId == traditional.id }
                check(savedFolder.path == "/J-downloads" && savedFolder.resolvedPath == "/real-dir")

                step("incoming share to a favorite symlink after the source provider restarts")
                test.runOnMainSync {
                    activity.startActivity(Intent().setClassName(test.context.packageName, ShareSourceActivity::class.java.name)
                        .putExtra("restart", true))
                }
                click(activity.getString(R.string.share_folder))
                click("/J-downloads")
                click(activity.getString(R.string.sftp_share_here))
                waitForSheet { node("fixture data.bin") != null &&
                    node(activity.getString(R.string.sftp_share_resolved, "/real-dir")) != null }
                click(activity.getString(R.string.share_upload))
                waitForSheet { node(activity.getString(R.string.upload_complete, "/real-dir/fixture data.bin")) != null }
                click(activity.getString(R.string.action_done))
                waitForSheet { node("child.txt") != null }

                // Read the uploaded bytes over an independent SFTP session.
                list("/real-dir")
                val target = entry("fixture data.bin")
                download.delete()
                test.runOnMainSync { model.download(target, Uri.fromFile(download)) }
                await { it.transfer != null || download.exists() }
                await { !it.busy && it.transfer == null }
                check(download.readBytes().contentEquals(ByteArray(280 * 256) { it.toByte() }))
            } finally {
                test.runOnMainSync { closeBrowser?.invoke() }
                if (known.fingerprint(direct) == fingerprint) known.forget(direct)
                runBlocking { app.traditionalHosts.delete(traditional) }
            }
            check(runBlocking { app.sftpFavorites.load() }.none { it.hostId == traditional.id })
        } finally {
            test.runOnMainSync { activity.setContent {}; if (modelCreated) model.leaveScreen() }
            download.delete()
            if (previous == null) known.forget(config) else known.trust(config, previous)
        }
    }
}
