// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.content.FileProvider
import cc.galaxnet.novascale.AppDestination
import cc.galaxnet.novascale.HerdrAttachment
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.asPeer
import cc.galaxnet.novascale.herdrProviderKey
import cc.galaxnet.novascale.billing.*
import cc.galaxnet.novascale.herdr.HerdrAlertTarget
import cc.galaxnet.novascale.herdr.HerdrController
import cc.galaxnet.novascale.herdr.HerdrScreen
import cc.galaxnet.novascale.herdr.uploadClipboardImage
import cc.galaxnet.novascale.remote.AuthenticationKind
import cc.galaxnet.novascale.remote.KnownHostStore
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.review.LocalReviewClock
import cc.galaxnet.novascale.terminalfeature.TerminalSettings
import cc.galaxnet.novascale.terminalfeature.TerminalThemeCatalog
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription

/** Reopen the exact terminal from the JNI test via the production Core picker. */
internal object HerdrCoreUiChecks {
    fun run(test: Instrumentation, activity: ProxyTestActivity, port: Int, fingerprint: String, executable: String, terminal: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val app = activity.application as NovaScaleApplication
        val config = RemoteConnectionConfig(
            host = "127.0.0.1", port = port.toString(), username = HerdrCoreChecks.username,
            transport = SshTransport.DIRECT, authenticationKind = AuthenticationKind.PASSWORD,
            password = HerdrCoreChecks.password(executable),
        )
        val knownHosts = KnownHostStore(app)
        val previous = knownHosts.fingerprint(config)
        val clock = AtomicLong()
        val completions = AtomicLong()
        val paywall = PaywallManager(UnavailableBillingStore(), PurchaseVerifier { error("Fixture only") },
            object : EntitlementCache {
                override suspend fun read(): CachedEntitlement? = null
                override suspend fun write(value: CachedEntitlement) = Unit
            }, scope, configured = false)
        val usage = HerdrUsageManager(object : HerdrUsageStore {
            override suspend fun read() = HerdrUsageRecord(day = 100, used = 2)
            override suspend fun write(value: HerdrUsageRecord) = Unit
        }, paywall, scope, { 100 }, clock::get)
        val controller = HerdrController(app, app.tailnetBackend, scope, usage, "fixture", core = true)
        val visible = mutableStateOf(true)
        val alerts = CopyOnWriteArrayList<Pair<HerdrAlertTarget, String>>()
        val invalidations = AtomicLong()
        val physicalKeyboard = mutableStateOf(false)
        // Resize can revoke the input binding on any layout pass. Test and
        // perform a UI action in one main-thread turn, just as a button does.
        fun <T> onMain(block: () -> T): T = runBlocking(Dispatchers.Main.immediate) { block() }
        controller.onAlert = { target, reason, _ -> alerts.add(target to reason) }
        controller.onAlertsInvalidated = { invalidations.incrementAndGet() }
        fun waitForPin(expected: Boolean, phase: String) {
            val observed = runBlocking {
                withTimeoutOrNull(20_000) { controller.pinnedCore.first { (terminal in it) == expected } }
            }
            check(observed != null) { "Core UI timed out waiting for pin state during $phase" }
        }
        fun waitFor(message: String, ready: () -> Boolean) {
            val until = SystemClock.elapsedRealtime() + 20_000
            while (!ready()) {
                check(SystemClock.elapsedRealtime() < until) { "Core UI timed out waiting for $message" }
                Thread.sleep(80)
            }
        }
        try {
            knownHosts.trust(config, fingerprint)
            test.runOnMainSync {
                activity.configureNovaWindow()
                controller.discover(config, executable)
                activity.setContent {
                    NovaScaleTheme(darkTheme = false) {
                        Box(Modifier.fillMaxSize().systemBarsPadding()) {
                            if (visible.value) CompositionLocalProvider(LocalReviewClock provides clock::get, keyboardConfiguration(physicalKeyboard.value)) {
                                HerdrScreen(controller, config, TerminalSettings(), TerminalThemeCatalog.default,
                                    onDetach = { visible.value = false }, onClose = { visible.value = false; controller.close() },
                                    onCompletedWork = { completions.incrementAndGet() })
                            }
                        }
                    }
                }
            }
            waitFor("inventory of both retained terminals") {
                controller.state.value.coreInventory?.let { rows ->
                    terminal in rows.byId && rows.inbox.any { it.id == "t2" && it.status?.kind == "permission" }
                } == true
            }
            check(alerts.isEmpty())
            check(usage.state.value.reserved == 0)
            fun find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
                fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                    if (node == null) return null
                    node.refresh()
                    if (node.isVisibleToUser && matches(node)) return node
                    for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
                    return null
                }
                return visit(test.uiAutomation.focusedApplicationRoot())
            }
            fun click(label: String, matches: (AccessibilityNodeInfo) -> Boolean) = waitFor(label) {
                generateSequence(find(matches)) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
                    ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
            fun labeled(id: Int): (AccessibilityNodeInfo) -> Boolean {
                val label = activity.getString(id)
                return { it.contentDescription?.toString() == label || it.text?.toString() == label }
            }
            click("accessible picker row") {
                it.text?.toString()?.split('·')?.any { part -> part.trim() == terminal } == true
            }
            waitFor("retained terminal output") {
                controller.state.value.let {
                    it.connected && it.snapshotTarget != null && it.snapshot?.accessibleText()?.contains("NOVA_CORE_RETAINED_713") == true
                }
            }
            // An unnamed Core terminal follows the running program's OSC title.
            // The open key panel must survive output and live header changes.
            test.uiAutomation.withInteractiveWindows {
                val specialKeys = labeled(R.string.terminal_special_keys)
                val reorder = labeled(R.string.terminal_key_reorder)
                click("show keyboard", labeled(R.string.herdr_keyboard))
                click("special keys", specialKeys)
                waitFor("open key panel") { find(reorder) != null }
                val progress = "for i in 1 2 3; do printf '\\033]2;Build-%s\\007step %s\\n' \$i \$i; sleep 0.25; done\r"
                waitFor("progress command") {
                    onMain { controller.send(progress.toByteArray(), controller.state.value.snapshotTarget) }
                }
                waitFor("live Core title") { find { it.text?.toString() == "Build-3" } != null }
                check(find(reorder) != null) { "Core title update reset the accessory" }
                test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                waitFor("typing after panel dismissal") { find(specialKeys) != null && find(reorder) == null }
                click("reopen special keys", specialKeys)
                waitFor("reopened key panel") { find(reorder) != null }
                onMain { physicalKeyboard.value = true }
                waitFor("hardware input closes the panel and preserves Detach") {
                    find(reorder) == null && find(specialKeys) == null && find(labeled(R.string.herdr_detach)) != null
                }
                waitFor("disabled keyboard action") {
                    generateSequence(find(labeled(R.string.herdr_keyboard))) { it.parent }.any { !it.isEnabled }
                }
                onMain { physicalKeyboard.value = false }
                click("restore keyboard", labeled(R.string.herdr_keyboard))
                waitFor("typing after keyboard removal") { find(specialKeys) != null && find(reorder) == null }
            }
            TerminalFindChecks(test, activity).herdr("NOVA_CORE_RETAINED_713", core = true)
            waitFor("last slot reserved") { usage.state.value.let { it.activeVisits == 1 && it.reserved == 1 && it.remaining == 0 } }
            // Layout can invalidate the binding between two compositions while a new
            // viewport is being published. Compare only fully displayed frames.
            val original = runBlocking { withTimeout(10_000) {
                checkNotNull(controller.state.first { it.snapshotTarget != null }.snapshotTarget)
            } }
            val originalTarget = checkNotNull(controller.state.value.coreTarget)
            val originalReceipt = HerdrAlertTarget(original.sessionId, originalTarget)
            val beforeReconnect = invalidations.get()
            clock.addAndGet(15_000)
            click("short Core detach", labeled(R.string.herdr_detach))
            waitFor("detached visit") { usage.state.value.activeVisits == 0 }
            // Simulate a late key while the same terminal is retained but no
            // longer focused. Native Core rejects it without a retry toast.
            val lateInputNotice = runBlocking {
                withTimeoutOrNull(1_000) {
                    controller.notices.onSubscription {
                        withContext(Dispatchers.Main.immediate) {
                            check(controller.send(byteArrayOf(21), original))
                        }
                    }.first()
                }
            }
            check(lateInputNotice == null) { "Late input after detach showed a notice" }
            check(completions.get() == 0L)
            clock.addAndGet(90_000)
            runBlocking { usage.tick() }
            check(usage.state.value.used == 2 && usage.state.value.partialMs == 15_000L)
            test.runOnMainSync { visible.value = true }
            waitFor("resumed visit on original terminal") {
                usage.state.value.activeVisits == 1 && controller.state.value.snapshotTarget == original
            }
            clock.addAndGet(15_000)
            runBlocking { usage.tick() }
            check(usage.state.value.used == 3 && usage.state.value.reserved == 0)
            // A fresh SSH connection has to verify the Core and terminal again.
            // The visit still owns the final slot, so reserving another would fail.
            test.runOnMainSync { controller.reconnect(config) }
            waitFor("exact reconnect with the final slot in use") {
                controller.state.value.let { state ->
                    state.connected && state.snapshotTarget != null && state.snapshotTarget != original &&
                        state.snapshot?.accessibleText()?.contains("NOVA_CORE_RETAINED_713") == true
                }
            }
            fun singleCoveredVisit() = usage.state.value.let {
                it.activeVisits == 1 && it.retainedVisits == 1 && it.used == 3 && it.reserved == 0
            }
            waitFor("original visit after reconnect", ::singleCoveredVisit)
            check(alerts.isEmpty() && invalidations.get() > beforeReconnect)
            val current = runBlocking { withTimeout(10_000) {
                checkNotNull(controller.state.first {
                    it.connected && !it.busy && it.coreTarget == originalTarget &&
                        it.snapshotTarget != null && it.snapshotTarget != original
                }.snapshotTarget)
            } }
            val retained = HerdrAlertTarget(current.sessionId, originalTarget)
            test.runOnMainSync {
                check(!controller.canOpenAlert(originalReceipt))
                check(controller.isViewingAlert(retained))
                controller.pinCore(checkNotNull(controller.state.value.coreInventory), terminal, true)
            }
            waitForPin(true, "initial pin")
            test.runOnMainSync { controller.selectCore(checkNotNull(controller.state.value.coreInventory), null) }
            waitFor("new terminal on the retained visit") {
                controller.state.value.let { state ->
                    val target = state.snapshotTarget
                    target != null && target.sessionId == current.sessionId && target.epoch > current.epoch &&
                        state.coreTarget?.terminalId == "t3" &&
                        state.snapshot?.accessibleText()?.contains("NOVA_CORE_RETAINED_713") == false && singleCoveredVisit()
                }
            }
            val displayed = runBlocking { withTimeout(10_000) {
                controller.state.first {
                    it.connected && !it.busy && it.coreTarget?.terminalId == "t3" && it.snapshotTarget != null
                }
            } }
            val created = checkNotNull(displayed.snapshotTarget)
            val createdTarget = checkNotNull(displayed.coreTarget)
            // Both uploads use synthetic files from the app's non-exported provider.
            val clipboard = checkNotNull(activity.getSystemService(ClipboardManager::class.java))
            var wroteClip = false
            val fixtureDir = File(app.cacheDir, "sftp-previews/" + UUID.randomUUID())
            check(fixtureDir.mkdirs())
            val document = File(fixtureDir, "document.txt")
            val image = File(fixtureDir, "image.png")
            try {
                document.writeText("picker fixture\n")
                val uri = FileProvider.getUriForFile(app, app.packageName + ".files", document)
                waitFor("upload enabled for the created terminal") {
                    onMain {
                        val target = controller.uploadTarget() ?: return@onMain false
                        check(target.terminal == createdTarget && target.frame == created)
                        val stale = controller.uploads.beginPicker(target.copy(frame = current))
                        controller.uploads.picked(stale, uri)
                        check(controller.uploads.state.value.error == R.string.herdr_core_upload_stale)
                        controller.uploads.dismiss()
                        val live = controller.uploads.beginPicker(target)
                        controller.uploads.picked(live, uri)
                        true
                    }
                }
                waitFor("confirmed document upload") { !controller.uploads.state.value.busy }
                check(controller.uploads.state.value.path?.endsWith("/document.txt") == true)
                test.runOnMainSync { controller.uploads.dismiss() }

                // The isolated host accepts exactly this translucent red pixel on t3.
                val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(0x80ff0000.toInt())
                    image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    bitmap.recycle()
                }
                val imageUri = FileProvider.getUriForFile(app, app.packageName + ".files", image)
                waitFor("active terminal before clipboard upload") {
                    onMain {
                        if (!activity.hasWindowFocus()) return@onMain false
                        val target = controller.uploadTarget() ?: return@onMain false
                        check(target.terminal == createdTarget && target.frame == created)
                        clipboard.setPrimaryClip(ClipData.newUri(activity.contentResolver, "Fixture", imageUri))
                        wroteClip = true
                        controller.uploadClipboardImage(activity)
                        true
                    }
                }
                waitFor("confirmed clipboard image upload") { !controller.uploads.state.value.busy }
                val imagePath = onMain {
                    val receipt = controller.uploads.state.value
                    check(receipt.error == null && receipt.path?.endsWith(".png") == true)
                    val clip = clipboard.primaryClip
                    check(clip?.itemCount == 1 && clip.getItemAt(0).uri == imageUri && clip.getItemAt(0).text == null) {
                        "The clipboard image changed without Copy path"
                    }
                    check(!controller.canPasteUpload(receipt, current))
                    check(controller.canPasteUpload(receipt, created))
                    checkNotNull(receipt.path)
                }
                val marker = imagePath.takeLast(12)
                fun visibleText() = controller.state.value.snapshot?.accessibleText().orEmpty().filterNot { it.isWhitespace() }
                check(marker !in visibleText())
                HerdrUploadUiChecks.clickPastePath(test, activity)
                waitFor("image path inserted by the dialog") {
                    controller.uploads.state.value.path == null && activity.hasWindowFocus() && marker in visibleText()
                }
                // Closing the dialog can be followed by an IME resize. Wait for the new
                // frame before erasing the pasted text, and reject any different target.
                waitFor("same Core input binding after the paste dialog") {
                    onMain {
                        check(clipboard.primaryClip?.getItemAt(0)?.uri == imageUri)
                        if (controller.state.value.snapshotTarget == null) return@onMain false
                        check(controller.state.value.snapshotTarget == created)
                        check(controller.send(byteArrayOf(21), created))
                        true
                    }
                }
            } finally {
                try {
                    if (wroteClip) onMain { clipboard.clearPrimaryClip() }
                } finally {
                    image.delete()
                    document.delete()
                    fixtureDir.delete()
                }
            }
            waitFor("input binding after upload") {
                onMain {
                    if (controller.state.value.snapshotTarget == null) return@onMain false
                    check(controller.state.value.snapshotTarget == created)
                    check(!controller.isViewingAlert(retained))
                    check(controller.canOpenAlert(retained))
                    controller.send("echo NOVA_STALE\r".toByteArray(), current)
                    controller.send(HerdrCoreChecks.blockedInput.toByteArray(), created)
                    true
                }
            }
            val receipt = HerdrAlertTarget(current.sessionId, createdTarget)
            waitFor("exact agent receipt and Inbox row") {
                (receipt to "permission") in alerts && controller.state.value.coreInventory?.inbox?.any {
                    it.id == "t3" && it.status?.kind == "permission"
                } == true
            }
            waitFor("original alert actionable") {
                onMain {
                    if (controller.state.value.snapshotTarget == null) return@onMain false
                    check(controller.isViewingAlert(receipt))
                    check(controller.openAlert(retained))
                    true
                }
            }
            waitFor("receipt opens the original terminal without another visit") {
                controller.state.value.let { state ->
                    val target = state.snapshotTarget
                    target != null && target.sessionId == current.sessionId && target.epoch > created.epoch &&
                        state.coreTarget == originalTarget &&
                        state.snapshot?.accessibleText()?.contains("NOVA_CORE_RETAINED_713") == true && singleCoveredVisit()
                }
            }
            waitForPin(true, "terminal switch")
            test.runOnMainSync {
                check(!controller.isViewingAlert(receipt))
                controller.pinCore(checkNotNull(controller.state.value.coreInventory), terminal, false)
            }
            waitForPin(false, "unpin")
            // Mount a fresh collector between each edit as the picker does.
            repeat(3) { pass ->
                for (enabled in listOf(true, false)) {
                    onMain {
                        controller.pinCore(checkNotNull(controller.state.value.coreInventory), terminal, enabled)
                    }
                    waitForPin(enabled, "toggle $pass ($enabled)")
                }
            }
            val actual = alerts.single { it.second == "permission" }.first
            waitFor("blocked alert actionable") {
                onMain {
                    if (controller.state.value.snapshotTarget == null) return@onMain false
                    check(controller.openAlert(actual))
                    true
                }
            }
            waitFor("return to the blocked terminal from its real receipt") {
                controller.state.value.let { state ->
                    state.snapshotTarget?.sessionId == current.sessionId && state.coreTarget == createdTarget &&
                        state.snapshot?.accessibleText()?.contains("NOVA_CORE_RETAINED_713") == false && singleCoveredVisit()
                }
            }
            // The final free visit is already in use. A real share must resume the same
            // detached Core controller without asking for another slot or pasting input.
            waitFor("active Core frame") { controller.state.value.snapshotTarget != null }
            test.waitForIdleSync()
            clock.addAndGet(30_000)
            click("Core detach before share", labeled(R.string.herdr_detach))
            waitFor("detach before share") { usage.state.value.activeVisits == 0 }
            check(completions.get() == 1L) { "A completed Core visit on the last free slot should count" }
            val host = runBlocking { app.traditionalHosts.save(null, "Core share fixture", config) }
            val key = herdrProviderKey(host.id, true)
            try {
                test.uiAutomation.withInteractiveWindows {
                    onMain {
                        val route = AppDestination.TraditionalHerdr(host, host.asPeer(config), true)
                        app.herdrControllers[key] = HerdrAttachment(controller, route, host.name)
                        activity.startActivity(Intent().setClassName(test.context.packageName, ShareSourceActivity::class.java.name)
                            .putExtra("small", true))
                    }
                    click("Herdr share picker", labeled(R.string.share_herdr))
                    click("detached Core row") { it.text?.contains(host.name) == true }
                    waitFor("Core upload review") {
                        find { it.text?.contains("fixture data.bin") == true } != null &&
                            find { it.text?.contains(config.endpoint) == true && it.text?.contains(createdTarget.terminalId) == true } != null &&
                            singleCoveredVisit()
                    }
                    click("confirmed Core share", labeled(R.string.share_upload))
                    waitFor("shared Core file receipt") {
                        val path = controller.uploads.state.value.path
                        path != null && find { it.text?.toString() == path } != null &&
                            controller.state.value.coreTarget == createdTarget && singleCoveredVisit()
                    }
                    test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    waitFor("dismiss Core receipt") { controller.uploads.state.value.idle }
                    click("detach after Core upload", labeled(R.string.herdr_detach))
                    waitFor("return from Core share") { onMain { activity.hasWindowFocus() } && usage.state.value.activeVisits == 0 }
                    waitFor("same retained Core viewer") { controller.state.value.snapshotTarget?.sessionId == current.sessionId }
                }
            } finally {
                onMain { app.herdrControllers.remove(key) }
                runBlocking { app.traditionalHosts.delete(host) }
            }
            val beforeClose = invalidations.get()
            test.uiAutomation.withInteractiveWindows {
                onMain { visible.value = true }
                waitFor("Core ready to close") {
                    usage.state.value.activeVisits == 1 && controller.state.value.snapshotTarget != null &&
                        find(labeled(R.string.herdr_actions)) != null
                }
                clock.addAndGet(30_000)
                click("open Core actions", labeled(R.string.herdr_actions))
                click("request Core close", labeled(R.string.herdr_close))
                waitFor("Core close confirmation") { find(labeled(R.string.herdr_close_title)) != null }
                check(completions.get() == 1L)
                click("confirm Core close", labeled(R.string.herdr_close))
                waitFor("Core closed") { !visible.value }
                check(completions.get() == 2L) { "Confirmed close should count exactly once" }
            }
            test.runOnMainSync {
                check(!controller.canOpenAlert(receipt))
                check(invalidations.get() > beforeClose)
            }
        } finally {
            test.runOnMainSync { visible.value = false; controller.close() }
            runBlocking { withTimeoutOrNull(3_000) { usage.state.first { it.retainedVisits == 0 } } }
            scope.cancel()
            if (previous == null) knownHosts.forget(config) else knownHosts.trust(config, previous)
        }
    }
}
