// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.herdr

import cc.galaxnet.novascale.terminalfeature.upload.UploadTooLarge
import cc.galaxnet.novascale.terminalfeature.upload.stageTerminalFile
import cc.galaxnet.novascale.terminalfeature.upload.uploadPathForPaste
import cc.galaxnet.novascale.terminalfeature.upload.validUploadFileName
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class HerdrUploadTest {
    @Test fun directPasteRequiresTheOriginalCoreViewerAndDisplayedEpoch() {
        val frame = HerdrInputTarget(10, 1)
        val terminal = HerdrCoreTarget("core", "t1", "machine")
        val original = HerdrUploadTarget(terminal, frame)
        assertTrue(original.matchesForPaste(original, frame))
        assertFalse(original.matchesForPaste(null, frame))
        assertFalse(original.matchesForPaste(original, null))
        assertFalse(original.matchesForPaste(original.copy(terminal = terminal.copy(terminalId = "t2")), frame))
        assertFalse(original.matchesForPaste(original.copy(terminal = terminal.copy(machineCoreId = "peer")), frame))
        val next = frame.copy(epoch = 2)
        assertFalse(original.matchesForPaste(original.copy(frame = next), next))
    }

    @Test fun directPasteFollowsTuiResizesButRejectsOtherPanesAndSessions() {
        val first = HerdrInputTarget(10, 1)
        val original = HerdrUploadTarget(null, first, "boot", "pane")
        val current = original.copy(frame = first.copy(epoch = 2))
        assertTrue(original.matchesForPaste(current, current.frame))
        assertFalse(original.matchesForPaste(current, first))
        assertFalse(original.matchesForPaste(current.copy(paneId = "other"), current.frame))
        assertFalse(original.matchesForPaste(current.copy(bootId = "other"), current.frame))
        val unknown = current.copy(paneId = "")
        assertFalse(unknown.matchesForPaste(unknown, unknown.frame))
        val reconnected = current.copy(frame = current.frame.copy(sessionId = 11))
        assertFalse(original.matchesForPaste(reconnected, reconnected.frame))
    }

    @Test fun pasteKeepsTheConfirmedPathInOneShellArgument() {
        assertEquals("/tmp/a+b.png", uploadPathForPaste("/tmp/a+b.png"))
        assertEquals("'/tmp/build notes.txt'", uploadPathForPaste("/tmp/build notes.txt"))
        assertEquals("'/tmp/a'\\''b (\$id).jpg'", uploadPathForPaste("/tmp/a'b (\$id).jpg"))
        assertEquals("'/tmp/截图 #1.png'", uploadPathForPaste("/tmp/截图 #1.png"))
        for (invalid in listOf("", "relative", "/tmp/a\r", "/tmp/a\u001b", "/tmp/a\u2028b", "/tmp/\u202dfile")) {
            assertNull(uploadPathForPaste(invalid))
        }
    }

    @Test fun fileLimitsApplyToTheActualStreamAndPreserveValidNames() {
        assertTrue(validUploadFileName("team's release notes.pdf"))
        assertFalse(validUploadFileName("file\u2029name"))
        val file = byteArrayOf(3, 2, 1)
        val output = ByteArrayOutputStream()
        assertEquals(3L, stageTerminalFile(ByteArrayInputStream(file), output, 3) {})
        assertArrayEquals(file, output.toByteArray())
        val error = runCatching { stageTerminalFile(ByteArrayInputStream(file), output, 2) {} }.exceptionOrNull()
        assertTrue(error is UploadTooLarge)
        assertArrayEquals(file, output.toByteArray())
    }
}
