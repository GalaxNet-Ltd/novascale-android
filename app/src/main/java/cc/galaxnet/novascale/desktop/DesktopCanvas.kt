// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.text.InputType
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.nativecore.DesktopEvent
import kotlin.math.hypot
import kotlin.math.sign

// Created by AndroidView with its session owner. XML inflation cannot provide that dependency.
@SuppressLint("ViewConstructor")
internal class DesktopCanvas(context: Context, val controller: DesktopController) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private val viewport = DesktopViewport()
    private var mouseTarget = Offset(.7f, .65f)
    var mouseTip by mutableStateOf(Offset.Zero)
        private set
    private var state: DesktopEvent.State? = null
    private var surface: Surface? = null
    private var geometry: Triple<Int, Int, Int>? = null
    private val epoch get() = state?.epoch ?: 0L
    private var presentation = 0L
    private var touchEpoch = 0L
    private var button = 0
    private var multi = false
    private var midX = 0f
    private var midY = 0f
    private var span = 0f
    private var wheel = 0f
    var onMouse: () -> Unit = {}
    var modifiers = 0
    var clearModifiers: () -> Unit = {}
    private val ime get() = context.getSystemService(InputMethodManager::class.java)

    init {
        isOpaque = false
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = context.getString(R.string.desktop_camera)
        surfaceTextureListener = this
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }

    fun update(value: DesktopEvent.State?) {
        if (state?.epoch == value?.epoch && presentation == controller.presentationId) return
        presentation = controller.presentationId
        state = value
        button = 0
        touchEpoch = 0
        value?.displays?.getOrNull(value.display)?.let { display ->
            val dimensions = Triple(display.index, display.width, display.height)
            if (geometry?.first != display.index) mouseTarget = Offset(.7f, .65f)
            if (dimensions != geometry) { geometry = dimensions; fit() }
        }
        ime.restartInput(this)
        if (value?.controllable != true) ime.hideSoftInputFromWindow(windowToken, 0)
        else requestFocus()
    }

    fun fit() {
        val display = state?.let { it.displays.getOrNull(it.display) } ?: return
        viewport.fit(width, height, display.width, display.height)
        transform()
    }
    private fun transform() {
        if (width <= 0 || height <= 0) return
        setTransform(Matrix().apply {
            setScale(viewport.width / width, viewport.height / height)
            postTranslate(viewport.left, viewport.top)
        })
        // Keep the same point on the desktop while panning, zooming or resizing
        // for the IME. If it left the visible picture, use the nearest edge.
        placeMouse(Offset(viewport.left + mouseTarget.x * viewport.width,
            viewport.top + mouseTarget.y * viewport.height))
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(texture)
        controller.setSurface(surface)
        fit()
        requestFocus()
    }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = fit()
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        val current = surface ?: return
        if (controller.picture || surfaceTexture !== texture || android.os.Build.VERSION.SDK_INT >= 34) return
        controller.textureUpdated(current, texture.timestamp)
        // On older renderers this callback can run before RenderThread latches
        // the new image. A static desktop won't produce another callback.
        if (!controller.picture) postOnAnimation {
            if (surface === current && surfaceTexture === texture && !controller.picture) {
                controller.textureUpdated(current, texture.timestamp)
            }
        }
    }
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        dispose()
        return true
    }
    fun dispose() {
        surface?.let {
            controller.detachSurface(it)
            it.release()
        }
        surface = null
    }

    private fun pointer(x: Float, y: Float, action: String, button: Int = 1, dx: Int = 0, dy: Int = 0): Boolean {
        val point = viewport.map(x, y, action == "up" || this.button != 0) ?: return false
        val sent = controller.pointer(epoch, point.first, point.second, action, button, dx, dy)
        if (sent && action != "wheel") {
            mouseTarget = Offset(point.first, point.second)
            mouseTip = viewport.clampMouse(Offset(x, y), IntSize(width, height))
        }
        return sent
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { wheel = 0f; return true }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (multi || epoch != touchEpoch) return false
            performClick()
            return pointer(e.x, e.y, "click")
        }
        override fun onLongPress(e: MotionEvent) {
            if (!multi && epoch == touchEpoch) pointer(e.x, e.y, "click", 2)
        }
        override fun onScroll(start: MotionEvent?, end: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (multi || start == null || touchEpoch != epoch) return false
            wheel -= distanceY / (resources.displayMetrics.density * 30f)
            val steps = wheel.toInt().coerceIn(-8, 8)
            if (steps != 0) {
                wheel -= steps
                pointer(start.x, start.y, "wheel", dy = steps)
            }
            return true
        }
    })

    override fun performClick(): Boolean { super.performClick(); return true }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return mouse(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            requestFocus()
            multi = false
            touchEpoch = epoch
        }
        if (event.pointerCount >= 2) {
            val x = (event.getX(0) + event.getX(1)) / 2
            val y = (event.getY(0) + event.getY(1)) / 2
            val distance = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
            if (multi && span > 0 && event.actionMasked == MotionEvent.ACTION_MOVE && touchEpoch == epoch) {
                viewport.zoom(distance / span, midX, midY, x - midX, y - midY)
                transform()
            }
            multi = true
            midX = x
            midY = y
            span = distance
        }
        gestures.onTouchEvent(event)
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean =
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) mouse(event) else super.onGenericMotionEvent(event)
    override fun onHoverEvent(event: MotionEvent): Boolean =
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) mouse(event) else super.onHoverEvent(event)

    private fun mouse(event: MotionEvent): Boolean {
        onMouse()
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> pointer(x, y, "move")
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_BUTTON_PRESS -> if (button == 0) {
                requestFocus()
                val b = when {
                    event.buttonState and MotionEvent.BUTTON_SECONDARY != 0 -> 2
                    event.buttonState and MotionEvent.BUTTON_TERTIARY != 0 -> 4
                    else -> 1
                }
                if (pointer(x, y, "down", b)) button = b
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE -> if (button != 0) {
                pointer(x, y, "up", button)
                button = 0
            }
            MotionEvent.ACTION_SCROLL -> pointer(x, y, "wheel",
                dx = event.getAxisValue(MotionEvent.AXIS_HSCROLL).sign.toInt(),
                dy = event.getAxisValue(MotionEvent.AXIS_VSCROLL).sign.toInt())
            else -> return false
        }
        return true
    }

    private fun placeMouse(position: Offset) {
        val tip = viewport.clampMouse(position, IntSize(width, height))
        val point = viewport.map(tip.x, tip.y, clamp = true) ?: return
        mouseTip = tip
        mouseTarget = Offset(point.first, point.second)
    }

    fun aim(target: Long, action: String, delta: Offset = Offset.Zero, button: Int = 1, dy: Int = 0): Boolean {
        if (target != epoch || presentation != controller.presentationId || surface?.isValid != true ||
            width <= 0 || height <= 0 || !controller.control) return false
        if (action == "move") placeMouse(mouseTip + delta)
        return controller.pointer(target, mouseTarget.x, mouseTarget.y, action, button, dy = dy)
    }

    fun showKeyboard(show: Boolean) {
        requestFocus()
        if (show) ime.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        else {
            takeModifiers()
            ime.hideSoftInputFromWindow(windowToken, 0)
        }
    }

    // Several IME events can arrive before Compose applies the next view update.
    private fun takeModifiers(): Int {
        val armed = modifiers
        if (armed != 0) {
            modifiers = 0
            clearModifiers()
        }
        return armed
    }

    fun sendKey(value: String, extra: Int = 0) {
        val flags = takeModifiers() or extra
        controller.key(epoch, value, if (value == "Meta") 0 else flags)
    }

    private fun commit(text: String, target: Long) {
        if (target != epoch || text.isEmpty()) return
        desktopImeCommit(text, takeModifiers(),
            key = { key, flags -> controller.key(target, key, flags) },
            input = { controller.text(target, it) },
        )
    }

    override fun onCheckIsTextEditor(): Boolean = true
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        val target = epoch
        val picture = presentation
        fun current() = surface?.isValid == true && target == epoch && picture == controller.presentationId &&
            picture == presentation && controller.control
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            private var pending = ""
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!current()) return false
                pending = text?.toString().orEmpty()
                return true
            }
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                pending = ""
                if (!current()) return false
                commit(text?.toString().orEmpty(), target)
                return true
            }
            override fun finishComposingText(): Boolean {
                val value = pending
                pending = ""
                if (!current()) return false
                commit(value, target)
                return true
            }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (!current()) return false
                repeat(beforeLength.coerceIn(0, 64)) { sendKey("Backspace") }
                repeat(afterLength.coerceIn(0, 64)) { sendKey("Delete") }
                return true
            }
            override fun sendKeyEvent(event: KeyEvent): Boolean = current() &&
                (event.action != KeyEvent.ACTION_DOWN || onKeyDown(event.keyCode, event))
            override fun performEditorAction(actionCode: Int): Boolean {
                if (!current()) return false
                sendKey("Enter")
                return true
            }
            override fun closeConnection() { pending = ""; super.closeConnection() }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!controller.control || keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        val flags = (if (event.isCtrlPressed) 1 else 0) or (if (event.isAltPressed) 2 else 0) or
            (if (event.isShiftPressed) 4 else 0) or (if (event.isMetaPressed) 8 else 0)
        val key = when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "Enter"
            KeyEvent.KEYCODE_TAB -> "Tab"
            KeyEvent.KEYCODE_ESCAPE -> "Escape"
            KeyEvent.KEYCODE_DEL -> "Backspace"
            KeyEvent.KEYCODE_FORWARD_DEL -> "Delete"
            KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
            KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
            KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
            KeyEvent.KEYCODE_MOVE_HOME -> "Home"
            KeyEvent.KEYCODE_MOVE_END -> "End"
            KeyEvent.KEYCODE_PAGE_UP -> "PageUp"
            KeyEvent.KEYCODE_PAGE_DOWN -> "PageDown"
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "F${keyCode - KeyEvent.KEYCODE_F1 + 1}"
            else -> null
        }
        if (key != null) sendKey(key, flags)
        else if (flags and 11 != 0 && event.getUnicodeChar(0) in 32..126) {
            sendKey(event.getUnicodeChar(0).toChar().toString(), flags)
        } else if (event.unicodeChar >= 32 && Character.isValidCodePoint(event.unicodeChar)) {
            commit(String(Character.toChars(event.unicodeChar)), epoch)
        } else return super.onKeyDown(keyCode, event)
        return true
    }
}
