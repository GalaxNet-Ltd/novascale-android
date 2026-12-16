// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.NovaTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Clamp to the visible part of the picture, including at a zoomed/panned edge. */
internal fun DesktopViewport.clampMouse(tip: Offset, view: IntSize) = Offset(
    tip.x.coerceIn(left, left + width).coerceIn(0f, view.width.toFloat()),
    tip.y.coerceIn(top, top + height).coerceIn(0f, view.height.toFloat()),
)

/** Reserve the full touch area when avoiding the dock and pointer, including the outer button padding. */
internal fun mouseControlBounds(view: IntSize, dock: IntSize, tip: Offset, unit: Float): Rect? {
    val gap = unit / 6
    val width = view.width.toFloat()
    val height = view.height.toFloat()
    val beside = width - dock.width - gap
    val above = height - dock.height - gap
    val hasDock = dock.width > 0 && dock.height > 0
    val maxHeight = if (hasDock && beside < 3 * unit) above else height
    // A short landscape viewport with an IME can fit one row of four touch targets.
    val compact = maxHeight < 2 * unit
    val w = unit * if (compact) 4 else 3
    val fullHeight = 2.75f * unit // 132 dp, with two rows of at least 48 dp each.
    val idealHeight = when {
        compact -> 1.2f * unit
        width < 2 * (w + gap) -> (maxHeight / 2 - gap).coerceIn(2 * unit, fullHeight)
        else -> fullHeight
    }
    val h = minOf(maxHeight, idealHeight)
    if (w > width || h < unit) return null

    fun place(at: Float, extent: Float, limit: Float): Float = when {
        at + gap + extent <= limit -> at + gap
        at >= extent + gap -> minOf(at - extent - gap, limit - extent)
        at < limit / 2 -> limit - extent
        else -> 0f
    }
    val x = place(tip.x, w, width)
    val y = place(tip.y, h, height)
    val body = Rect(x, y, x + w, y + h)
    if (!hasDock || body.right <= beside || body.bottom <= above) return body
    val up = if (above >= h) body.translate(0f, place(tip.y, h, above) - y) else null
    val left = if (beside >= w) body.translate(place(tip.x, w, beside) - x, 0f) else null
    return up?.takeUnless { it.contains(tip) } ?: left ?: up
}

/** Inset the painted shoulders by 16 dp on each side of the three 48 dp targets. */
internal fun mouseBodyBounds(controls: Rect, compact: Boolean): Rect {
    if (compact) return controls
    val inset = controls.width / 9f
    return Rect(controls.left + inset, controls.top, controls.right - inset, controls.bottom)
}

private fun Path.mouseOutline(bounds: Rect) {
    val left = bounds.left
    val right = bounds.right
    val w = bounds.width
    val h = bounds.height
    moveTo(left, h * .34f)
    cubicTo(left, -h * .11f, right, -h * .11f, right, h * .34f)
    lineTo(right, h * .54f)
    cubicTo(right, h * .84f, right - w * .20f, h, bounds.center.x, h)
    cubicTo(left + w * .20f, h, left, h * .84f, left, h * .54f)
    close()
}

private val mouseShape = GenericShape { size, _ -> mouseOutline(mouseBodyBounds(size.toRect(), compact = false)) }
private val mouseTouchShape = GenericShape { size, _ -> mouseOutline(size.toRect()) }

@Composable
internal fun FloatingMouse(canvas: DesktopCanvas, epoch: Long, dock: IntSize = IntSize.Zero) {
    // Left and right buttons, the tip and the dock use physical coordinates even in RTL.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val view = IntSize(constraints.maxWidth, constraints.maxHeight)
            val unit = with(density) { 48.dp.toPx() }
            val tip = canvas.mouseTip
            val controls = mouseControlBounds(view, dock, tip, unit) ?: return@BoxWithConstraints
            val compact = controls.width > 3.5f * unit
            val body = mouseBodyBounds(controls, compact)
            val colors = NovaTheme.colors
            val shape = if (compact) RoundedCornerShape(24.dp) else mouseShape
            var direction by remember(epoch) { mutableIntStateOf(0) }
            val shell = Modifier.absoluteOffset { IntOffset(controls.left.roundToInt(), controls.top.roundToInt()) }
                .size(with(density) { controls.width.toDp() }, with(density) { controls.height.toDp() })
                .shadow(8.dp, shape, clip = compact)
                .border(1.dp, colors.textSecondary.copy(alpha = .8f), shape)
                // Clip the artwork separately so the left and right buttons keep their full hit areas.
                .then(if (compact) Modifier else Modifier.clip(mouseTouchShape).drawWithCache {
                    val outline = Path().apply { mouseOutline(mouseBodyBounds(size.toRect(), compact = false)) }
                    onDrawWithContent { clipPath(outline) { this@onDrawWithContent.drawContent() } }
                })
                .background(colors.backgroundPrimary.copy(alpha = .96f))
            val buttons = @Composable { modifier: Modifier ->
                Row(modifier.background(Brush.verticalGradient(listOf(colors.backgroundSecondary,
                    colors.borderSubtle.copy(alpha = .40f)))).drawBehind {
                    drawLine(colors.textSecondary.copy(alpha = .6f), Offset(size.width / 2, 0f),
                        Offset(size.width / 2, size.height), 1.dp.toPx())
                }) {
                    val key = Modifier.weight(1f).fillMaxHeight()
                    MouseButton(key, stringResource(R.string.desktop_left)) {
                        canvas.aim(epoch, "click", button = 1)
                    }
                    DesktopWheel(key, epoch, { direction = it }) { canvas.aim(epoch, "wheel", dy = it) }
                    MouseButton(key, stringResource(R.string.desktop_right)) {
                        canvas.aim(epoch, "click", button = 2)
                    }
                }
            }
            if (compact) {
                Row(shell) {
                    buttons(Modifier.weight(3f).fillMaxHeight())
                    MouseGrip(Modifier.weight(1f).fillMaxHeight(), canvas, epoch, direction)
                }
            } else {
                Column(shell) {
                    buttons(Modifier.weight(1f).fillMaxWidth())
                    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.textSecondary.copy(alpha = .55f)))
                    MouseGrip(Modifier.weight(1f).fillMaxWidth(), canvas, epoch, direction)
                }
            }
            // Draw last, with no pointer handler. Its tip can reach even the corners under the dock.
            MousePointer(tip, body)
        }
    }
}

@Composable
private fun MouseButton(modifier: Modifier, label: String, click: () -> Unit) {
    Box(modifier.semantics { contentDescription = label }.clickable(role = Role.Button, onClick = click))
}

@Composable
private fun MousePointer(tip: Offset, body: Rect) {
    val colors = NovaTheme.colors
    Canvas(Modifier.fillMaxSize()) {
        val length = 20.dp.toPx()
        fun side(at: Float, center: Float, limit: Float) =
            if (at < length || center >= at && at + length <= limit) length else -length
        val x = side(tip.x, body.center.x, size.width)
        val y = side(tip.y, body.center.y, size.height)
        val pointer = Path().apply {
            moveTo(0f, 0f)
            lineTo(x * .08f, y * .90f)
            lineTo(x * .34f, y * .67f)
            lineTo(x * .52f, y)
            lineTo(x * .74f, y * .88f)
            lineTo(x * .56f, y * .56f)
            lineTo(x * .92f, y * .53f)
            close()
        }
        translate(tip.x, tip.y) {
            drawPath(pointer, colors.backgroundSecondary, style = Stroke(3.dp.toPx(), join = StrokeJoin.Round))
            drawPath(pointer, colors.textPrimary)
        }
    }
}

@Composable
private fun MouseGrip(modifier: Modifier, canvas: DesktopCanvas, epoch: Long, direction: Int) {
    val colors = NovaTheme.colors
    val label = stringResource(R.string.desktop_pointer)
    val step = with(LocalDensity.current) { 8.dp.toPx() }
    val actions = listOf(
        R.string.terminal_arrow_left to Offset(-step, 0f),
        R.string.terminal_arrow_right to Offset(step, 0f),
        R.string.terminal_arrow_up to Offset(0f, -step),
        R.string.terminal_arrow_down to Offset(0f, step),
    ).map { (name, delta) -> CustomAccessibilityAction(stringResource(name)) { canvas.aim(epoch, "move", delta) } }
    Canvas(modifier.semantics {
        contentDescription = label
        customActions = actions
    }.pointerInput(canvas, epoch) {
        detectDragGestures { change, delta ->
            change.consume()
            canvas.aim(epoch, "move", delta)
        }
    }) {
        if (direction == 0) {
            for (row in -1..1) for (col in -1..1) {
                drawCircle(colors.textSecondary, 1.8.dp.toPx(), center + Offset(col * step, row * step))
            }
        } else {
            val end = center - Offset(0f, step * 1.4f * direction)
            val stroke = 2.5.dp.toPx()
            drawLine(colors.primary, center + (center - end), end, stroke, StrokeCap.Round)
            for (side in listOf(-1, 1)) drawLine(colors.primary, end, end + Offset(side * step, step * direction),
                stroke, StrokeCap.Round)
        }
    }
}

@Composable
private fun DesktopWheel(modifier: Modifier, epoch: Long, onDirection: (Int) -> Unit, scroll: (Int) -> Unit) {
    val colors = NovaTheme.colors
    val current by rememberUpdatedState(scroll)
    Box(modifier.pointerInput(epoch) {
        coroutineScope {
            val owner = this
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val step = if (down.position.y < size.height / 2) 1 else -1
                onDirection(step)
                var repeating = false
                var dragging = false
                var distance = 0f
                val repeat = owner.launch {
                    delay(380)
                    repeating = true
                    while (isActive) {
                        current(step)
                        delay(100)
                    }
                }
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val inside = change.position.x in 0f..size.width.toFloat() &&
                            change.position.y in 0f..size.height.toFloat()
                        if (!change.pressed) {
                            if (!dragging && !repeating && inside) current(step)
                            change.consume()
                            break
                        }
                        distance -= change.positionChange().y
                        change.consume()
                        if (!dragging && abs(distance) < 8.dp.toPx()) {
                            if (!inside) break
                            continue
                        }
                        dragging = true
                        repeat.cancel()
                        val steps = (distance / 14.dp.toPx()).toInt().coerceIn(-6, 6)
                        if (steps != 0) {
                            onDirection(steps.compareTo(0))
                            current(steps)
                            distance -= steps * 14.dp.toPx()
                        }
                    }
                } finally {
                    repeat.cancel()
                    onDirection(0)
                }
            }
        }
    }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxHeight().width(22.dp).padding(vertical = 6.dp)
            .background(colors.backgroundPrimary, RoundedCornerShape(50))
            .border(1.dp, colors.textSecondary, RoundedCornerShape(50))) {
            val unit = minOf(4.dp.toPx(), size.height / 11f)
            val ink = colors.textSecondary
            val stroke = 1.5.dp.toPx()
            for (i in -1..1) {
                val y = center.y + 1.15f * unit * i
                drawLine(ink, Offset(center.x - unit, y), Offset(center.x + unit, y), stroke, StrokeCap.Round)
            }
            for (sign in listOf(-1, 1)) {
                val end = Offset(center.x, if (sign < 0) 2 * unit else size.height - 2 * unit)
                for (side in listOf(-1, 1)) {
                    drawLine(ink, end, end + Offset(unit * side, -unit * sign), stroke, StrokeCap.Round)
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            for (dy in listOf(1, -1)) {
                val label = stringResource(if (dy > 0) R.string.desktop_up else R.string.desktop_down)
                Box(Modifier.fillMaxWidth().weight(1f).semantics {
                    role = Role.Button
                    contentDescription = label
                    onClick { current(dy); true }
                })
            }
        }
    }
}
