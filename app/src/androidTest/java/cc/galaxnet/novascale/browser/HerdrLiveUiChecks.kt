/* NovaScale for Android. Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.graphics.ColorUtils
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cc.galaxnet.novascale.AppDestination
import cc.galaxnet.novascale.HerdrAttachment
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.asPeer
import cc.galaxnet.novascale.core.TerminalCellPosition
import cc.galaxnet.novascale.herdr.HerdrController
import cc.galaxnet.novascale.herdr.HerdrScreen
import cc.galaxnet.novascale.terminal.NovaTerminalView
import cc.galaxnet.novascale.remote.*
import cc.galaxnet.novascale.review.LocalReviewClock
import cc.galaxnet.novascale.terminalfeature.TerminalSettings
import cc.galaxnet.novascale.terminalfeature.TerminalThemeCatalog
import cc.galaxnet.novascale.ui.NovaScaleTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import cc.galaxnet.novascale.billing.*
import cc.galaxnet.novascale.ui.configureNovaWindow
import java.io.File

/** Only used with scripts/test-herdr-native.py's private SSH/XDG fixture. */
internal object HerdrLiveUiChecks {
    fun run(test: Instrumentation, activity: ProxyTestActivity, port: Int, fingerprint: String, executable: String, name: String, recovery: Boolean = false) {
        require(port > 0 && fingerprint.startsWith("SHA256:") && executable.isNotBlank() && name.startsWith("novascale-test-"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val app = test.targetContext.applicationContext as NovaScaleApplication
        val backend = app.tailnetBackend
        var ledger: HerdrUsageRecord? = null
        val usageClock = java.util.concurrent.atomic.AtomicLong(0)
        val reviewClock = java.util.concurrent.atomic.AtomicLong(0)
        val completions = java.util.concurrent.atomic.AtomicInteger(0)
        val paywall = PaywallManager(UnavailableBillingStore(), PurchaseVerifier { error("Fixture only") },
            object : EntitlementCache {
                override suspend fun read(): CachedEntitlement? = null
                override suspend fun write(value: CachedEntitlement) = Unit
            }, scope, configured = false)
        val usage = HerdrUsageManager(object : HerdrUsageStore {
            override suspend fun read() = ledger
            override suspend fun write(value: HerdrUsageRecord) { ledger = value }
        }, paywall, scope, { 100 }, usageClock::get)
        val controller = HerdrController(test.targetContext, backend, scope, usage, "isolated-live-fixture")
        val notices = java.util.concurrent.atomic.AtomicInteger(0)
        scope.launch { controller.notices.collect { notices.incrementAndGet() } }
        val config = RemoteConnectionConfig(host = "127.0.0.1", port = port.toString(), username = "fixture",
            transport = SshTransport.DIRECT, authenticationKind = AuthenticationKind.NONE)
        val knownHosts = KnownHostStore(test.targetContext)
        val previousKey = knownHosts.fingerprint(config)
        val showing = mutableStateOf(true)
        val physicalKeyboard = mutableStateOf(true)
        val notifications = app.getSystemService(NotificationManager::class.java)
        val checkService = recovery && notifications.areNotificationsEnabled()
        val originalPreference = runBlocking { app.preferences.keepTerminalSessionsInBackground.first() }
        fun serviceNotice() = notifications.activeNotifications
            .firstOrNull { it.notification.channelId == "terminal_sessions" }?.notification
        val appearance = mutableStateOf(TerminalSettings())
        val theme = mutableStateOf(TerminalThemeCatalog.default)
        fun until(message: String, check: () -> Boolean) {
            repeat(300) { if (check()) return; Thread.sleep(100) }
            test.uiAutomation.takeScreenshot()?.let { bitmap ->
                java.io.File(activity.cacheDir, "round2-herdr-live-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            error("Herdr live UI timed out: $message")
        }
        fun find(label: String, forClick: Boolean = false, unselectedAction: Boolean = false): AccessibilityNodeInfo? {
            fun visit(node: AccessibilityNodeInfo?, action: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                node ?: return null
                // Some Android popup roots cannot refresh themselves while their
                // visible children remain actionable. Read a new root on each pass.
                node.refresh()
                // Compose can reuse the same virtual IDs when reopening the picker.
                // Use the refreshed row from this traversal instead of fetching a
                // cached parent again for two identically named workspaces.
                val row = if (node.isClickable) node else action
                if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label)) {
                    if (!forClick) return node
                    if (row?.isEnabled == true && (!unselectedAction ||
                            !row.isSelected && !row.isChecked && !node.isSelected && !node.isChecked)) return row
                }
                for (i in 0 until node.childCount) visit(node.getChild(i), row)?.let { return it }
                return null
            }
            return visit(test.uiAutomation.focusedApplicationRoot(), null)
        }
        fun click(label: String, settle: Boolean = true, unselectedAction: Boolean = false) {
            repeat(60) {
                val node = find(label, forClick = true, unselectedAction = unselectedAction)
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    test.waitForIdleSync()
                    if (settle) Thread.sleep(200)
                    return
                }
                Thread.sleep(100)
            }
            test.uiAutomation.takeScreenshot()?.let { bitmap ->
                java.io.File(activity.cacheDir, "round2-herdr-live-failure.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
            val tree = StringBuilder()
            fun dump(node: AccessibilityNodeInfo?, depth: Int = 0) {
                node ?: return
                node.refresh()
                val bounds = Rect().also(node::getBoundsInScreen)
                tree.appendLine("${" ".repeat(depth)}${node.className}: ${node.text} / ${node.contentDescription}; " +
                    "visible=${node.isVisibleToUser} enabled=${node.isEnabled} clickable=${node.isClickable} " +
                    "selected=${node.isSelected} checked=${node.isChecked} bounds=$bounds")
                for (i in 0 until node.childCount) dump(node.getChild(i), depth + 1)
            }
            dump(test.uiAutomation.focusedApplicationRoot())
            java.io.File(activity.cacheDir, "round2-herdr-live-failure.txt").writeText(tree.toString())
            error("Cannot click $label; pending=${controller.state.value.actionPending}, ready=${controller.state.value.navigation.ready}, tabs=${controller.state.value.navigation.visibleTabs.map { it.label }}")
        }
        fun enter(text: String) {
            fun field(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                node ?: return null
                if (node.isEditable) return node
                for (i in 0 until node.childCount) field(node.getChild(i))?.let { return it }
                return null
            }
            val input = field(test.uiAutomation.focusedApplicationRoot()) ?: error("Missing rename field")
            check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }))
            test.waitForIdleSync()
        }
        fun tapSelectedTab(label: String) {
            // Android accessibility omits ACTION_CLICK on an already selected tab.
            // A physical tap still reaches selectable and exercises the no-op endpoint action.
            val node = checkNotNull(find(label))
            check(node.isSelected && node.isEnabled)
            val bounds = Rect().also(node::getBoundsInScreen)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(test.uiAutomation.injectInputEvent(event, true))
                event.recycle()
            }
            test.waitForIdleSync()
        }
        fun ready() {
            var stableTarget: cc.galaxnet.novascale.herdr.HerdrInputTarget? = null
            var stableSince = SystemClock.uptimeMillis()
            until("coherent terminal after layout settles") { controller.state.value.let {
                check(it.actionError == null) { "Native endpoint action failed" }
                val coherent = it.connected && !it.recovering && it.snapshotTarget != null && it.navigation.ready && it.actionPending == null
                if (!coherent || stableTarget != it.snapshotTarget) {
                    stableTarget = it.snapshotTarget
                    stableSince = SystemClock.uptimeMillis()
                }
                coherent && SystemClock.uptimeMillis() - stableSince >= 500
            } }
        }
        fun terminalView(): NovaTerminalView {
            fun visit(view: View): NovaTerminalView? {
                if (view is NovaTerminalView) return view
                if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))?.let { return it }
                return null
            }
            return checkNotNull(visit(activity.window.decorView))
        }
        fun imeVisible(): Boolean {
            var visible = false
            test.runOnMainSync { visible = ViewCompat.getRootWindowInsets(activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true }
            return visible
        }
        fun keyboardAndAccessory(visible: Boolean) {
            until("keyboard and accessory ${if (visible) "shown" else "hidden"} together") {
                imeVisible() == visible && (find(activity.getString(R.string.cd_hide_keyboard)) != null) == visible
            }
            test.waitForIdleSync()
        }
        fun focusedTerminal() {
            until("terminal receives initial input focus") {
                var focused = false
                test.runOnMainSync { focused = terminalView().isFocused }
                focused
            }
        }
        fun uploadInputs() {
            val folder = File(app.cacheDir, "sftp-previews/" + java.util.UUID.randomUUID())
            check(folder.mkdirs())
            val file = File(folder, "fixture data.bin")
            val image = File(folder, "clipboard.png")
            val clipboard = app.getSystemService(ClipboardManager::class.java)
            fun receipt(): String {
                until("SFTP receipt") { controller.uploads.state.value.let { it.path != null || it.error != null } }
                val result = controller.uploads.state.value
                return checkNotNull(result.path) {
                    "Unexpected SFTP failure " + result.error?.let { app.resources.getResourceEntryName(it) }
                }
            }
            fun idle() {
                until("dismissed receipt") { controller.uploads.state.value.path == null }
                ready()
                focusedTerminal()
                if (!imeVisible()) click(activity.getString(R.string.herdr_keyboard))
                keyboardAndAccessory(true)
                ready()
            }
            try {
                file.writeBytes(ByteArray(280 * 256) { it.toByte() })
                val bitmap = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
                try { image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                fun uri(f: File) = FileProvider.getUriForFile(app, app.packageName + ".files", f)
                val photo = uri(image)
                val document = uri(file)
                val clip = ClipData.newUri(app.contentResolver, "fixture", photo)
                test.runOnMainSync {
                    clipboard.setPrimaryClip(clip)
                    val target = checkNotNull(controller.uploadTarget())
                    val stale = controller.uploads.beginPicker(target.copy(bootId = "stale"))
                    controller.uploads.picked(stale, document)
                    check(controller.uploads.state.value.error == R.string.herdr_core_upload_stale)
                    controller.uploads.dismiss()
                    val ticket = controller.uploads.beginPicker(target)
                    controller.uploads.picked(ticket, document)
                }
                fun terminalText() = controller.state.value.snapshot?.accessibleText().orEmpty().filterNot { it.isWhitespace() }
                val documentPath = receipt()
                check(documentPath.endsWith("/fixture data.bin") && "fixturedata.bin" !in terminalText())
                check(clipboard.primaryClip?.getItemAt(0)?.uri == photo)
                // The receipt can hide the IME. Wait for the replacement frame
                // before tapping so the stale-frame check remains meaningful.
                until("visible upload receipt") { find(activity.getString(R.string.herdr_upload_paste_path)) != null }
                ready()
                click(activity.getString(R.string.herdr_upload_paste_path))
                idle()
                until("direct paste of the quoted document path") {
                    "'${documentPath.replace(" ", "")}'" in terminalText()
                }
                check(clipboard.primaryClip?.getItemAt(0)?.uri == photo)
                // The clipboard still contains the image. A new upload cannot type its
                // URI or path until a separate user gesture explicitly requests that.
                click(activity.getString(R.string.cd_paste))
                val path = receipt()
                val marker = path.substringAfterLast('/').takeLast(12)
                check(path.endsWith(".png") && clipboard.primaryClip?.getItemAt(0)?.uri == photo)
                click(activity.getString(R.string.copy_path))
                idle()
                check(clipboard.primaryClip?.getItemAt(0)?.text?.toString() == path)
                check(marker !in terminalText() && "content://" !in terminalText())
                click(activity.getString(R.string.cd_paste))
                until("explicit accessory paste of the confirmed image path") { marker in terminalText() }
            } finally {
                clipboard.clearPrimaryClip()
                file.delete()
                image.delete()
                folder.delete()
            }
        }
        fun captureKeyboard(name: String) {
            test.uiAutomation.takeScreenshot()?.let { image ->
                java.io.File(activity.cacheDir, "herdr-keyboard-$name.png").outputStream().use {
                    image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                image.recycle()
            } ?: error("Keyboard screenshot unavailable")
        }
        fun swipeHistory(older: Boolean) {
            val bounds = Rect()
            test.runOnMainSync { check(terminalView().getGlobalVisibleRect(bounds)) }
            val down = SystemClock.uptimeMillis()
            val start = bounds.top + bounds.height() * if (older) .2f else .8f
            val end = bounds.top + bounds.height() * if (older) .8f else .2f
            for (step in 0..9) {
                val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 9 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), start + (end - start) * step / 9, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(test.uiAutomation.injectInputEvent(event, true)); event.recycle()
                SystemClock.sleep(16)
            }
        }
        fun wheelHistory(up: Boolean) {
            test.runOnMainSync {
                val view = terminalView()
                val coordinates = MotionEvent.PointerCoords().apply {
                    x = view.width / 2f; y = view.height / 2f
                    setAxisValue(MotionEvent.AXIS_VSCROLL, if (up) 1f else -1f)
                }
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(pointer), arrayOf(coordinates),
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
                check(view.dispatchGenericMotionEvent(event)); event.recycle()
            }
        }
        try {
            // The expected key comes from the newly generated fixture listener,
            // never from an unverified remote connection.
            knownHosts.trust(config, fingerprint)
            test.runOnMainSync {
                // Match MainActivity so the IME resizes the production screen
                // instead of intercepting swipes in a covered terminal area.
                activity.configureNovaWindow()
                activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                controller.connect(config, executable, name)
                activity.setContent { NovaScaleTheme(darkTheme = false) {
                    // Match the app scaffold. Only the keyboard owner consumes IME insets.
                    Box(Modifier.fillMaxSize().systemBarsPadding()) {
                        if (showing.value) CompositionLocalProvider(LocalReviewClock provides reviewClock::get, keyboardConfiguration(physicalKeyboard.value)) {
                            HerdrScreen(controller, config, appearance.value, theme.value,
                                onDetach = { showing.value = false }, onClose = { controller.close(); showing.value = false },
                                hostName = "Local Herdr fixture", onCompletedWork = { completions.incrementAndGet() })
                        } else Text("Detached fixture")
                    }
                } }
            }
            ready()
            until("connected foreground visit active") { usage.state.value.reserved == 1 && usage.state.value.activeVisits == 1 }
            usageClock.addAndGet(30_000)
            runBlocking { usage.tick() }
            check(usage.state.value.used == 1) { "Connected foreground usage was not charged" }
            val visitId = checkNotNull(ledger).visits.keys.single()
            focusedTerminal()
            keyboardAndAccessory(false)
            check(generateSequence(find(activity.getString(R.string.herdr_keyboard))) { it.parent }.any { !it.isEnabled })
            test.runOnMainSync { physicalKeyboard.value = false }
            click(activity.getString(R.string.herdr_keyboard))
            keyboardAndAccessory(true)
            // Inputs aimed at an obsolete surface during IME resize are discarded.
            ready()
            captureKeyboard("shown")
            val keyboardSession = controller.state.value.snapshotTarget!!.sessionId
            var keyboardHeight = 0
            test.runOnMainSync { keyboardHeight = terminalView().height }
            click(activity.getString(R.string.terminal_special_keys))
            until("Herdr special keys replace the IME") {
                !imeVisible() && find(activity.getString(R.string.terminal_key_reorder)) != null
            }
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            keyboardAndAccessory(true)
            ready()
            check(controller.state.value.snapshotTarget?.sessionId == keyboardSession)
            click("Ctl")
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            keyboardAndAccessory(false)
            ready()
            check(showing.value && controller.state.value.snapshotTarget?.sessionId == keyboardSession) {
                "Dismissing the keyboard detached Herdr"
            }
            test.runOnMainSync { check(terminalView().height > keyboardHeight) { "Hidden keyboard left unused terminal space" } }
            captureKeyboard("hidden")
            SessionResumeUiChecks.backgroundAndResume(test, activity)
            ready()
            keyboardAndAccessory(false)
            click(activity.getString(R.string.herdr_keyboard))
            keyboardAndAccessory(true)
            check(find("Ctl")?.isSelected == false) { "Hidden accessory retained its one-shot Ctrl modifier" }
            click(activity.getString(R.string.cd_hide_keyboard))
            keyboardAndAccessory(false)
            click(activity.getString(R.string.herdr_keyboard))
            keyboardAndAccessory(true)
            ready()
            uploadInputs()
            check(controller.state.value.snapshotTarget?.sessionId == keyboardSession && usage.state.value.used == 1)
            // Escape starts a readline Meta chord; Ctrl+C clears it before
            // typing a command so the fixture does not invoke history search.
            click("Esc")
            ready()
            click("Ctl")
            ready()
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_C)
            test.waitForIdleSync()
            until("accessory Ctrl+C acknowledged") { controller.state.value.snapshot?.accessibleText()?.contains("^C") == true }
            ready()
            Thread.sleep(300)
            // End the marker with a newline so a shell prompt redraw on tab
            // reactivation cannot overwrite a partial output line.
            test.sendStringSync("echo NOVA''SCALE_UI")
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            until("hardware/accessory input output") { controller.state.value.snapshot?.accessibleText()?.contains("NOVASCALE_UI") == true }
            val beforeBackground = checkNotNull(controller.state.value.snapshotTarget).sessionId
            SessionResumeUiChecks.backgroundAndResume(test, activity)
            ready()
            check(showing.value && controller.state.value.snapshotTarget?.sessionId == beforeBackground) {
                "Backgrounding detached or replaced the Herdr session"
            }
            check(ledger?.visits?.keys?.single() == visitId && usage.state.value.used == 1) {
                "Foreground return started another metered visit"
            }
            if (recovery) {
                if (checkService) {
                    runBlocking(Dispatchers.Main) {
                        check(app.terminalSessions.sessions.value.isEmpty() && app.herdrControllers.isEmpty())
                        app.herdrControllers[name] = HerdrAttachment(controller, AppDestination.TerminalSettings, name)
                    }
                    runBlocking { app.preferences.setKeepTerminalSessionsInBackground(true) }
                    until("foreground service for native Herdr") { serviceNotice()?.actions?.size == 1 }
                }
                test.runOnMainSync { controller.send("NOVA_BG_PROOF=retained\r".toByteArray(), controller.state.value.snapshotTarget) }
                fun typeAndSee(marker: String) {
                    ready()
                    test.runOnMainSync {
                        val view = terminalView()
                        view.requestTerminalInput(showSoftwareKeyboard = false)
                        check(view.onCreateInputConnection(android.view.inputmethod.EditorInfo())
                            .commitText("echo RESUME''_$marker'_'${'$'}NOVA_BG_PROOF\r", 1))
                    }
                    until("input after background: $marker") {
                        controller.state.value.snapshot?.accessibleText()?.contains("RESUME_${marker}_retained") == true
                    }
                }
                SessionResumeUiChecks.backgroundAndResume(test, activity, backgroundMs = 65_000)
                ready()
                check(controller.state.value.snapshotTarget?.sessionId == beforeBackground) { "Healthy idle bridge was replaced" }
                typeAndSee("HEALTHY")
                // The isolated SSH server then discards this bridge's data while
                // continuing to answer SSH keepalives. A new bridge is unaffected.
                test.runOnMainSync { controller.send(
                    "(sleep 1; touch nova_fixture_stall; echo STALLED) &\r".toByteArray(), controller.state.value.snapshotTarget) }
                SessionResumeUiChecks.backgroundAndResume(test, activity, backgroundMs = 32_000)
                until("stalled bridge replaced after foreground") {
                    controller.state.value.let { it.connected && it.snapshotTarget?.sessionId?.let { id -> id != beforeBackground } == true }
                }
                typeAndSee("RECOVERED")
                val recoveredId = controller.state.value.snapshotTarget!!.sessionId
                // Subscribe before returning. The UI can stay busy for the entire
                // probe, so waiting for instrumentation idle first can miss it.
                val detachDuringProbe = scope.async {
                    controller.state.first { it.recovering && it.connected && app.terminalLifecycle.visible }
                    showing.value = false
                }
                test.runOnMainSync { controller.send(
                    "(sleep 1; touch nova_fixture_stall; echo STALLED) &\r".toByteArray(), controller.state.value.snapshotTarget) }
                SessionResumeUiChecks.backgroundAndResume(test, activity, backgroundMs = 32_000)
                until("detached during foreground probe") { detachDuringProbe.isCompleted && !showing.value }
                test.waitForIdleSync()
                Thread.sleep(6_000)
                check(!controller.state.value.recovering && controller.state.value.connected &&
                    controller.state.value.snapshotTarget?.sessionId.let { it == null || it == recoveredId }) {
                    "Detached screen continued automatic recovery"
                }
                test.runOnMainSync { showing.value = true }
                until("reattached screen recovered") {
                    controller.state.value.let { it.connected && !it.recovering && it.snapshotTarget?.sessionId?.let { id -> id != recoveredId } == true }
                }
                typeAndSee("REATTACHED")
                check(showing.value && controller.state.value.sessionName == name)
                check(ledger?.visits?.keys?.single() == visitId && usage.state.value.used == 1) { "Recovery consumed another daily visit" }
                if (checkService) {
                    until("foreground service after reconnect") { serviceNotice()?.actions?.size == 1 }
                    runBlocking(Dispatchers.Main) {
                        check(app.terminalSessions.sessions.value.isEmpty())
                        check(app.herdrControllers.size == 1 && app.herdrControllers[name]?.controller === controller)
                    }
                    checkNotNull(serviceNotice()).actions.single().actionIntent.send()
                    until("notification closes local attachment") {
                        controller.state.value.stoppedByService && !showing.value && serviceNotice() == null
                    }
                }
                return
            }
            test.runOnMainSync { controller.send("python3 nova_fixture_colors.py\r".toByteArray(), controller.state.value.snapshotTarget) }
            fun colorRun(marker: String) = controller.state.value.snapshot?.rows?.flatMap { it.runs }?.firstOrNull { marker in it.text }
            until("dark startup colors") { colorRun("NOVA_CONTRAST")?.foregroundArgb == theme.value.foreground }
            until("OSC 8 target survives remote frame rendering") {
                controller.state.value.snapshot?.rows?.any { row ->
                    row.links.any { it.destination() == "https://fixture.invalid/remote" }
                } == true
            }
            val explicit = checkNotNull(colorRun("NOVA_EXPLICIT"))
            val light = TerminalThemeCatalog.resolve("nova_light", emptyList())
            test.runOnMainSync { theme.value = light }
            until("theme updates retained terminal") { controller.state.value.snapshot?.defaultBackgroundArgb == light.background }
            until("normal and faint text remain readable after a live theme change") {
                val normal = colorRun("NOVA_CONTRAST") ?: return@until false
                val dim = colorRun("NOVA_DIM") ?: return@until false
                val dimColor = android.graphics.Color.rgb(
                    android.graphics.Color.red(dim.foregroundArgb) * 2 / 3,
                    android.graphics.Color.green(dim.foregroundArgb) * 2 / 3,
                    android.graphics.Color.blue(dim.foregroundArgb) * 2 / 3)
                normal.backgroundArgb == 0xff303959.toInt() && dim.faint &&
                    ColorUtils.calculateContrast(normal.foregroundArgb, normal.backgroundArgb) >= 4.5 &&
                    ColorUtils.calculateContrast(dimColor, dim.backgroundArgb) >= 3.0
            }
            check(colorRun("NOVA_EXPLICIT")?.let { it.foregroundArgb == explicit.foregroundArgb && it.backgroundArgb == explicit.backgroundArgb } == true)
            test.runOnMainSync { appearance.value = appearance.value.copy(herdrImproveTextContrast = false) }
            until("contrast off restores original default foreground") { colorRun("NOVA_CONTRAST")?.foregroundArgb == light.foreground }
            test.runOnMainSync { appearance.value = appearance.value.copy(herdrImproveTextContrast = true) }
            until("contrast on repaints without new remote output") { colorRun("NOVA_CONTRAST")?.foregroundArgb?.let { it != light.foreground } == true }
            test.runOnMainSync { theme.value = TerminalThemeCatalog.default }
            until("returning to dark theme restores original foreground") { colorRun("NOVA_CONTRAST")?.foregroundArgb == theme.value.foreground }
            ready()
            test.runOnMainSync { controller.send("seq 1 200; echo NOVA''SCROLL_BOTTOM\r".toByteArray(), controller.state.value.snapshotTarget) }
            until("scroll fixture output") { controller.state.value.snapshot?.accessibleText()?.contains("NOVASCROLL_BOTTOM") == true }
            ready()
            TerminalFindChecks(test, activity).herdr("NOVASCROLL_BOTTOM", core = false)
            ready()
            val noticesBeforeScroll = notices.get()
            swipeHistory(older = true)
            until("finger swipe reveals remote history") {
                val text = controller.state.value.snapshot?.accessibleText().orEmpty()
                text.isNotEmpty() && "NOVASCROLL_BOTTOM" !in text
            }
            fun firstHistoryRow(): Int? = controller.state.value.snapshot?.accessibleText()?.lineSequence()
                ?.map { it.trim { character -> character.isWhitespace() || character in '\u2500'..'\u259f' } }
                ?.mapNotNull { it.toIntOrNull() }?.firstOrNull()
            // The first frame off the bottom can arrive before the last swipe frame.
            // A change in unrelated screen text does not acknowledge the first wheel tick.
            var afterSwipe: Int? = null
            var stableSince = SystemClock.uptimeMillis()
            until("numbered history settles after the swipe") {
                val row = firstHistoryRow()
                if (row != afterSwipe) {
                    afterSwipe = row
                    stableSince = SystemClock.uptimeMillis()
                }
                row != null && SystemClock.uptimeMillis() - stableSince >= 400
            }
            // Hold a number on the live TUI, then drag through the next line
            // without lifting. The host must stay at the same history position.
            val first = checkNotNull(afterSwipe)
            val grid = checkNotNull(controller.state.value.snapshot)
            val row = grid.rows.first { it.runs.joinToString("") { run -> run.text }.contains(first.toString()) }
            val line = checkNotNull(row.cellText).textBetween(0, grid.columns - 1)
            val column = line.indexOf(first.toString())
            check(column >= 0)
            val bounds = Rect()
            test.runOnMainSync { check(terminalView().getGlobalVisibleRect(bounds)) }
            val down = SystemClock.uptimeMillis()
            fun touchNumber(action: Int, col: Int, lineIndex: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.left + (col + .5f) * bounds.width() / grid.columns,
                    bounds.top + (lineIndex + .5f) * bounds.height() / grid.rowCount, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(test.uiAutomation.injectInputEvent(event, true))
                event.recycle()
            }
            touchNumber(MotionEvent.ACTION_DOWN, column, row.rowIndex)
            SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 200)
            touchNumber(MotionEvent.ACTION_MOVE, column + 4, row.rowIndex + 1)
            touchNumber(MotionEvent.ACTION_UP, column + 4, row.rowIndex + 1)
            test.waitForIdleSync()
            captureKeyboard("held-selection")
            var copied = ""
            test.runOnMainSync {
                val clipboard = app.getSystemService(ClipboardManager::class.java)
                if (terminalView().performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null)) {
                    copied = clipboard.primaryClip?.getItemAt(0)?.text.toString()
                    clipboard.clearPrimaryClip()
                }
            }
            val expected = grid.selectedText(TerminalCellPosition(row.rowIndex, column),
                TerminalCellPosition(row.rowIndex + 1, column + 4))
            check(copied == expected && copied.lines().size == 2) {
                "Expected two selected rows (${expected.length} chars), got ${copied.lines().size} rows (${copied.length} chars)"
            }
            check(firstHistoryRow() == first)
            val historyStart = checkNotNull(afterSwipe) - 3
            wheelHistory(up = true)
            until("pointer wheel reveals exactly three older rows") { firstHistoryRow() == historyStart }
            // Rapid events share stale displayed surfaces. Every three-line wheel
            // tick must accumulate on the server, including a direction reversal.
            repeat(12) { wheelHistory(up = true) }
            until("rapid scroll preserves every relative row") { firstHistoryRow() == historyStart - 36 }
            repeat(4) { wheelHistory(up = false) }
            repeat(2) { wheelHistory(up = true) }
            until("direction reversal preserves input order") { firstHistoryRow() == historyStart - 30 }
            repeat(10) { wheelHistory(up = false) }
            until("wheel round trip restores the initial history position") { firstHistoryRow() == historyStart }
            repeat(4) { swipeHistory(older = false) }
            until("swipe returns to live bottom") { controller.state.value.snapshot?.accessibleText()?.contains("NOVASCROLL_BOTTOM") == true }
            test.runOnMainSync { controller.send("python3 nova_fixture_mouse.py\r".toByteArray(), controller.state.value.snapshotTarget) }
            until("mouse reporting app ready") { controller.state.value.snapshot?.accessibleText()?.contains("APP_WHEEL_READY") == true }
            wheelHistory(up = true)
            until("application received semantic wheel input") { controller.state.value.snapshot?.accessibleText()?.contains("APP_WHEEL_OK") == true }
            test.runOnMainSync { controller.send("echo NOVA''SCALE_UI\r".toByteArray(), controller.state.value.snapshotTarget) }
            until("input remains usable after scrolling") { controller.state.value.snapshot?.accessibleText()?.contains("NOVASCALE_UI") == true }
            check(notices.get() == noticesBeforeScroll) { "Scrolling interrupted the terminal with a notice" }
            val initialWorkspace = checkNotNull(controller.state.value.navigation.workspace)
            val originalTab = controller.state.value.navigation.visibleTabs.single()
            // The server initially gives the workspace and first tab the same directory label.
            // Use a unique fixture label so accessibility clicks cannot open the header's agent picker.
            click(activity.getString(R.string.herdr_tab_options, originalTab.label))
            click(activity.getString(R.string.herdr_tab_rename))
            enter("Original tab")
            click(activity.getString(R.string.action_save))
            ready()
            val initialTab = originalTab.copy(label = "Original tab")
            click(activity.getString(R.string.herdr_tab_new))
            ready()
            until("new native tab") { controller.state.value.navigation.visibleTabs.size == 2 }
            val newTab = controller.state.value.navigation.visibleTabs.first { it.id != initialTab.id }
            click(activity.getString(R.string.herdr_tab_options, newTab.label))
            click(activity.getString(R.string.herdr_tab_rename))
            enter("Review tab")
            click(activity.getString(R.string.action_save))
            ready()
            until("renamed remote tab") { controller.state.value.navigation.tabs.any { it.id == newTab.id && it.label == "Review tab" } }
            click(activity.getString(R.string.herdr_keyboard))
            ready()
            test.sendStringSync("echo NATIVE''_TABS")
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            until("input after native navigation") { controller.state.value.snapshot?.accessibleText()?.contains("NATIVE_TABS") == true }
            click(activity.getString(R.string.herdr_workspaces))
            click(activity.getString(R.string.herdr_workspace_new))
            ready()
            until("new native workspace") { controller.state.value.navigation.workspaces.size == 2 }
            val otherWorkspace = checkNotNull(controller.state.value.navigation.workspace)
            val lastTab = controller.state.value.navigation.visibleTabs.single()
            click(activity.getString(R.string.herdr_tab_options, lastTab.label))
            click(activity.getString(R.string.herdr_tab_close))
            until("last-tab warning") { find(activity.getString(R.string.herdr_tab_close_last_help)) != null }
            click(activity.getString(R.string.action_cancel))
            check(controller.state.value.navigation.visibleTabs.single().id == lastTab.id)
            click(activity.getString(R.string.herdr_workspaces))
            click(initialWorkspace.label, unselectedAction = true)
            ready()
            until("workspace restored") { controller.state.value.navigation.workspace?.id == initialWorkspace.id }
            val noticesBeforeSwitching = notices.get()
            // Type through the actual editor as soon as the new displayed target
            // is ready, without ready()'s layout-settling delay. Controller state
            // may be ahead of the AndroidView and its input connection.
            val inputBinding = NovaTerminalView::class.java.getDeclaredField("inputBinding").apply { isAccessible = true }
            val inputConnection = NovaTerminalView::class.java.getDeclaredField("connection").apply { isAccessible = true }
            fun typeAfterSwitch(marker: String, focused: () -> Boolean) {
                until("new window input target $marker") {
                    var submitted = false
                    test.runOnMainSync {
                        val current = controller.state.value
                        val target = current.snapshotTarget
                        val view = terminalView()
                        if (focused() && current.actionPending == null && current.navigation.ready && target != null &&
                            inputBinding.get(view) == target && view.hasWindowFocus() && view.isFocused) {
                            // The keyboard may remain hidden after dismissing a sheet.
                            // Simulate its editor handshake in that case, then use the
                            // view's bound input callback rather than the controller.
                            val ime = inputConnection.get(view) as? android.view.inputmethod.InputConnection
                                ?: view.onCreateInputConnection(android.view.inputmethod.EditorInfo())
                            submitted = ime.commitText("echo FAST''_$marker\r", 1)
                        }
                    }
                    submitted
                }
                until("immediate input reached $marker") { controller.state.value.snapshot?.accessibleText()?.contains("FAST_$marker") == true }
                check(notices.get() == noticesBeforeSwitching) { "Switching windows rejected input with a retry notice" }
            }
            repeat(3) { index ->
                click(initialTab.label, settle = false, unselectedAction = true)
                typeAfterSwitch("FIRST_$index") { controller.state.value.navigation.visibleTabs.any { it.id == initialTab.id && it.focused } }
                click("Review tab", settle = false)
                typeAfterSwitch("SECOND_$index") { controller.state.value.navigation.visibleTabs.any { it.id == newTab.id && it.focused } }
                tapSelectedTab("Review tab")
                typeAfterSwitch("SAME_$index") { controller.state.value.navigation.visibleTabs.any { it.id == newTab.id && it.focused } }
                click(activity.getString(R.string.herdr_workspaces))
                // Both fixture workspaces use the same directory name. Resolve the
                // label's selectable parent and choose the unchecked row.
                click(otherWorkspace.label, settle = false, unselectedAction = true)
                typeAfterSwitch("OTHER_$index") { controller.state.value.navigation.workspace?.id == otherWorkspace.id }
                click(activity.getString(R.string.herdr_workspaces))
                click(initialWorkspace.label, settle = false, unselectedAction = true)
                typeAfterSwitch("BACK_$index") { controller.state.value.navigation.workspace?.id == initialWorkspace.id }
            }
            click(activity.getString(R.string.herdr_tab_options, "Review tab"))
            click(activity.getString(R.string.herdr_tab_close))
            click(activity.getString(R.string.action_close))
            ready()
            until("remote tab closed") { controller.state.value.navigation.tabs.none { it.id == newTab.id } }
            check(controller.state.value.navigation.visibleTabs.single().id == initialTab.id)
            until("original pane preserved") { controller.state.value.snapshot?.accessibleText()?.contains("NOVASCALE_UI") == true }
            click(activity.getString(R.string.herdr_tab_new))
            ready()
            until("shell-exit fixture tab") { controller.state.value.navigation.visibleTabs.size == 2 }
            val exitingTab = controller.state.value.navigation.visibleTabs.first { it.id != initialTab.id }
            click(activity.getString(R.string.herdr_tab_options, exitingTab.label))
            click(activity.getString(R.string.herdr_tab_rename))
            enter("Exit fixture")
            click(activity.getString(R.string.action_save))
            ready()
            test.runOnMainSync { controller.send("exit\r".toByteArray(), controller.state.value.snapshotTarget) }
            until("exited Herdr shell removed from navigation") { controller.state.value.navigation.tabs.none { it.id == exitingTab.id } }
            until("exited Herdr tab removed from bar") { find("Exit fixture") == null }
            check(controller.state.value.navigation.visibleTabs.single().id == initialTab.id)
            ready()
            val original = controller.state.value.snapshotTarget!!.sessionId
            // Detach once with physical keys, then reopen on a touch-only device.
            test.runOnMainSync { physicalKeyboard.value = true }
            repeat(2) { pass ->
                val marker = "NOVASCALE_BOTTOM_$pass"
                ready()
                focusedTerminal()
                keyboardAndAccessory(pass > 0)
                test.runOnMainSync {
                    controller.send("python3 nova_fixture_scroll.py $pass\r".toByteArray(), controller.state.value.snapshotTarget)
                }
                until("latest fixture output $pass") { controller.state.value.snapshot?.accessibleText()?.contains(marker) == true }
                reviewClock.addAndGet(if (pass == 0) 30_000L else 29_999L)
                click(activity.getString(R.string.herdr_detach))
                until("detach UI") { find("Detached fixture") != null }
                check(completions.get() == 1) { "Only the 30-second Herdr detach should count" }
                check(controller.state.value.connected) { "Detach closed the connection" }
                until("remote client scrolled the hidden pane $pass") {
                    val text = controller.state.value.snapshot?.accessibleText().orEmpty()
                    "HISTORY_ROW_" in text && marker !in text
                }
                test.runOnMainSync { physicalKeyboard.value = false; showing.value = true }
                until("retained reopen shows latest output $pass") {
                    controller.state.value.snapshot?.accessibleText()?.contains(marker) == true
                }
                ready()
                check(controller.state.value.snapshotTarget!!.sessionId == original) { "UI return replaced the retained connection" }
                check(checkNotNull(ledger).visits.keys.single() == visitId && usage.state.value.used == 1) { "Retained reopen charged a new visit" }
            }
            // Replacing the transport for recovery retains the logical paid visit.
            test.runOnMainSync { controller.reconnect(config) }
            ready()
            check(checkNotNull(ledger).visits.keys.single() == visitId && usage.state.value.used == 1)
            // Exercise the production reconnect button after a controlled local
            // transport close. The selected name and non-default executable must survive.
            test.runOnMainSync { controller.close() }
            click(activity.getString(R.string.herdr_reconnect))
            ready()
            check(checkNotNull(ledger).visits.keys.single() != visitId) { "Explicit close reused an ended visit" }
            check(usage.state.value.used == 1 && usage.state.value.reserved == 1)
            check(controller.state.value.sessionName == name && controller.executable == executable) { "Reconnect changed session settings" }
            check(controller.state.value.snapshotTarget!!.sessionId != original)
            until("same remote pane after reconnect") { controller.state.value.snapshot?.accessibleText()?.contains("NOVASCALE_BOTTOM_1") == true }
            // Touch input is available again on a newly mounted terminal.
            click(activity.getString(R.string.herdr_keyboard))
            keyboardAndAccessory(true)
            ready()
            Thread.sleep(300)
            test.uiAutomation.takeScreenshot()?.let { bitmap ->
                java.io.File(activity.cacheDir, "round2-herdr-live.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            reviewClock.addAndGet(30_000)
            click(activity.getString(R.string.cd_close_terminal))
            click(activity.getString(R.string.action_cancel))
            check(completions.get() == 1) { "Cancelling close counted as completed work" }
            check(controller.state.value.connected) { "Cancelling close disconnected" }
            // Enter through Share while the TUI is still open. Browse the saved
            // host to rediscover the running session without replacing it.
            ready()
            val before = checkNotNull(controller.uploadTarget())
            val visits = checkNotNull(ledger).visits.keys.toSet()
            val host = runBlocking { app.traditionalHosts.save(null, "TUI share fixture", config) }
            try {
                test.runOnMainSync {
                    val route = AppDestination.TraditionalHerdr(host, host.asPeer(config), false)
                    app.herdrControllers[host.id] = HerdrAttachment(controller, route, host.name)
                    activity.startActivity(Intent().setClassName(test.context.packageName, ShareSourceActivity::class.java.name))
                }
                click(activity.getString(R.string.share_herdr))
                until("retained TUI row") { find(name) != null }
                click(activity.getString(R.string.herdr_title))
                click(host.name)
                // Compose deliberately removes the click action on an already
                // selected radio row. The active session must be preselected.
                until("running TUI selected") {
                    find(name)?.parent?.isChecked == true &&
                        find(activity.getString(R.string.herdr_connect), forClick = true) != null
                }
                check(find(activity.getString(R.string.herdr_session_new)) == null)
                click(activity.getString(R.string.herdr_connect))
                until("TUI attachment review") { find("fixture data.bin") != null }
                click(activity.getString(R.string.share_upload))
                until("incoming TUI receipt") { controller.uploads.state.value.path?.endsWith("/fixture data.bin") == true }
                until("TUI path decision") { find(activity.getString(R.string.herdr_upload_paste_path)) != null }
                check(before.matchesForPaste(controller.uploadTarget(), controller.state.value.snapshotTarget))
                check(checkNotNull(ledger).visits.keys == visits)
                test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                until("dismiss share") { controller.uploads.state.value.idle }
                click(activity.getString(R.string.herdr_detach))
                until("return from TUI share") { activity.hasWindowFocus() }
                check(completions.get() == 1) { "An incoming share counted as a session exit" }
            } finally {
                test.runOnMainSync { app.herdrControllers.remove(host.id) }
                runBlocking { app.traditionalHosts.delete(host) }
            }
            ready()
            reviewClock.addAndGet(30_000)
            test.runOnMainSync { controller.stopFromService() }
            until("service stop leaves the viewer") { !showing.value }
            check(completions.get() == 1) { "An automatic service stop counted as a user exit" }
        } finally {
            if (checkService) {
                test.runOnMainSync { app.herdrControllers.remove(name) }
                runBlocking { app.preferences.setKeepTerminalSessionsInBackground(originalPreference) }
            }
            test.runOnMainSync { controller.close() }
            // Native cleanup suspends on the IO dispatcher; let it complete
            // before ending the scope and removing the temporary key.
            runBlocking { delay(300) }
            scope.cancel()
            if (previousKey == null) knownHosts.forget(config) else knownHosts.trust(config, previousKey)
        }
        HerdrAppearanceChecks.run(test, activity)
    }
}
