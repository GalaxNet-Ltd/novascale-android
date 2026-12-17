package cc.galaxnet.novascale.terminalfeature

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import androidx.compose.ui.geometry.Offset
import org.junit.Test

class TerminalAccessorySequenceTest {
    @Test fun draggingToEitherSideOfAGapKeepsTheOtherKeysInOrder() {
        val keys = listOf("/", "-", "_", "|", "~")
        for (from in keys.indices) {
            for (right in 1..keys.lastIndex) {
                val leftEdge = terminalKeyDropIndex(from, right, 0.02f)
                val rightEdge = terminalKeyDropIndex(from, right - 1, 0.98f)
                assertEquals(leftEdge, rightEdge)
                val moved = keys.moveTerminalKey(from, leftEdge)
                assertEquals(keys.filterIndexed { i, _ -> i != from }, moved.filter { it != keys[from] })
                assertEquals(if (from < right) right - 1 else right, moved.indexOf(keys[from]))
                // Holding still after the keys shift must not move the gap again.
                assertEquals(leftEdge, terminalKeyDropIndex(leftEdge, right, 0.02f))
                assertEquals(rightEdge, terminalKeyDropIndex(rightEdge, right - 1, 0.98f))
            }
            for (target in keys.indices) assertEquals(target, terminalKeyDropIndex(from, target, 0.5f))
        }
    }

    @Test fun keyOrderIsCompleteAndOnlyAllowsKnownKeys() {
        assertEquals(46, DefaultTerminalKeys.distinct().size)
        assertEquals(DefaultTerminalKeys, terminalKeyOrder(null))
        assertEquals(DefaultTerminalKeys, terminalKeyOrder(DefaultTerminalKeys.joinToString(" ")))
        val saved = terminalKeyOrder("Del / Del arbitrary\ntext F12 ~")
        assertEquals(listOf("Del", "/", "F12", "~"), saved.take(4))
        assertEquals(DefaultTerminalKeys.toSet(), saved.toSet())
        assertEquals(46, saved.size)
        val moved = saved.moveTerminalKey(0, 45)
        assertEquals("Del", moved.last())
        assertEquals(saved, moved.moveTerminalKey(45, 0))
        assertEquals(moved, terminalKeyOrder(moved.joinToString(" ")))
    }

    @Test fun punctuationAndSpecialKeysAreInputRatherThanTheirLabels() {
        fun press(key: String, ctrl: Boolean = false) =
            terminalAccessorySequence(key, ctrl, false, navigation = false).decodeToString()
        for (symbol in listOf("!", "=", "\\", "<", ">", "?", "^")) assertEquals(symbol, press(symbol))
        assertEquals("\u001c", press("\\", true))
        assertEquals("\u001e", press("^", true))
        for ((key, code) in mapOf("PgUp" to 5, "PgDn" to 6, "Del" to 3)) {
            assertEquals("\u001b[$code~", press(key))
            assertEquals("\u001b[$code;5~", press(key, true))
        }
        assertEquals("\u001b[H", press("Home"))
        assertEquals("\u001b[1;5F", press("End", true))
        assertEquals("\r", press("\r"))
    }

    @Test fun arrowPadUsesADeadZoneAndTheDominantDragAxis() {
        assertNull(terminalArrowDirection(Offset(7f, -7f), 8f))
        assertEquals(ArrowDirection.Left, terminalArrowDirection(Offset(-20f, 10f), 8f))
        assertEquals(ArrowDirection.Right, terminalArrowDirection(Offset(20f, 10f), 8f))
        assertEquals(ArrowDirection.Up, terminalArrowDirection(Offset(10f, -20f), 8f))
        assertEquals(ArrowDirection.Down, terminalArrowDirection(Offset(10f, 20f), 8f))
        assertNull(terminalArrowDirection(Offset.Zero, 8f))
    }

    @Test fun shiftTabAndArrowReachRemotePrompts() {
        assertEquals("\u001b[Z", terminalAccessorySequence("\t", false, false, false, shift = true).decodeToString())
        assertEquals("\u001b[9;2u", terminalAccessorySequence("\t", false, false, false, shift = true, keyboardFlags = 1).decodeToString())
        assertEquals("\u001b[1;2A", terminalAccessorySequence("A", false, false, true, shift = true).decodeToString())
        assertEquals("\u001b[24~", terminalAccessorySequence("F12", false, false, false).decodeToString())
    }

    @Test fun newlineIsOnlySentAsABracketedPaste() {
        assertNull(terminalNewlineSequence(false))
        assertEquals("\u001b[200~\n\u001b[201~", terminalNewlineSequence(true)?.decodeToString())
    }
    @Test
    fun plainArrowUsesNormalCsiSequence() {
        assertArrayEquals(
            "\u001b[A".toByteArray(),
            terminalAccessorySequence("A", control = false, alt = false, navigation = true),
        )
    }

    @Test
    fun controlAltArrowUsesCombinedCsiModifier() {
        assertArrayEquals(
            "\u001b[1;7D".toByteArray(),
            terminalAccessorySequence("D", control = true, alt = true, navigation = true),
        )
    }

    @Test
    fun controlSymbolAndAltPrefixAreEncoded() {
        assertArrayEquals(
            byteArrayOf(0x1b, 0x1f),
            terminalAccessorySequence("_", control = true, alt = true, navigation = false),
        )
    }

    @Test
    fun tabBarOnlyConsumesTerminalSpaceForMultipleTabs() {
        assertFalse(shouldShowTerminalTabBar(tabCount = 1))
        assertTrue(shouldShowTerminalTabBar(tabCount = 2))
        assertTrue(shouldShowTerminalTabBar(tabCount = 6))
    }
}
