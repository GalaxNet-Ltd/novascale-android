// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.Modifier
import androidx.core.content.FileProvider
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.remote.KnownHostStore
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.terminalfeature.TerminalRuntime
import cc.galaxnet.novascale.terminalfeature.TerminalScreen
import cc.galaxnet.novascale.terminalfeature.TerminalSessionRegistry
import cc.galaxnet.novascale.terminalfeature.TerminalSettings
import cc.galaxnet.novascale.terminalfeature.TerminalThemeCatalog
import cc.galaxnet.novascale.ui.NovaScaleTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** Isolated device only. The SSH fixture verifies the entire PTY transcript and each SFTP upload. */
internal class ShellUploadUiChecks(
    private val test: Instrumentation,
    private val activity: ProxyTestActivity,
) {
    private val clipboard = checkNotNull(activity.getSystemService(ClipboardManager::class.java))
    private lateinit var runtime: TerminalRuntime

    fun run(isolated: Context, backend: TailnetBackend, config: RemoteConnectionConfig) =
        test.uiAutomation.withInteractiveWindows {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val registry = TerminalSessionRegistry(isolated, backend, scope)
            val peer = TailnetPeer("paste", "Paste fixture", "fixture.invalid", emptyList(), true, true)
            val folder = File(activity.cacheDir, "sftp-previews/" + UUID.randomUUID())
            val file = File(folder, "fixture data.bin")
            val image = File(folder, "fixture.png")
            var wroteClip = false
            var exited = false
            try {
                check(folder.mkdirs())
                file.writeBytes(ByteArray(280 * 256) { it.toByte() })
                val bitmap = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
                try { image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                onMain {
                    runtime = registry.getOrCreate("paste", peer.stableNodeId, peer, config).tabs.value.single().runtime
                    activity.setContent {
                        NovaScaleTheme(darkTheme = true) {
                            Box(Modifier.fillMaxSize().systemBarsPadding()) {
                                TerminalScreen(
                                    registry, "paste", peer.stableNodeId, peer, TailnetState.Stopped, config,
                                    TerminalSettings(), TerminalThemeCatalog.default,
                                    onTerminalFontSize = {}, onExit = { exited = true },
                                    onOpenNewWindow = {}, onEditSshSettings = {},
                                )
                            }
                        }
                    }
                }
                val tmux = config.shellOptions.tmux
                click(if (tmux) "work demo" else "upload-test")
                frame("NOVA_CLIENT")
                if (!tmux) {
                    check(runtime.state.value.snapshot?.rows?.any { row ->
                        row.links.any { it.destination() == "https://fixture.invalid/ssh" }
                    } == true)
                    TerminalFindChecks(test, activity).ssh(::frame)
                }
                fun pasteAttachment(source: File) {
                    ready()
                    val uri = FileProvider.getUriForFile(activity, activity.packageName + ".files", source)
                    onMain {
                        clipboard.setPrimaryClip(ClipData.newUri(activity.contentResolver, "Fixture", uri))
                        wroteClip = true
                    }
                    click(R.string.cd_paste)
                }
                fun checkOriginalClip(source: File) {
                    val uri = FileProvider.getUriForFile(activity, activity.packageName + ".files", source)
                    check(onMain { clipboard.primaryClip?.getItemAt(0)?.uri == uri }) { "Upload changed the clipboard" }
                }
                fun upload(source: File): String {
                    pasteAttachment(source)
                    action(activity.getString(R.string.herdr_upload_paste_path))
                    action(activity.getString(R.string.copy_path))
                    val path = await("confirmed upload path") {
                        find { it.text?.startsWith("/tmp/novascale-") == true }?.text?.toString()
                    }
                    checkOriginalClip(source)
                    return path
                }
                fun copy(path: String) {
                    click(R.string.copy_path)
                    ready()
                    check(onMain { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == path }) {
                        "Copy must preserve the exact remote path"
                    }
                }

                // The server checks the exact quoted bytes and allows no input
                // before the marker, even when the remote client stays attached.
                fun directPaste(): String {
                    val path = upload(file)
                    check(path.endsWith("/fixture data.bin"))
                    send("F")
                    frame("NOVA_FILE_READY")
                    click(R.string.herdr_upload_paste_path)
                    frame("NOVA_FILE_DONE")
                    ready()
                    checkOriginalClip(file)
                    return path
                }
                fun exitShell() {
                    send("exit\r")
                    await("clean shell exit") { onMain { exited }.takeIf { it } }
                }
                if (tmux) {
                    directPaste()
                    send("\u0002d")
                    frame("NOVA_PLAIN")
                    exitShell()
                    return@withInteractiveWindows
                }

                // End the remote client while its receipt is open. The original
                // file can still be copied, but it cannot be pasted into a new PTY.
                val stale = upload(file)
                check(stale.endsWith("/fixture data.bin"))
                send("\u0002q")
                frame("NOVA_PLAIN")
                action(activity.getString(R.string.herdr_upload_paste_path), enabled = false)
                val unavailable = activity.getString(R.string.herdr_upload_paste_unavailable)
                await("stale receipt explanation") { find { it.text?.toString() == unavailable } }
                copy(stale)

                // Forget only the disposable key in this suite's isolated preferences.
                // The already-open PTY cannot authorize a new SFTP connection by itself.
                val hosts = KnownHostStore(isolated)
                val key = checkNotNull(hosts.fingerprint(config))
                try {
                    hosts.forget(config)
                    pasteAttachment(file)
                    val rejected = activity.getString(R.string.herdr_core_upload_stale)
                    await("forgotten key rejection") { find { it.text?.toString() == rejected } }
                    checkOriginalClip(file)
                    click(R.string.action_done)
                    ready()
                } finally {
                    hosts.trust(config, key)
                }

                check(directPaste() != stale)
                val path = upload(image)
                check(path.endsWith(".png"))
                copy(path)
                send("I")
                frame("NOVA_IMAGE_READY")
                click(R.string.cd_paste)
                frame("NOVA_IMAGE_DONE")
                onMain { clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", "ordinary text")) }
                click(R.string.cd_paste)
                frame("NOVA_TEXT_DONE")
                exitShell()
            } finally {
                onMain {
                    if (wroteClip) clipboard.clearPrimaryClip()
                    activity.setContent {}
                    registry.close()
                    scope.cancel()
                }
                file.delete()
                image.delete()
                folder.delete()
            }
        }

    private fun ready() {
        await("terminal window focus") { onMain { activity.hasWindowFocus() }.takeIf { it } }
        action(activity.getString(R.string.cd_paste))
    }

    private fun send(input: String) = onMain { runtime.send(input.toByteArray()) }

    private fun frame(marker: String) {
        await(marker) {
            val state = runtime.state.value
            check(state.hostKeyPrompt == null) { "Unexpected SSH host-key prompt" }
            state.snapshot?.takeIf { state.connected && marker in it.accessibleText() }
        }
    }

    private fun click(id: Int) = click(activity.getString(id))
    private fun click(label: String) {
        check(action(label).performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot activate $label" }
    }

    private fun action(label: String, enabled: Boolean = true) = await("$label enabled=$enabled") {
        val node = find { it.text?.toString() == label || it.contentDescription?.toString() == label }
        generateSequence(node) { it.parent }.firstOrNull { it.refresh() && it.isVisibleToUser && it.isClickable }
            ?.takeIf { it.isEnabled == enabled }
    }

    private fun find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser && matches(node)) return node
            for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
            return null
        }
        return visit(test.uiAutomation.focusedApplicationRoot())
    }

    private fun <T : Any> await(label: String, lookup: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            lookup()?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for SSH paste fixture $label")
    }

    private fun <T> onMain(block: () -> T): T = runBlocking(Dispatchers.Main.immediate) { block() }
}
