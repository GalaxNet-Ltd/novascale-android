// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.desktop.DesktopCanvas
import cc.galaxnet.novascale.desktop.DesktopController
import cc.galaxnet.novascale.desktop.DesktopScreen
import cc.galaxnet.novascale.review.LocalReviewClock
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Only for the synthetic Windows host in test-desktop.py. No remote desktop pixels are saved. */
internal class DesktopControlsChecks(
    private val test: Instrumentation, private val activity: Activity, private val viewer: DesktopController,
) {
    private val automation = test.uiAutomation
    private fun ui(block: () -> Unit) = test.runOnMainSync(block)

    private fun waitFor(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label (message resource ${viewer.error})" }
            SystemClock.sleep(50)
        }
    }

    private fun find(label: String) = find { it.contentDescription?.toString() == label || it.text?.toString() == label }

    private fun find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?, parent: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            node ?: return null
            node.refresh()
            val action = if (node.isClickable) node else parent
            if (node.isVisibleToUser && matches(node)) return if (node.isEditable) node else action ?: node
            for (i in 0 until node.childCount) visit(node.getChild(i), action)?.let { return it }
            return null
        }
        return visit(automation.focusedApplicationRoot(), null)
    }

    // Compose exposes selection on non-tab buttons as a checked state.
    private fun modifierArmed(label: String) = find(label)?.let { it.isChecked || it.isSelected }

    private fun click(id: Int, vararg args: Any) {
        val label = activity.getString(id, *args)
        waitFor(label) { find(label)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
    }

    private fun connectFromSheet(port: Int) {
        fun fill(password: Boolean, value: String) {
            waitFor("editable desktop field") {
                val input = find { it.isEditable && it.isPassword == password }
                input?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }) == true
            }
        }
        val connect = activity.getString(R.string.desktop_connect)
        waitFor("ready connection sheet") { find("21118") != null && find(connect)?.isEnabled == true }
        fill(password = false, value = "0")
        waitFor("invalid port blocks Connect") { find(connect)?.isEnabled == false }
        fill(password = false, value = port.toString())
        waitFor("valid port enables Connect") { find(connect)?.isEnabled == true }
        fill(password = true, value = "monitors")
        waitFor("opt-in password storage") { find(activity.getString(R.string.desktop_save))?.isChecked == false }
        check(!viewer.busy)
        click(R.string.desktop_connect)
    }

    private fun canvas(view: View): DesktopCanvas? {
        if (view is DesktopCanvas) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) canvas(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun presented(index: Int) {
        waitFor("monitor $index") {
            var ready = false
            ui {
                ready = viewer.control && viewer.display?.display == index && viewer.switchingTo == null &&
                    canvas(activity.window.decorView)?.isAvailable == true
            }
            ready
        }
    }

    // A transformed TextureView can paint over sibling controls even when
    // accessibility still reports the toolbar as visible. Check the actual pixels.
    private fun checkZoomedToolbar(content: ComposeView) {
        fun bounds(id: Int) = Rect().also(checkNotNull(find(activity.getString(id)))::getBoundsInScreen)
        val bar = bounds(R.string.desktop_exit).apply {
            union(bounds(R.string.desktop_menu))
            inset(2, 2)
        }
        fun barPixels(): IntArray {
            val shot = checkNotNull(automation.takeScreenshot())
            return try {
                IntArray(bar.width() * bar.height()).also {
                    shot.getPixels(it, 0, bar.width(), bar.left, bar.top, bar.width(), bar.height())
                }
            } finally { shot.recycle() }
        }
        val mouse = activity.getString(R.string.desktop_mouse)
        if (find(mouse)?.isChecked == true) {
            click(R.string.desktop_mouse)
            waitFor("clear gesture area") { find(mouse)?.isChecked == false }
        }
        // Let the setup window finish dismissing before sending physical touches.
        SystemClock.sleep(650)
        val view = Rect()
        fun transform(): FloatArray {
            val values = FloatArray(9)
            ui {
                val canvas = checkNotNull(canvas(content))
                check(canvas.getGlobalVisibleRect(view))
                canvas.getTransform(null).getValues(values)
            }
            return values
        }
        val fit = transform()
        check(bar.bottom <= view.top)
        val before = barPixels()
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, halfSpan: Float, y: Float = .5f) {
            val count = if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) 1 else 2
            val event = MotionEvent.obtain(
                down, SystemClock.uptimeMillis(), action, count,
                Array(count) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } },
                Array(count) { MotionEvent.PointerCoords().apply {
                    x = view.exactCenterX() + view.width() * halfSpan * (if (it == 0) -1 else 1)
                    this.y = view.top + view.height() * y
                    size = 1f
                    pressure = 1f
                } }, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            try { test.sendPointerSync(event) } finally { event.recycle() }
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, .08f)
        send(MotionEvent.ACTION_POINTER_DOWN or second, .08f)
        for (step in 1..5) {
            SystemClock.sleep(32)
            send(MotionEvent.ACTION_MOVE, .08f + step * .05f)
        }
        SystemClock.sleep(32)
        send(MotionEvent.ACTION_MOVE, .33f, .32f)
        send(MotionEvent.ACTION_POINTER_UP or second, .33f, .32f)
        send(MotionEvent.ACTION_UP, .33f, .32f)
        SystemClock.sleep(450)
        val zoom = transform()
        check(zoom[Matrix.MSCALE_X] > 3.9f * fit[Matrix.MSCALE_X] && zoom[Matrix.MTRANS_Y] < -bar.height()) {
            "Unexpected pinch from ${fit.contentToString()} to ${zoom.contentToString()} in $view"
        }
        val after = barPixels()
        val changed = before.indices.count { before[it] != after[it] }
        check(changed < before.size / 100) { "Zoom changed $changed of ${before.size} toolbar pixels" }
        click(R.string.desktop_menu)
        click(R.string.desktop_fit)
        waitFor("fit after zoom") { transform().contentEquals(fit) }
    }

    fun run(port: Int) = automation.withInteractiveWindows {
        lateinit var content: ComposeView
        val clock = AtomicLong()
        val physicalKeyboard = mutableStateOf(false)
        val exits = AtomicInteger()
        val completions = AtomicInteger()
        ui {
            // Match the main activity. Legacy Android otherwise consumes IME
            // insets at the decor view before Compose can see them.
            (activity as ComponentActivity).configureNovaWindow()
            content = ComposeView(activity)
            activity.setContentView(content)
            content.setContent {
                NovaScaleTheme(darkTheme = true) {
                    Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                        CompositionLocalProvider(LocalReviewClock provides clock::get, keyboardConfiguration(physicalKeyboard.value)) {
                            DesktopScreen(viewer, onCompletedWork = { completions.incrementAndGet() }) { exits.incrementAndGet() }
                        }
                    }
                }
            }
        }
        try {
            connectFromSheet(port)
            presented(0)
            check(viewer.display?.platform == "Windows")
            val first = checkNotNull(viewer.display).epoch
            val mouse = activity.getString(R.string.desktop_mouse)
            val keys = activity.getString(R.string.desktop_keyboard)
            waitFor("control dock") { find(mouse) != null && find(keys) != null }
            val bounds = Rect().also(checkNotNull(find(keys))::getBoundsInScreen)
            check(bounds.centerX() > content.width / 2 && bounds.centerY() > content.height / 2)
            // Check the dock during actual IME resizing and make sure dismissal disarms the shortcut.
            val windows = activity.getString(R.string.desktop_key_windows)
            val earliestSwitch = SystemClock.elapsedRealtime() + 6_500
            clock.addAndGet(30_000)
            checkZoomedToolbar(content)
            click(R.string.desktop_mouse)
            val grip = activity.getString(R.string.desktop_pointer)
            waitFor("mouse grip") { find(grip) != null }
            click(R.string.desktop_keyboard)
            waitFor("keyboard above IME") { find(keys)?.isChecked == true && find(windows) != null }
            click(R.string.desktop_key_windows)
            waitFor("armed modifier") { modifierArmed(windows) == true }
            SystemClock.sleep(900) // Allow Android's keyboard animation to finish before checking geometry.
            val dock = Rect().also(checkNotNull(find(keys))::getBoundsInScreen)
            val shortcut = Rect().also(checkNotNull(find(windows))::getBoundsInScreen)
            val picture = Rect()
            ui { check(checkNotNull(canvas(content)).getGlobalVisibleRect(picture)) { "IME hid the desktop" } }
            val stacked = dock.bottom <= shortcut.top && picture.bottom <= shortcut.top
            val inline = maxOf(dock.bottom, shortcut.bottom) <= picture.top && !Rect.intersects(dock, shortcut)
            check(!shortcut.isEmpty && !dock.isEmpty && (stacked || inline)) {
                "Unexpected keyboard layout with picture $picture, controls $dock and shortcut $shortcut"
            }
            click(R.string.desktop_keyboard)
            waitFor("hidden keyboard") { find(windows) == null && find(keys)?.isChecked == false }
            waitFor("restored mouse grip") { find(grip) != null && find(mouse)?.isChecked == true }
            // Switch with a mature decoder and a static target. The fixture sends only one new keyframe.
            SystemClock.sleep((earliestSwitch - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            lateinit var old: android.view.inputmethod.InputConnection
            ui { old = checkNotNull(canvas(content)).onCreateInputConnection(EditorInfo()) }
            click(R.string.desktop_switch_display, 1)
            click(R.string.desktop_display, 2, 384, 256)
            presented(1)
            ui {
                check(!old.commitText("blocked", 1) && !viewer.text(first, "blocked"))
                val view = checkNotNull(canvas(content))
                val bitmap = checkNotNull(view.getBitmap(8, 8))
                val pixel = bitmap.getPixel(4, 4)
                bitmap.recycle()
                check(Color.blue(pixel) > 165 && Color.red(pixel) < 75) { "Monitor 2 never showed its blue frame" }
            }
            if (find(mouse)?.isChecked == false) click(R.string.desktop_mouse)
            click(R.string.desktop_left)
            click(R.string.desktop_keyboard)
            waitFor("fresh keyboard") { modifierArmed(windows) == false }
            click(R.string.desktop_key_windows)
            click(R.string.desktop_key_tab)
            waitFor("consumed modifier") { modifierArmed(windows) == false }
            click(R.string.desktop_key_windows)
            waitFor("armed before keyboard attachment") { modifierArmed(windows) == true }
            ui { physicalKeyboard.value = true }
            waitFor("disabled keyboard with mouse still available") {
                find(keys)?.let { !it.isEnabled && !it.isChecked } == true && find(windows) == null &&
                    find(mouse)?.isEnabled == true
            }
            waitFor("physical keyboard focus with IME hidden") {
                var ready = false
                ui {
                    val view = checkNotNull(canvas(content))
                    ready = view.isFocused && ViewCompat.getRootWindowInsets(view)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == false
                }
                ready
            }
            // The fixture requires a plain Tab after Windows+Tab.
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            test.waitForIdleSync()
            check(find(keys)?.isEnabled == false && find(windows) == null)
            ui { physicalKeyboard.value = false }
            waitFor("restored keyboard toggle") { find(keys)?.isEnabled == true }
            // Some IMEs show themselves on the hardware Tab when Android's
            // "Show on-screen keyboard" setting is enabled.
            if (find(keys)?.isChecked == false) click(R.string.desktop_keyboard)
            waitFor("restored shortcuts without stale modifiers") { modifierArmed(windows) == false }
            click(R.string.desktop_keyboard)
            waitFor("dismissed shortcuts") { find(windows) == null }

            click(R.string.desktop_switch_display, 2)
            click(R.string.desktop_display, 3, 1280, 720)
            waitFor("unavailable monitor") { viewer.switchingTo == 2 && !viewer.picture }
            ui { check(!viewer.text(checkNotNull(viewer.display).epoch, "blocked")) }
            presented(1)
            check(viewer.error == R.string.desktop_switch_failed)
            click(R.string.desktop_switch_display, 2)
            click(R.string.desktop_display, 1, 320, 240)
            presented(0)
            check(viewer.error == null)
            // Record both exit paths without tearing down the fixture between them.
            test.waitForIdleSync()
            clock.addAndGet(29_999)
            click(R.string.desktop_exit)
            waitFor("viewer close") { exits.get() == 1 }
            check(completions.get() == 0) { "The previous display counted toward the new presentation" }
            clock.incrementAndGet()
            ui { (activity as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
            check(exits.get() == 2 && completions.get() == 1) { "Back after a visible session should count once" }
        } finally {
            ui { viewer.cancel(); content.disposeComposition() }
        }
    }
}
