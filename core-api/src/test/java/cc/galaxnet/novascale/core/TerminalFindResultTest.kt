// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class TerminalFindResultTest {
    private fun packet(index: Int, total: Int, vararg spans: Int): ByteArray =
        ByteBuffer.allocate(20 + spans.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(1).putLong(108).putInt(index).putInt(total)
            spans.forEach { putShort(it.toShort()) }
        }.array()

    @Test fun newestFirstIsDisplayedInReadingOrderWithWrappedSpans() {
        val parsed = checkNotNull(TerminalFindResult.parse(packet(1, 3, 0, 5, 8, 1, 1, 0, 3, 1, 2, 1, 6, 0)))
        assertEquals(108L, parsed.frameRevision)
        assertEquals(3, parsed.position)
        assertEquals(3, parsed.total)
        assertEquals(TerminalFindSpan(1, 0, 3, true), parsed.spans[1])
        assertEquals(TerminalFindSpan(2, 1, 6, false), parsed.spans[2])
        assertEquals(1, TerminalFindResult.parse(packet(3, 3))?.position) // User scrolled away.
    }

    @Test fun pendingAndEmptyHaveDifferentMeanings() {
        assertTrue(TerminalFindResult.pending(byteArrayOf(2)))
        assertFalse(TerminalFindResult.pending(byteArrayOf()))
        assertEquals(0, TerminalFindResult.parse(packet(0, 0))?.total)
        assertNull(TerminalFindResult.parse(byteArrayOf(2)))
    }

    @Test fun rejectUntrustedGeometryCountsAndTruncation() {
        for (data in listOf(packet(-1, 1), packet(1, -1), packet(2, 1), packet(0, 1),
            packet(1, 1, 0, 2, 2, 1), packet(1, 1, 0, 0, 501, 1), packet(1, 1, 300, 0, 1, 1),
            packet(1, 1, 0, 0, 1, 3), packet(0, 0, 0, 0, 1, 1), packet(1, 1, 7),
            packet(0, 0).apply { this[0] = 5 }, packet(0, 0).copyOf(19), ByteArray(20 + 4097 * 8))) {
            assertNull(TerminalFindResult.parse(data))
        }
    }
}
