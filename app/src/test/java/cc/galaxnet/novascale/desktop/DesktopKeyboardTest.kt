// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import cc.galaxnet.novascale.R
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopKeyboardTest {
    @Test fun remotePlatformSelectsTheModifierNames() {
        for (host in listOf("Mac OS", "macOS", " DARWIN ", "iOS")) {
            val layout = DesktopKeyboardLayout.forHost(host)
            assertEquals(R.string.desktop_key_option, layout.alt)
            assertEquals(R.string.desktop_key_command, layout.meta)
        }
        for (host in listOf("Windows", "windows 11", "WIN32")) {
            val layout = DesktopKeyboardLayout.forHost(host)
            assertEquals(R.string.desktop_key_alt, layout.alt)
            assertEquals(R.string.desktop_key_windows, layout.meta)
        }
        for (host in listOf("Linux", "Android", "FreeBSD", "", "unknown")) {
            val layout = DesktopKeyboardLayout.forHost(host)
            assertEquals(R.string.desktop_key_alt, layout.alt)
            assertEquals(R.string.desktop_key_super, layout.meta)
        }
    }

    private fun commit(text: String, modifiers: Int): List<Pair<String, Int?>> = buildList {
        desktopImeCommit(text, modifiers,
            key = { name, flags -> add(name to flags) },
            input = { add(it to null) },
        )
    }

    @Test fun modifiedImeControlsUseNamedKeysAndRetainTheirModifiers() {
        for (newline in listOf("\r", "\n", "\r\n")) {
            assertEquals(listOf("Enter" to 4), commit(newline, 4))
        }
        assertEquals(listOf("Tab" to 6), commit("\t", 6))
        assertEquals(listOf("Space" to 8), commit(" ", 8))
        assertEquals(listOf("r" to 8), commit("r", 8))
        assertEquals(listOf("k" to 5), commit("k", 5))
        assertEquals(listOf("Enter" to 0), commit("\n", 0))
    }

    @Test fun shiftTranslatesOneCharacterAndComposedInputStaysText() {
        assertEquals(listOf("A" to null), commit("a", 4))
        assertEquals(listOf("É" to null), commit("é", 4))
        for (value in listOf("中", "👩‍💻", "Remote desktop", "x\ny")) {
            for (flags in listOf(0, 1, 4, 8)) assertEquals(listOf(value to null), commit(value, flags))
        }
        assertEquals(emptyList<Pair<String, Int?>>(), commit("", 4))
    }
}
