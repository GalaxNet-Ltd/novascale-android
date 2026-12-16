// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class DesktopMouseTest {
    private val dock = IntSize(124, 72)

    @Test fun phoneMouseKeepsThreeFullTouchTargetsInsideACompactVisualFootprint() {
        // Include a 1080 × 2340 screen at 510 dpi. Artwork is measured in dp independently of font scale.
        for ((view, density) in listOf(
            IntSize(320, 640) to 1f, IntSize(540, 960) to 1.5f, IntSize(1080, 2400) to 2.625f,
            IntSize(1080, 2340) to 510f / 160f, IntSize(1440, 3200) to 4f,
        )) {
            val dockPx = IntSize((dock.width * density).roundToInt(), (dock.height * density).roundToInt())
            val tip = Offset(view.width * .7f, view.height * .65f)
            val controls = checkNotNull(mouseControlBounds(view, dockPx, tip, 48f * density))
            val body = mouseBodyBounds(controls, compact = false)
            assertEquals(112f, body.width / density, .001f)
            assertEquals(132f, body.height / density, .001f)
            assertEquals(48f, controls.width / 3f / density, .001f)
            assertEquals(16f, (body.left - controls.left) / density, .001f)
            assertEquals(16f, (controls.right - body.right) / density, .001f)
            assertEquals(controls.center, body.center)
            assertTrue((body.height / density - 1f) / 2f >= 48f)
            assertFalse(controls.contains(tip))
            assertTrue(controls.right <= view.width - dockPx.width - 8 * density ||
                controls.bottom <= view.height - dockPx.height - 8 * density)
        }
    }

    @Test fun arrowTipAndRemotePixelStayTogetherAtLetterboxedAndZoomedEdges() {
        val viewport = DesktopViewport()
        val view = IntSize(360, 640)
        viewport.fit(view.width, view.height, 1600, 800)
        val topLeft = viewport.clampMouse(Offset(-8f, 25f), view)
        val bottomRight = viewport.clampMouse(Offset(380f, 522f), view)
        assertEquals(Offset(0f, 230f), topLeft)
        assertEquals(Offset(360f, 410f), bottomRight)
        assertEquals(0f to 0f, viewport.map(topLeft.x, topLeft.y))
        assertEquals(1f to 1f, viewport.map(bottomRight.x, bottomRight.y))

        viewport.zoom(4f, 180f, 320f, 0f, 0f)
        val zoomed = viewport.clampMouse(Offset(720f, -50f), view)
        assertEquals(Offset(360f, 0f), zoomed)
        val (x, y) = checkNotNull(viewport.map(zoomed.x, zoomed.y))
        assertEquals(.625f, x, .001f)
        assertEquals(40 / 720f, y, .001f)
    }

    @Test fun bodyAvoidsBottomRightDockAcrossPortraitLandscapeAndShortImeLayouts() {
        for (view in listOf(IntSize(360, 642), IntSize(260, 400), IntSize(704, 236), IntSize(640, 78))) {
            for (x in 0..10) for (y in 0..10) {
                val tip = Offset(view.width * x / 10f, view.height * y / 10f)
                val controls = checkNotNull(mouseControlBounds(view, dock, tip, 48f))
                val body = mouseBodyBounds(controls, compact = view.height < 96)
                for (bounds in listOf(controls, body)) {
                    assertTrue(bounds.left >= 0 && bounds.right <= view.width)
                    assertTrue(bounds.top >= 0 && bounds.bottom <= view.height)
                    assertTrue(bounds.right <= view.width - dock.width - 8 || bounds.bottom <= view.height - dock.height - 8)
                    assertFalse("$view • $tip • $bounds", bounds.contains(tip))
                }
                assertTrue(controls.width >= 144f - .001f && controls.height >= 48f - .001f)
            }
        }
    }

    @Test fun compactRowFitsWithKeyboardAndNeverCoversTheDock() {
        val compact = checkNotNull(mouseControlBounds(IntSize(640, 68), dock, Offset(640f, 68f), 48f))
        assertEquals(compact, mouseBodyBounds(compact, compact = true))
        assertEquals(192f, compact.width, .01f)
        assertTrue(compact.height in 48f..68f)
        assertTrue(compact.right <= 640 - dock.width - 8)
        assertNull(mouseControlBounds(IntSize(218, 68), dock, Offset.Zero, 48f))
    }
}
