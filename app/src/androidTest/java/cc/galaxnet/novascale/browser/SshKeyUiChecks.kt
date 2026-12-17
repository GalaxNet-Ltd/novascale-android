// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.remote.*
import cc.galaxnet.novascale.ui.NovaScaleTheme
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.runBlocking

/** Use a disposable generated key. Never read the clipboard, save a host or change an existing key. */
internal class SshKeyUiChecks(private val test: Instrumentation, private val activity: ProxyTestActivity) {
    private val repo = SshKeyRepository.get(activity)
    private val label = "0-nova-" + UUID.randomUUID().toString().take(12)
    private val renamed = "$label-2"

    private val imported = "$label-imported"

    fun run() = test.uiAutomation.withInteractiveWindows {
        SshKeyDocumentFixture(activity).use { exercise(it) }
    }

    private fun exercise(document: SshKeyDocumentFixture) {
        val host = mutableStateOf(false)
        val draft = mutableStateOf(RemoteConnectionConfig(
            host = "example.org", username = "fixture", authenticationKind = AuthenticationKind.PRIVATE_KEY,
        ))
        test.runOnMainSync {
            activity.setContent {
                NovaScaleTheme(darkTheme = host.value) {
                    if (host.value) SshFormSheet(
                        title = activity.getString(R.string.feature_ssh_settings), saving = false,
                        saveEnabled = false, onDismiss = {}, onSave = { error("Unexpected host save") },
                    ) {
                        RemoteConnectionForm(draft.value, { draft.value = it }, emptyList(), true, showHostField = false)
                    } else Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        CompositionLocalProvider(LocalActivityResultRegistryOwner provides document) {
                            SshKeysScreen()
                        }
                    }
                }
            }
        }
        try {
            checkImport(document)
            tap(R.string.ssh_key_generate)
            shown(R.string.ssh_key_generate_title)
            edit(label)
            tap(R.string.action_save)
            checkTextButton(R.string.ssh_key_copy_fingerprint)
            shown(R.string.ssh_key_copy_public)
            val key = repo.keys.value.single { it.label == label }
            check(key.algorithm == "ecdsa-sha2-nistp384" && key.available)

            tap(R.string.action_rename, scroll = true)
            shown(R.string.ssh_key_rename)
            edit(renamed)
            tap(R.string.action_save)
            await("renamed") { repo.keys.value.any { it.id == key.id && it.label == renamed } }
            test.runOnMainSync { host.value = true }
            tap(R.string.ssh_key_choose)
            shown(R.string.ssh_key_generate)
            tap(R.string.action_close)
            await("picker dismissal") { node(activity.getString(R.string.ssh_key_generate)) == null }
            check(draft.value.savedKey == null)
            tap(R.string.ssh_key_choose)
            shown(R.string.ssh_key_generate)
            tap(renamed)
            await("selected reference") { draft.value.savedKey == key.ref }
            check(draft.value.privateKey.isEmpty() && draft.value.passphrase.isEmpty())
            shown(R.string.ssh_key_copy_public)

            test.runOnMainSync { host.value = false }
            shown(R.string.ssh_key_generate)
            tap(renamed)
            shown(R.string.ssh_key_copy_fingerprint)
            tap(R.string.action_delete, scroll = true)
            tap(R.string.ssh_key_delete)
            await("key removal") { repo.keys.value.none { it.id == key.id } }
            test.runOnMainSync { host.value = true }
            shown(R.string.ssh_key_unavailable)
            shown(R.string.ssh_key_replace)
            check(draft.value.savedKey == key.ref)
        } finally {
            runBlocking {
                repo.keys.value.filter { it.label in setOf(label, renamed, imported) }.forEach { key ->
                    repo.delete(key.id, repo.usage(key.id))
                }
            }
        }
    }

    private fun checkImport(document: SshKeyDocumentFixture) {
        tap(R.string.ssh_key_import)
        checkTextButton(R.string.ssh_key_paste)
        tap(R.string.ssh_key_choose_file)
        check(document.launches == 1 && find { it.isEditable } == null)
        tap(R.string.ssh_key_choose_file)
        shown(R.string.ssh_key_unlock)
        await("masked passphrase") { find { it.isEditable && it.isPassword } != null }
        edit("invalid")
        tap(R.string.ssh_key_unlock)
        shown(R.string.ssh_key_wrong_passphrase)
        edit(document.passphrase)
        tap(R.string.ssh_key_unlock)
        shown(R.string.ssh_key_encrypted_notice)
        tap(R.string.action_close)
        check(repo.keys.value.none { it.label == imported })

        fun openEncrypted() {
            tap(R.string.ssh_key_import)
            tap(R.string.ssh_key_choose_file)
            shown(R.string.ssh_key_unlock)
            edit(document.passphrase)
            tap(R.string.ssh_key_unlock)
        }
        openEncrypted()
        shown(R.string.ssh_key_encrypted_notice)
        edit(imported)
        tap(R.string.action_save)
        shown(R.string.ssh_key_copy_fingerprint)
        val key = repo.keys.value.single { it.label == imported }
        check(key.available && key.algorithm == "ssh-rsa")
        tap(R.string.action_close)
        openEncrypted()
        shown(R.string.ssh_key_view)
        tap(R.string.ssh_key_view)
        shown(R.string.ssh_key_copy_fingerprint)
        check(repo.keys.value.single { it.publicKey == key.publicKey }.id == key.id)
        tap(R.string.action_close)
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

    private fun node(label: String) = find {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }

    private fun await(description: String, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return
            Thread.sleep(80)
        }
        error("Missing SSH key UI state: $description")
    }

    private fun edit(name: String) = await("name edit") {
        find { it.isEditable }?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name)
        }) == true
    }

    private fun shown(id: Int) = await(activity.getString(id)) { node(activity.getString(id)) != null }

    // Check text centering and the full action target without accessing the clipboard.
    private fun checkTextButton(id: Int) {
        val label = activity.getString(id)
        val minimumHeight = (48 * activity.resources.displayMetrics.density).toInt() - 1
        await("centered button for $label") {
            val text = node(label) ?: return@await false
            val button = generateSequence(text) { it.parent }.firstOrNull {
                it.refresh() && it.isClickable && it.isEnabled
            } ?: return@await false
            val target = Rect().also(button::getBoundsInScreen)
            val content = Rect().also(text::getBoundsInScreen)
            target.height() >= minimumHeight && abs(target.centerX() - content.centerX()) <= 2
        }
    }

    private fun tap(id: Int, scroll: Boolean = false) = tap(activity.getString(id), scroll)

    private fun tap(label: String, scroll: Boolean = false) {
        await("tap $label") {
            val target = generateSequence(node(label)) { it.parent }.firstOrNull {
                it.refresh() && it.isClickable && it.isEnabled
            }
            if (target == null && scroll) {
                find { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                Thread.sleep(350)
            }
            target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        test.waitForIdleSync()
        Thread.sleep(300)
    }
}
