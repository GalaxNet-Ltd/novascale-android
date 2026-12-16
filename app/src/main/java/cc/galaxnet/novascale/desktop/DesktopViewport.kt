// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop


/** One transform for decoded pixels, touch, stylus and mouse. Letterboxes reject clicks. */
internal class DesktopViewport {
    var left = 0f
        private set
    var top = 0f
        private set
    var width = 0f
        private set
    var height = 0f
        private set
    private var viewWidth = 0f
    private var viewHeight = 0f
    private var fitWidth = 0f
    private var fitHeight = 0f

    fun fit(w: Int, h: Int, remoteW: Int, remoteH: Int) {
        viewWidth = w.toFloat()
        viewHeight = h.toFloat()
        if (minOf(w, h, remoteW, remoteH) <= 0) {
            fitWidth = 0f
            fitHeight = 0f
        } else if (w.toLong() * remoteH <= h.toLong() * remoteW) {
            fitWidth = viewWidth
            fitHeight = viewWidth * remoteH / remoteW
        } else {
            fitHeight = viewHeight
            fitWidth = viewHeight * remoteW / remoteH
        }
        width = fitWidth
        height = fitHeight
        left = (viewWidth - width) / 2
        top = (viewHeight - height) / 2
    }

    fun zoom(scale: Float, x: Float, y: Float, dx: Float, dy: Float) {
        if (width <= 0 || !scale.isFinite() || scale <= 0) return
        val zoom = (width * scale / fitWidth).coerceIn(1f, 4f)
        val factor = fitWidth * zoom / width
        width = fitWidth * zoom
        height = fitHeight * zoom
        left = clamp(x + dx - (x - left) * factor, width, viewWidth)
        top = clamp(y + dy - (y - top) * factor, height, viewHeight)
    }

    fun map(x: Float, y: Float, clamp: Boolean = false): Pair<Float, Float>? {
        if (width <= 0 || height <= 0 || !x.isFinite() || !y.isFinite()) return null
        val u = (x - left) / width
        val v = (y - top) / height
        if (!clamp && (u !in 0f..1f || v !in 0f..1f)) return null
        return u.coerceIn(0f, 1f) to v.coerceIn(0f, 1f)
    }

    private fun clamp(value: Float, content: Float, window: Float): Float =
        if (content <= window) (window - content) / 2 else value.coerceIn(window - content, 0f)
}
