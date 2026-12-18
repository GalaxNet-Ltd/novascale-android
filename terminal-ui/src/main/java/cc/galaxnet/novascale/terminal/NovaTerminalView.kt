// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ActionMode
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import cc.galaxnet.novascale.core.*
import kotlin.math.abs
import kotlin.math.floor

/** NovaScale's independently implemented Android surface for the immutable Ghostty snapshot contract. */
class NovaTerminalView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null,
    defStyleAttr: Int = 0) : View(context, attrs, defStyleAttr), ComponentCallbacks2 {
    private val fonts = TerminalFonts()
    private val renderer = TerminalRowRenderer(fonts)
    private val images = TerminalImageRenderer(this)
    private val pointer = TerminalTouch(this)
    private val overlay = Paint(Paint.ANTI_ALIAS_FLAG)
    private var frame: TerminalRenderSnapshot? = null
    private var findRequest: (() -> Unit)? = null
    private var finding = false
    private var onLink: ((TerminalLink) -> Unit)? = null
    private var hover: IntRange? = null
    private var matches: TerminalFindResult? = null
    private var typeface = Typeface.MONOSPACE
    internal var fontSizeSp = 8f
        private set
    internal val cellHeight get() = fonts.cellHeight
    internal val mouseTracking get() = !finding && TerminalMouse.enabled(frame?.mouseFlags ?: 0)
    /** Keep finger holds local on surfaces that require mouse reporting for other gestures. */
    var preferLocalTouchSelection = false
    private var cursorColor: Int? = null
    private var cursorShape: CursorShape? = null
    private var selectionColor = 0xff3465a4.toInt()
    private var selectionText = 0xffffffff.toInt()
    private var appearance: String? = null
    private var anchor: TerminalCellPosition? = null
    private var extent: TerminalCellPosition? = null
    private var dragAnchor = false
    private var actionMode: ActionMode? = null
    private var input: ((ByteArray) -> Unit)? = null
    private var clipboardPaste: ((ClipData) -> CharSequence?)? = null
    private var resize: ((Int, Int) -> Unit)? = null
    private var resizePixels: ((Int, Int, Int, Int) -> Unit)? = null
    private var localScroll: ((Int) -> Unit)? = null
    private var remoteScroll: ((ByteArray) -> Unit)? = null
    private var modifiersConsumed: (() -> Unit)? = null
    private var windowFocused: (() -> Unit)? = null
    private var sizeChanged: ((Float) -> Unit)? = null
    private var binding: Any? = Any()
    private var inputBinding: Any? = Any()
    private var lastGeometry: List<Int>? = null
    private var oneShot = TerminalKeyModifiers()
    private var accent = 0
    private var connection: TerminalInputConnection? = null
    // Android resolves clickable spans by ID against the next accessibility snapshot.
    private var accessibleLinks: CharSequence? = null
    private var accessibilityPending = false
    private val accessibilityUpdate = Runnable {
        accessibilityPending = false
        if (isShown && isAttachedToWindow) sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isSaveEnabled = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 29) importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        updateFont()
    }

    fun submitSnapshot(value: TerminalRenderSnapshot) {
        val previous = frame
        if (previous == value) return
        if (previous?.mouseFlags != value.mouseFlags) pointer.cancel(sendRelease = false)
        val rowsChanged = previous?.rows != value.rows
        if (previous == null || previous.columns != value.columns || previous.rowCount != value.rowCount ||
            rowsChanged && anchor != null && !keepSelection(previous, value)) clearSelection()
        if (rowsChanged) {
            hover = null
            accessibleLinks = null
        }
        frame = value
        images.submit(value.images)
        if (rowsChanged && !accessibilityPending &&
            context.getSystemService(AccessibilityManager::class.java).isEnabled) {
            accessibilityPending = true
            postDelayed(accessibilityUpdate, 100)
        }
        postInvalidateOnAnimation()
    }

    fun setTerminalCallbacks(onInput: ((ByteArray) -> Unit)?, onResize: ((Int, Int) -> Unit)?,
        resizeToken: Any? = null, onResizePixels: ((Int, Int, Int, Int) -> Unit)? = null,
        onScroll: ((Int) -> Unit)? = null, onModifiersConsumed: (() -> Unit)? = null,
        onRemoteScroll: ((ByteArray) -> Unit)? = null, inputToken: Any? = resizeToken,
        onClipboardPaste: ((ClipData) -> CharSequence?)? = null,
        onLink: ((TerminalLink) -> Unit)? = null) {
        this.onLink = onLink
        val inputChanged = inputBinding != inputToken || input == null && onInput != null
        if (inputChanged || onInput == null) {
            pointer.cancel()
            connection?.cancel(); connection = null
            accent = 0; clearSelection()
            inputBinding = inputToken
            clearRenderCaches()
        }
        if (binding != resizeToken) { lastGeometry = null; binding = resizeToken }
        if (resize == null && onResize != null || resizePixels == null && onResizePixels != null) lastGeometry = null
        input = onInput; resize = onResize; resizePixels = onResizePixels
        clipboardPaste = onClipboardPaste
        localScroll = onScroll; remoteScroll = onRemoteScroll; modifiersConsumed = onModifiersConsumed
        deliverGeometry()
        if (inputChanged) restartInputIfFocused()
    }
    fun setOneShotModifiers(control: Boolean, alt: Boolean, shift: Boolean = false) {
        val next = TerminalKeyModifiers(control, alt, shift)
        // A word already being composed belongs before the shortcut. Do not apply
        // newly armed Ctrl/Alt to its first character or let the IME repeat it.
        val resetEditor = next != oneShot && (control || alt) && connection?.commitBeforeShortcut() == true
        oneShot = next
        if (resetEditor) resetImeEditor()
    }
    /** Keep Find outside the row caches. It never becomes terminal or clipboard input. */
    fun setFindMode(active: Boolean, result: TerminalFindResult?, onFind: (() -> Unit)?) {
        findRequest = onFind
        if (finding == active && matches === result) return
        if (active != finding) {
            if (active) {
                pointer.cancel()
                connection?.cancel()
                connection = null
                clearSelection()
            }
            finding = active
            isFocusableInTouchMode = !active
            isFocusable = !active
        }
        matches = result
        postInvalidateOnAnimation()
    }
    fun setWindowFocusGainedListener(listener: (() -> Unit)?) { windowFocused = listener }
    fun setTextSizeChangedListener(listener: ((Float) -> Unit)?) { sizeChanged = listener }
    fun setTerminalTypeface(value: Typeface) { if (typeface != value) { typeface = value; updateFont() } }
    fun setCursorColor(argb: Int) { if (cursorColor != argb) { cursorColor = argb; postInvalidateOnAnimation() } }
    fun applyAppearance(token: String, typeface: Typeface, textSizeSp: Float, cursorArgb: Int,
        cursorShape: CursorShape?, selectionArgb: Int, selectedTextArgb: Int) {
        if (appearance == token) return
        appearance = token
        this.typeface = typeface; fontSizeSp = textSizeSp.coerceIn(8f, 32f)
        cursorColor = cursorArgb; this.cursorShape = cursorShape
        selectionColor = selectionArgb; selectionText = selectedTextArgb
        updateFont(); postInvalidateOnAnimation()
    }
    fun setTextSizeSp(value: Float) {
        if (!value.isFinite()) return
        val next = value.coerceIn(8f, 32f)
        if (abs(fontSizeSp - next) < .01f) return
        fontSizeSp = next; appearance = null
        updateFont(); sizeChanged?.invoke(next)
    }
    private fun updateFont() {
        if (fonts.configure(typeface, TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, resources.displayMetrics))) {
            renderer.clear(); clearSelection(); lastGeometry = null
            deliverGeometry(); postInvalidateOnAnimation()
        }
    }
    private fun deliverGeometry() {
        if (width <= 0 || height <= 0 || resize == null && resizePixels == null) return
        val dimensions = listOf((width / fonts.cellWidth).toInt().coerceIn(2, 500),
            (height / fonts.cellHeight).toInt().coerceIn(1, 300), fonts.cellWidth.toInt(), fonts.cellHeight.toInt())
        if (dimensions == lastGeometry) return
        lastGeometry = dimensions
        resize?.invoke(dimensions[0], dimensions[1])
        resizePixels?.invoke(dimensions[0], dimensions[1], dimensions[2], dimensions[3])
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) { pointer.cancel(); renderer.clear(); clearSelection(); deliverGeometry() }
    }

    var hardwareKeyboardConnected = resources.configuration.hasPhysicalKeyboard
        set(value) {
            if (field == value) return
            field = value
            restartInputIfFocused()
        }

    fun requestTerminalInput(showSoftwareKeyboard: Boolean = true) {
        if (finding) return
        requestFocus()
        if (hardwareKeyboardConnected) {
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
        } else if (showSoftwareKeyboard) {
            post {
                if (isAttachedToWindow && hasFocus() && !hardwareKeyboardConnected) {
                    context.getSystemService(InputMethodManager::class.java).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }
    fun releaseTerminalInput() {
        pointer.cancel(); connection?.cancel(); connection = null; accent = 0
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }
    private fun restartInputIfFocused() {
        if (input != null && isAttachedToWindow && hasFocus() && hasWindowFocus()) {
            context.getSystemService(InputMethodManager::class.java).restartInput(this)
        }
    }
    override fun onCheckIsTextEditor() = true
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Older IMEs can hold physical letters in a suggestion until after
        // Enter. Use the same literal text mode as the desktop viewer.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            if (hardwareKeyboardConnected) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        outAttrs.initialSelStart = 0; outAttrs.initialSelEnd = 0
        connection?.cancel()
        return TerminalInputConnection(this).also { connection = it }
    }
    internal val hasShortcutModifiers get() = oneShot.control || oneShot.alt
    internal fun resetImeEditor() {
        connection?.cancel(); connection = null
        restartInputIfFocused()
    }
    /** A pending IME word precedes the accessory key in the same ordered write.
     * Retire the old editor so a late commit cannot duplicate the word. */
    fun sendAccessoryInput(bytes: ByteArray) {
        if (finding || input == null || bytes.isEmpty()) return
        val pending = connection?.takeComposition()
        val payload = if (pending == null) bytes else {
            resetImeEditor()
            terminalTextInput(pending, TerminalKeyModifiers(), frame?.keyboardEnhancementFlags ?: 0) + bytes
        }
        clearSelection()
        send(payload)
        consumeModifiers()
    }

    internal fun inputText(text: String, consumeOneShot: Boolean = true) {
        if (text.isEmpty()) return
        send(terminalTextInput(text, oneShot, frame?.keyboardEnhancementFlags ?: 0))
        if (consumeOneShot) consumeModifiers()
    }
    internal fun inputKey(code: Int, event: KeyEvent): Boolean {
        if (finding) return true
        if (code == KeyEvent.KEYCODE_F && event.isCtrlPressed && event.isShiftPressed && !event.isAltPressed) {
            findRequest?.let { if (event.repeatCount == 0) it(); return true }
        }
        if (KeyEvent.isModifierKey(code)) return true
        if (event.isCtrlPressed && event.isShiftPressed && code == KeyEvent.KEYCODE_C && anchor != null) return editAction(android.R.id.copy)
        if (event.isCtrlPressed && event.isShiftPressed && code == KeyEvent.KEYCODE_V || event.isShiftPressed && code == KeyEvent.KEYCODE_INSERT) return pasteFromClipboard()
        val mods = TerminalKeyModifiers(oneShot.control || event.isCtrlPressed, oneShot.alt || event.isAltPressed,
            oneShot.shift || event.isShiftPressed)
        val flags = frame?.keyboardEnhancementFlags ?: 0
        val navigation = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> "A"; KeyEvent.KEYCODE_DPAD_DOWN -> "B"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "C"; KeyEvent.KEYCODE_DPAD_LEFT -> "D"
            KeyEvent.KEYCODE_MOVE_HOME -> "H"; KeyEvent.KEYCODE_MOVE_END -> "F"
            else -> null
        }
        val numbered = when (code) { KeyEvent.KEYCODE_INSERT -> 2; KeyEvent.KEYCODE_FORWARD_DEL -> 3
            KeyEvent.KEYCODE_PAGE_UP -> 5; KeyEvent.KEYCODE_PAGE_DOWN -> 6; else -> null }
        val text = when (code) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "\r"
            KeyEvent.KEYCODE_DEL -> "\u007f"; KeyEvent.KEYCODE_ESCAPE -> "\u001b"; KeyEvent.KEYCODE_TAB -> "\t"
            else -> null
        }
        val bytes = when {
            navigation != null -> terminalNavigationInput(navigation, mods, flags)
            numbered != null -> terminalNumberedInput(numbered, mods)
            code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> terminalFunctionInput(code - KeyEvent.KEYCODE_F1 + 1, mods)
            text != null -> terminalTextInput(text, mods, flags)
            else -> {
                val char = event.getUnicodeChar(event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
                if (char == 0) return false
                if (char and KeyCharacterMap.COMBINING_ACCENT != 0) {
                    accent = char and KeyCharacterMap.COMBINING_ACCENT_MASK
                    return true
                }
                val value = if (accent == 0) String(Character.toChars(char)) else {
                    val previous = accent; accent = 0
                    val combined = KeyEvent.getDeadChar(previous, char)
                    if (combined != 0) String(Character.toChars(combined)) else String(Character.toChars(previous)) + String(Character.toChars(char))
                }
                terminalTextInput(value, mods, flags)
            }
        }
        clearSelection(); send(bytes); consumeModifiers(); return true
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = inputKey(keyCode, event) || super.onKeyDown(keyCode, event)
    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean =
        if (event.isCtrlPressed || event.isAltPressed) inputKey(keyCode, event) || super.onKeyShortcut(keyCode, event)
        else super.onKeyShortcut(keyCode, event)
    private fun consumeModifiers() { oneShot = TerminalKeyModifiers(); modifiersConsumed?.invoke() }
    private fun send(bytes: ByteArray) { if (!finding && bytes.isNotEmpty()) input?.invoke(bytes) }

    fun pasteFromClipboard(handler: ((ClipData) -> CharSequence?)? = clipboardPaste): Boolean {
        if (finding) return false
        if (!hasFocus()) requestTerminalInput(false)
        val clip = try { context.getSystemService(ClipboardManager::class.java).primaryClip }
            catch (_: SecurityException) { null } ?: return false
        if (clip.itemCount == 0) return false
        // A rich-content consumer can handle a clip without emitting terminal input.
        // Never fall back to sending the URI of a consumed image as text.
        val text = if (handler == null) clip.getItemAt(0).coerceToText(context)?.toString() ?: return false
            else handler(clip)?.toString() ?: return true
        return pasteText(text) { send(it); true }
    }

    /** Paste supplied text through the displayed terminal's current paste mode without reading the clipboard. */
    fun pasteText(text: String, submit: (ByteArray) -> Boolean): Boolean {
        val normalized = text.replace("\r\n", "\n").replace('\n', '\r')
        val value = if (frame?.bracketedPasteEnabled == true) "\u001b[200~$normalized\u001b[201~" else normalized
        if (!submit(value.toByteArray())) return false
        clearSelection(); consumeModifiers(); return true
    }
    fun copyRemoteText(text: String) {
        if (hasFocus()) context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Terminal", text))
    }
    internal fun editAction(id: Int): Boolean = when (id) {
        android.R.id.paste -> pasteFromClipboard()
        android.R.id.copy -> {
            val bounds = selectionBounds()
            if (bounds != null) {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Terminal", frame?.selectedText(bounds.first, bounds.second).orEmpty()))
                clearSelection(); true
            } else false
        }
        android.R.id.selectAll -> {
            frame?.let { anchor = TerminalCellPosition(0, 0); extent = TerminalCellPosition(it.rowCount - 1, it.columns - 1); showSelection() }
            true
        }
        else -> false
    }

    internal fun linkAt(x: Float, y: Float): LinkHit? {
        val snapshot = frame ?: return null
        if (onLink == null || finding || anchor != null || x < 0 || y < 0 ||
            x >= snapshot.columns * fonts.cellWidth || y >= snapshot.rowCount * fonts.cellHeight) return null
        val point = cell(x, y) ?: return null
        val row = snapshot.rows.getOrNull(point.row) ?: return null
        val span = row.links.firstOrNull { point.column in it.start until it.end } ?: return null
        return LinkHit(point.row, span, x, y)
    }

    internal fun showLink(hit: LinkHit, direct: Boolean, button: Int, meta: Int) {
        val binding = inputBinding
        fun current() = isAttachedToWindow && isShown && binding == inputBinding &&
            linkAt(hit.x, hit.y)?.span === hit.span
        if (!current()) return
        val uri = hit.span.destination() ?: return
        val sendClick: (() -> Unit)? = if (!mouseTracking) null else ({
            if (current() && mouseTracking) {
                mouse(button, hit.x, hit.y, meta)
                mouse(button, hit.x, hit.y, meta, release = true)
            }
        })
        onLink?.invoke(TerminalLink(uri, direct, sendClick))
    }

    internal fun hoverLink(hit: LinkHit?) {
        val range = hit?.let { frame?.linkRange(it.row, it.span) }
        if (hover != range) { hover = range; postInvalidateOnAnimation() }
    }

    override fun performClick(): Boolean { super.performClick(); return true }
    override fun onTouchEvent(event: MotionEvent): Boolean = pointer.touch(event)
    override fun onGenericMotionEvent(event: MotionEvent): Boolean = pointer.generic(event) || super.onGenericMotionEvent(event)
    internal fun mouse(button: Int, x: Float, y: Float, meta: Int, release: Boolean = false, motion: Boolean = false) {
        val cell = cell(x, y) ?: return
        TerminalMouse.encode(frame?.mouseFlags ?: 0, button, cell.column + 1, cell.row + 1, release, motion,
            meta and KeyEvent.META_SHIFT_ON != 0, meta and KeyEvent.META_ALT_ON != 0, meta and KeyEvent.META_CTRL_ON != 0,
            (x + 1).toInt().coerceAtLeast(1), (y + 1).toInt().coerceAtLeast(1))?.let(::send)
    }
    internal fun scrollRows(count: Int, x: Float, y: Float, meta: Int) {
        if (count == 0) return
        clearSelection()
        val cell = cell(x, y) ?: return
        if (finding) {
            localScroll?.invoke(count)
            return
        }
        val remote = remoteScroll
        if (remote != null || mouseTracking) {
            val bytes = TerminalMouse.encode(if (remote != null) 4 or 16 else frame?.mouseFlags ?: 0,
                if (count < 0) 64 else 65, cell.column + 1, cell.row + 1,
                shift = meta and KeyEvent.META_SHIFT_ON != 0, alt = meta and KeyEvent.META_ALT_ON != 0,
                control = meta and KeyEvent.META_CTRL_ON != 0) ?: return
            val batch = java.io.ByteArrayOutputStream(bytes.size * abs(count).coerceAtMost(32))
            repeat(abs(count).coerceAtMost(32)) { batch.write(bytes) }
            if (remote != null) remote(batch.toByteArray()) else send(batch.toByteArray())
        } else localScroll?.invoke(count)
    }

    private fun cell(x: Float, y: Float): TerminalCellPosition? = frame?.let {
        TerminalCellPosition(floor(y / fonts.cellHeight).toInt().coerceIn(0, it.rowCount - 1),
            floor(x / fonts.cellWidth).toInt().coerceIn(0, it.columns - 1))
    }
    internal fun selectWord(x: Float, y: Float): Pair<TerminalCellPosition, TerminalCellPosition>? {
        val snapshot = frame ?: return null
        val point = cell(x, y) ?: return null
        var start = point.column
        while (start > 0 && snapshot.cellTextAt(TerminalCellPosition(point.row, start)).isEmpty()) start--
        var end = start
        fun word(column: Int) = snapshot.cellTextAt(TerminalCellPosition(point.row, column)).any { it.isLetterOrDigit() || it == '_' }
        if (word(start)) {
            while (start > 0 && word(start - 1)) start--
            while (end + 1 < snapshot.columns && word(end + 1)) end++
        }
        while (end + 1 < snapshot.columns && snapshot.cellTextAt(TerminalCellPosition(point.row, end + 1)).isEmpty()) end++
        anchor = TerminalCellPosition(point.row, start); extent = TerminalCellPosition(point.row, end)
        requestFocus(); showSelection()
        return selectionBounds()
    }
    // A live status line or spinner can repaint while the user is copying another row.
    private fun keepSelection(previous: TerminalRenderSnapshot, next: TerminalRenderSnapshot): Boolean {
        if (!preferLocalTouchSelection) return false
        val (start, end) = selectionBounds() ?: return false
        for (index in start.row..end.row) {
            val old = previous.rows.getOrNull(index) ?: return false
            val new = next.rows.getOrNull(index) ?: return false
            if (old.rowIndex != index || new.rowIndex != index) return false
            if (old !== new && (old.cellText == null || old.cellText != new.cellText)) return false
        }
        return true
    }
    internal fun extendWordSelection(word: Pair<TerminalCellPosition, TerminalCellPosition>, x: Float, y: Float) {
        if (anchor == null) return
        val point = cell(x, y) ?: return
        anchor = minOf(word.first, point)
        extent = maxOf(word.second, point)
        actionMode?.invalidateContentRect()
        postInvalidateOnAnimation()
    }
    private fun selectionBounds(): Pair<TerminalCellPosition, TerminalCellPosition>? {
        val a = anchor ?: return null; val b = extent ?: return null
        return minOf(a, b) to maxOf(a, b)
    }
    internal fun startSelectionDrag(x: Float, y: Float): Boolean {
        val bounds = selectionBounds() ?: return false
        val radius = 28f * resources.displayMetrics.density
        fun distance(position: TerminalCellPosition, end: Boolean): Float =
            abs(x - (position.column + if (end) 1 else 0) * fonts.cellWidth) +
                abs(y - (position.row + 1) * fonts.cellHeight)
        val first = distance(bounds.first, false); val last = distance(bounds.second, true)
        if (minOf(first, last) > radius * 2) { clearSelection(); return false }
        anchor = bounds.first; extent = bounds.second; dragAnchor = first <= last
        return true
    }
    internal fun moveSelection(x: Float, y: Float) {
        val point = cell(x, y) ?: return
        if (dragAnchor) anchor = point else extent = point
        actionMode?.invalidateContentRect(); postInvalidateOnAnimation()
    }
    internal fun endSelectionDrag() { actionMode?.invalidateContentRect() }
    private fun showSelection() {
        if (actionMode == null) actionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy)
                menu.add(0, android.R.id.paste, 1, android.R.string.paste)
                menu.add(0, android.R.id.selectAll, 2, android.R.string.selectAll)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = editAction(item.itemId)
            override fun onDestroyActionMode(mode: ActionMode) {
                if (actionMode === mode) { actionMode = null; anchor = null; extent = null; postInvalidateOnAnimation() }
            }
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val bounds = selectionBounds() ?: return outRect.set(0, 0, width, height)
                outRect.set((bounds.first.column * fonts.cellWidth).toInt(), (bounds.first.row * fonts.cellHeight).toInt(),
                    ((bounds.second.column + 1) * fonts.cellWidth).toInt(), ((bounds.second.row + 1) * fonts.cellHeight).toInt())
            }
        }, ActionMode.TYPE_FLOATING)
        postInvalidateOnAnimation()
    }
    private fun clearSelection() {
        if (anchor == null && actionMode == null) return
        anchor = null; extent = null
        val previous = actionMode; actionMode = null; previous?.finish()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val snapshot = frame ?: return
        // Compose AndroidView can draw with the parent's clip. drawColor ignores
        // translation, so an unbounded fill would erase the SSH/Herdr header.
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            drawTerminal(canvas, snapshot)
        } finally { canvas.restoreToCount(saved) }
    }
    private fun drawFindMatches(canvas: Canvas, snapshot: TerminalRenderSnapshot) {
        val highlights = matches?.takeIf { it.frameRevision == snapshot.frameRevision } ?: return
        for (span in highlights.spans) {
            if (span.row >= snapshot.rowCount || span.end > snapshot.columns) continue
            val left = span.start * fonts.cellWidth
            val right = span.end * fonts.cellWidth
            val top = span.row * fonts.cellHeight
            val bottom = top + fonts.cellHeight
            if (span.selected) {
                // Redraw the selected text for contrast even over custom ANSI backgrounds.
                overlay.color = 0xffffd166.toInt()
                canvas.drawRect(left, top, right, bottom, overlay)
                val save = canvas.save()
                canvas.clipRect(left, top, right, bottom)
                renderer.text(canvas, snapshot, 0xff211807.toInt(), span.row)
                canvas.restoreToCount(save)
            } else {
                overlay.color = 0x60ffb733
                canvas.drawRect(left, top, right, bottom, overlay)
                overlay.color = 0xffeea011.toInt()
                canvas.drawRect(left, bottom - resources.displayMetrics.density, right, bottom, overlay)
            }
        }
    }
    private fun drawTerminal(canvas: Canvas, snapshot: TerminalRenderSnapshot) {
        images.submit(snapshot.images)
        canvas.drawColor(snapshot.defaultBackgroundArgb)
        images.draw(canvas, snapshot.images, fonts.cellWidth, fonts.cellHeight, Int.MIN_VALUE, -1073741825)
        renderer.backgrounds(canvas, snapshot)
        images.draw(canvas, snapshot.images, fonts.cellWidth, fonts.cellHeight, -1073741824, -1)
        renderer.text(canvas, snapshot)
        images.draw(canvas, snapshot.images, fonts.cellWidth, fonts.cellHeight, 0, Int.MAX_VALUE)
        if (finding) drawFindMatches(canvas, snapshot)
        if (!finding && anchor == null) hover?.let { range ->
            overlay.color = snapshot.defaultForegroundArgb
            for (row in range.first / snapshot.columns..range.last / snapshot.columns) {
                val left = (range.first - row * snapshot.columns).coerceAtLeast(0)
                val right = (range.last + 1 - row * snapshot.columns).coerceAtMost(snapshot.columns)
                val bottom = (row + 1) * fonts.cellHeight
                canvas.drawRect(left * fonts.cellWidth, bottom - resources.displayMetrics.density,
                    right * fonts.cellWidth, bottom, overlay)
            }
        }
        selectionBounds()?.let { (start, end) ->
            for (row in start.row..end.row) {
                val left = (if (row == start.row) start.column else 0) * fonts.cellWidth
                val right = (if (row == end.row) end.column + 1 else snapshot.columns) * fonts.cellWidth
                val top = row * fonts.cellHeight
                overlay.color = selectionColor
                canvas.drawRect(left, top, right, top + fonts.cellHeight, overlay)
                val saved = canvas.save()
                canvas.clipRect(left, top, right, top + fonts.cellHeight)
                renderer.text(canvas, snapshot, selectionText, row)
                canvas.restoreToCount(saved)
            }
            overlay.color = selectionColor
            val radius = 6f * resources.displayMetrics.density
            canvas.drawCircle(start.column * fonts.cellWidth, ((start.row + 1) * fonts.cellHeight + radius).coerceAtMost(height - radius), radius, overlay)
            canvas.drawCircle((end.column + 1) * fonts.cellWidth, ((end.row + 1) * fonts.cellHeight + radius).coerceAtMost(height - radius), radius, overlay)
        }
        snapshot.cursor?.takeIf { !finding && it.visible && anchor == null }?.let { cursor ->
            val left = cursor.column * fonts.cellWidth; val top = cursor.row * fonts.cellHeight
            val shape = cursorShape ?: cursor.shape
            overlay.color = snapshot.cursorColorArgb ?: cursorColor ?: snapshot.defaultForegroundArgb
            val edge = (resources.displayMetrics.density).coerceAtLeast(1f)
            canvas.drawRect(left, if (shape == CursorShape.UNDERLINE) top + fonts.cellHeight - edge else top,
                left + if (shape == CursorShape.BEAM) edge else fonts.cellWidth, top + fonts.cellHeight, overlay)
            if (shape == CursorShape.BLOCK) {
                val saved = canvas.save(); canvas.clipRect(left, top, left + fonts.cellWidth, top + fonts.cellHeight)
                renderer.text(canvas, snapshot, snapshot.defaultBackgroundArgb, cursor.row); canvas.restoreToCount(saved)
            }
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.EditText"
        info.isEditable = true; info.isScrollable = true
        val snapshot = frame
        info.text = if (snapshot != null && onLink != null && !finding && snapshot.rows.any { it.links.isNotEmpty() }) {
            accessibleLinks ?: linkText(snapshot).also { accessibleLinks = it }
        } else snapshot?.accessibleText().orEmpty()
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
    }

    private fun linkText(snapshot: TerminalRenderSnapshot): CharSequence {
        val text = android.text.SpannableString(snapshot.accessibleText())
        var count = 0
        var offset = 0
        for (row in snapshot.rows) {
            val cells = row.cellText
            if (cells != null) for (link in row.links) {
                // Bound the accessibility parcel even on a grid of single-cell links.
                if (++count > 256) return text
                val start = offset + cells.textOffset(link.start)
                val end = offset + cells.textOffset(link.end)
                if (start >= end || end > text.length) continue
                val index = row.rowIndex
                text.setSpan(object : android.text.style.ClickableSpan() {
                    override fun onClick(widget: View) {
                        val hit = LinkHit(index, link, (link.start + .5f) * fonts.cellWidth,
                            (index + .5f) * fonts.cellHeight)
                        showLink(hit, false, 0, 0)
                    }
                }, start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            offset += row.runs.sumOf { it.text.length } + 1
        }
        return text
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_COPY -> editAction(android.R.id.copy)
        AccessibilityNodeInfo.ACTION_PASTE -> pasteFromClipboard()
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
            scrollRows((if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) -1 else 1) * (frame?.rowCount ?: 1), width / 2f, height / 2f, 0); true
        }
        AccessibilityNodeInfo.ACTION_SET_SELECTION -> {
            fun position(offset: Int): TerminalCellPosition? {
                val snapshot = frame ?: return null
                var remaining = offset.coerceAtLeast(0)
                for (row in 0 until snapshot.rowCount) {
                    for (column in 0 until snapshot.columns) {
                        val count = snapshot.cellTextAt(TerminalCellPosition(row, column)).length
                        if (count > remaining) return TerminalCellPosition(row, column)
                        remaining -= count
                    }
                    if (remaining == 0) return TerminalCellPosition(row, snapshot.columns - 1)
                    remaining--
                }
                return TerminalCellPosition(snapshot.rowCount - 1, snapshot.columns - 1)
            }
            val start = arguments?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1) ?: -1
            val end = arguments?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, -1) ?: -1
            if (start < 0 || end <= start) clearSelection() else {
                anchor = position(start); extent = position(end - 1); showSelection()
            }
            true
        }
        else -> super.performAccessibilityAction(action, arguments)
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) {
            restartInputIfFocused()
            windowFocused?.invoke()
        } else { pointer.cancel(); connection?.cancel(); connection = null; accent = 0 }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.applicationContext.registerComponentCallbacks(this)
        images.submit(frame?.images.orEmpty())
    }
    override fun onDetachedFromWindow() {
        pointer.cancel(); connection?.cancel(); connection = null; clearSelection()
        context.applicationContext.unregisterComponentCallbacks(this)
        removeCallbacks(accessibilityUpdate); accessibilityPending = false
        clearRenderCaches()
        super.onDetachedFromWindow()
    }
    fun clearRenderCaches() { accessibleLinks = null; renderer.clear(); fonts.clearMeasurements(); images.clear(); postInvalidateOnAnimation() }
    /** Allows a controlled cache on/off comparison without replacing the renderer or native core. */
    fun setRenderCachingEnabled(enabled: Boolean) { renderer.cacheEnabled = enabled; postInvalidateOnAnimation() }
    fun renderingStats(): TerminalRenderStats = renderer.stats()
    override fun onLowMemory() = clearRenderCaches()
    override fun onTrimMemory(level: Int) { if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) clearRenderCaches() }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); updateFont() }
}
