package cc.galaxnet.novascale.terminal

import android.content.res.Configuration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalKeyboardPolicyTest {
    @Test
    fun onlyAnAvailableAlphabeticKeyboardReplacesTouchControls() {
        assertTrue(hasPhysicalKeyboard(Configuration.KEYBOARD_QWERTY, Configuration.HARDKEYBOARDHIDDEN_NO))
        assertFalse(hasPhysicalKeyboard(Configuration.KEYBOARD_NOKEYS, Configuration.HARDKEYBOARDHIDDEN_NO))
        assertFalse(hasPhysicalKeyboard(Configuration.KEYBOARD_12KEY, Configuration.HARDKEYBOARDHIDDEN_NO))
    }

    @Test
    fun foldedAwayOrUnknownKeyboardKeepsTouchControls() {
        assertFalse(hasPhysicalKeyboard(Configuration.KEYBOARD_QWERTY, Configuration.HARDKEYBOARDHIDDEN_YES))
        assertFalse(hasPhysicalKeyboard(Configuration.KEYBOARD_QWERTY, Configuration.HARDKEYBOARDHIDDEN_UNDEFINED))
    }

    @Test
    fun dragAccumulatesWholeRowsInBothDirections() {
        val accumulator = TerminalScrollAccumulator()
        assertEquals(0, accumulator.consume(9f, 20f))
        assertEquals(1, accumulator.consume(12f, 20f))
        assertEquals(-1, accumulator.consume(-22f, 20f))
        accumulator.reset()
        assertEquals(0, accumulator.consume(19f, 20f))
    }

    @Test
    fun wheelScrollsThreeRowsTowardGhosttyHistoryOrBottom() {
        assertEquals(-3, terminalWheelRows(0.2f))
        assertEquals(3, terminalWheelRows(-1f))
        assertEquals(0, terminalWheelRows(0f))
    }
}
