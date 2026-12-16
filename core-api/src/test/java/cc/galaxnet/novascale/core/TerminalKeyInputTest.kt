// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalKeyInputTest {
    @Test fun shiftTabFollowsTheNegotiatedKeyboardMode() {
        val shift = TerminalKeyModifiers(shift = true)
        assertEquals("\u001b[Z", terminalTextInput("\t", shift).decodeToString())
        assertEquals("\u001b[9;2u", terminalTextInput("\t", shift, keyboardFlags = 1).decodeToString())
        assertEquals("\u001b[9;8u", terminalTextInput("\t", TerminalKeyModifiers(true, true, true), 1).decodeToString())
        assertEquals("\u001b[13;2u", terminalTextInput("\n", shift, 1).decodeToString())
        assertEquals("\u001b[97;2u", terminalTextInput("A", shift, keyboardFlags = 9).decodeToString())
    }

    @Test fun xtermMode2SeparatesModifiedKeysBeforeLegacyControlFolding() {
        val flags = TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = 1 shl 15).keyboardEnhancementFlags
        val shift = TerminalKeyModifiers(shift = true)
        val ctrl = TerminalKeyModifiers(control = true)
        assertEquals("\u001b[27;2;13~", terminalTextInput("\r\n", shift, flags).decodeToString())
        assertEquals("\u001b[27;5;13~", terminalTextInput("\r", ctrl, flags).decodeToString())
        assertEquals("\u001b[27;2;9~", terminalTextInput("\t", shift, flags).decodeToString())
        assertEquals("\u001b[27;5;105~", terminalTextInput("i", ctrl, flags).decodeToString())
        assertEquals("\u001b[27;6;72~", terminalTextInput("h", ctrl.copy(shift = true), flags).decodeToString())
        assertEquals("\u001b[27;3;27~", terminalTextInput("\u001b", TerminalKeyModifiers(alt = true), flags).decodeToString())
        assertEquals("\u001b[27;8;127~", terminalTextInput("\u007f", TerminalKeyModifiers(true, true, true), flags).decodeToString())
        assertEquals("\b", terminalTextInput("\u007f", ctrl, flags).decodeToString())
    }

    @Test fun xtermMode2PreservesOrdinaryCommitsAndDefersToKitty() {
        val shift = TerminalKeyModifiers(shift = true)
        val ctrl = TerminalKeyModifiers(control = true)
        val flags = MODIFY_OTHER_KEYS_2
        assertEquals("\r", terminalTextInput("\n", TerminalKeyModifiers(), flags).decodeToString())
        assertEquals("!", terminalTextInput("!", shift, flags).decodeToString())
        assertEquals("Abc", terminalTextInput("abc", shift, flags).decodeToString())
        assertEquals("中文😀", terminalTextInput("中文😀", ctrl, flags).decodeToString())
        assertEquals("\u001b[13;2u", terminalTextInput("\r", shift, flags or 1).decodeToString())
        assertEquals("\u001b[97;2u", terminalTextInput("A", shift, flags or 9).decodeToString())
        assertEquals("\t", terminalTextInput("i", ctrl, flags or 1).decodeToString())
        assertEquals("\t", terminalTextInput("i", ctrl, 0).decodeToString())
    }

    @Test fun applicationCursorModeAffectsUnmodifiedNavigationOnly() {
        val flags = TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = 1 shl 16).keyboardEnhancementFlags
        val plain = TerminalKeyModifiers()
        for (suffix in listOf("A", "B", "C", "D", "H", "F")) {
            assertEquals("\u001bO$suffix", terminalNavigationInput(suffix, plain, flags).decodeToString())
            assertEquals("\u001b[1;2$suffix", terminalNavigationInput(suffix, plain.copy(shift = true), flags).decodeToString())
            assertEquals("\u001b[$suffix", terminalNavigationInput(suffix, plain, flags or 1).decodeToString())
        }
        assertEquals("\u001b[3;7~", terminalNumberedInput(3, TerminalKeyModifiers(true, true)).decodeToString())
    }

    @Test fun navigationCombinesAllModifierBits() {
        for (mask in 0..7) {
            val modifiers = TerminalKeyModifiers(mask and 4 != 0, mask and 2 != 0, mask and 1 != 0)
            val expected = if (mask == 0) "\u001b[D" else "\u001b[1;${mask + 1}D"
            assertEquals(expected, terminalNavigationInput("D", modifiers).decodeToString())
        }
    }

    @Test fun functionKeysRetainTheirStandardAndModifiedEncodings() {
        assertEquals("\u001bOP", terminalFunctionInput(1, TerminalKeyModifiers()).decodeToString())
        assertEquals("\u001b[24~", terminalFunctionInput(12, TerminalKeyModifiers()).decodeToString())
        assertEquals("\u001b[1;2Q", terminalFunctionInput(2, TerminalKeyModifiers(shift = true)).decodeToString())
        assertEquals("\u001b[15;7~", terminalFunctionInput(5, TerminalKeyModifiers(control = true, alt = true)).decodeToString())
    }

    @Test fun textModifiersApplyOnceWithoutCorruptingUnicodeOrImeBatches() {
        assertEquals("Abc", terminalTextInput("abc", TerminalKeyModifiers(shift = true)).decodeToString())
        assertEquals("\u001ba", terminalTextInput("a", TerminalKeyModifiers(alt = true)).decodeToString())
        assertArrayEquals(byteArrayOf(27, 31), terminalTextInput("_", TerminalKeyModifiers(true, true)))
        assertEquals("中文😀", terminalTextInput("中文😀", TerminalKeyModifiers(control = true)).decodeToString())
        assertEquals("\r", terminalTextInput("\r\n", TerminalKeyModifiers()).decodeToString())
        assertArrayEquals(byteArrayOf(), terminalTextInput("", TerminalKeyModifiers(shift = true)))
    }

    @Test fun snapshotKeepsMousePasteAndActiveScreenKeyboardModesIndependent() {
        val snapshot = TerminalRenderSnapshot(80, 24, emptyList(), mouseFlags = 20 or 256 or (9 shl 9))
        assertEquals(true, snapshot.bracketedPasteEnabled)
        assertEquals(9, snapshot.keyboardEnhancementFlags)
        assertEquals(0, snapshot.copy(mouseFlags = 20 or (1 shl 14)).keyboardEnhancementFlags)
        assertEquals(9 or MODIFY_OTHER_KEYS_2, snapshot.copy(mouseFlags = snapshot.mouseFlags or (1 shl 15)).keyboardEnhancementFlags)
    }
}
