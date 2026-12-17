// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class TerminalFrameParserTest {
    private data class Row(val id: Long, val revision: Long, val text: String?, val uri: String? = null, val wraps: Boolean = false)
    private fun packet(revision: Long, base: Long, rows: List<Row>, style: Int = 0): ByteArray {
        val b = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(TerminalFrameParser.MAGIC).putInt(2).putLong(revision).putLong(base)
            .putInt(1).putInt(rows.size).putInt(-1).putInt(-1).putInt(0)
            .putInt(-1).putInt(0xff000000.toInt()).putInt(-1).putInt(0)
            .putInt(rows.count { it.text != null }).putInt(0).putInt(0).putInt(8).putInt(16)
        rows.forEach { b.putLong(1).putLong(it.id).putLong(it.revision) }
        rows.forEachIndexed { index, row -> row.text?.let {
            val text = it.toByteArray()
            val uri = row.uri?.toByteArray()
            b.putInt(index).putInt(20 + text.size + if (uri == null) 0 else 16 + uri.size).putInt(-1).putInt(0xff000000.toInt())
                .putInt(style).putInt(-1).putInt(text.size).put(text)
            if (uri != null) {
                b.putInt(68, 1)
                b.putInt(if (row.wraps) 1 else 0).putInt(0).putInt(1).putInt(uri.size).put(uri)
            }
        } }
        b.putInt(64, b.position())
        b.putInt(0x5846474e).putInt(1).putLong(1).putInt(0).putInt(0)
        return b.array().copyOf(b.position())
    }

    @Test fun linksAreOwnedByTheDisplayedRowAndExcludedFromSelection() {
        val decoder = TerminalSnapshotDecoder()
        val uri = "https://example.org/hidden"
        val frame = decoder.parse(packet(1, 0, listOf(
            Row(1, 1, "a", uri, true), Row(2, 1, "b", uri), Row(3, 1, "c", uri))))
        val first = frame.rows.first().links.single()
        assertEquals(uri, first.destination())
        assertEquals(0..1, frame.linkRange(1, frame.rows[1].links.single()))
        assertEquals(2..2, frame.linkRange(2, frame.rows[2].links.single()))
        assertEquals("a", frame.selectedText(TerminalCellPosition(0, 0), TerminalCellPosition(0, 0)))
        assertFalse(frame.accessibleText().contains(uri))
        assertFalse(frame.toString().contains(uri))
        val next = decoder.parse(packet(2, 1, listOf(
            Row(1, 1, null), Row(2, 2, "b", "https://other.example"), Row(3, 1, null))))
        assertSame(first, next.rows[0].links.single())
        assertEquals(0..0, next.linkRange(0, first))
        assertEquals(uri, frame.rows[1].links.single().destination())
        assertEquals("https://other.example", next.rows[1].links.single().destination())
    }

    @Test fun malformedLinkTrailersCannotPolluteTheCache() {
        val original = packet(1, 0, listOf(Row(1, 1, "a", "https://x")))
        val trailer = 80 + 24 + 8 + 21
        for ((offset, value) in listOf(68 to 0, 68 to 2, trailer to 2, trailer+4 to -1,
                trailer+8 to 0, trailer+8 to 2, trailer+12 to 4097, trailer+12 to 0, trailer+12 to 10)) {
            val bad = original.copyOf()
            ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
            val decoder = TerminalSnapshotDecoder()
            assertThrows(IllegalArgumentException::class.java) { decoder.parse(bad) }
            assertEquals(0, decoder.frameRevision)
        }
        original[trailer+16] = 0xff.toByte()
        assertNull(TerminalSnapshotDecoder().parse(original).rows.single().links.single().destination())
    }

    @Test fun unchangedRowsKeepTheirObjectsAndScrollingKeepsTheirIdentity() {
        val decoder = TerminalSnapshotDecoder()
        val first = decoder.parse(packet(1, 0, listOf(Row(10, 1, "e\u0301"), Row(11, 1, "界"))))
        val next = decoder.parse(packet(2, 1, listOf(Row(10, 1, null), Row(11, 2, "好"))))
        assertSame(first.rows[0], next.rows[0])
        assertEquals("好", next.cellTextAt(TerminalCellPosition(1, 0)))
        val moved = decoder.parse(packet(3, 2, listOf(Row(11, 2, null), Row(12, 3, "!"))))
        assertEquals(next.rows[1].identity, moved.rows[0].identity)
        assertSame(next.rows[1].cellText, moved.rows[0].cellText)
        assertEquals(0, moved.rows[0].rowIndex)
        assertEquals("好\n!", moved.accessibleText())
    }

    @Test fun wrongBaseClearsCachesAndFullFrameRecovers() {
        val decoder = TerminalSnapshotDecoder()
        decoder.parse(packet(1, 0, listOf(Row(10, 1, "a"))))
        assertThrows(IllegalArgumentException::class.java) {
            decoder.parse(packet(3, 2, listOf(Row(10, 1, null))))
        }
        assertEquals(0, decoder.frameRevision)
        assertEquals(0, decoder.imageRevision)
        assertEquals("b", decoder.parse(packet(4, 0, listOf(Row(20, 4, "b")))).accessibleText())
    }

    @Test fun missingOrMismatchedRowCannotBeReused() {
        for (row in listOf(Row(10, 2, null), Row(11, 1, null))) {
            val decoder = TerminalSnapshotDecoder()
            decoder.parse(packet(1, 0, listOf(Row(10, 1, "a"))))
            assertThrows(IllegalArgumentException::class.java) { decoder.parse(packet(2, 1, listOf(row))) }
        }
    }

    @Test fun partialPacketsAndDuplicateIdentitiesAreRejected() {
        val full = packet(1, 0, listOf(Row(10, 1, "👩\u200d💻")))
        for (length in full.indices) {
            assertThrows(IllegalArgumentException::class.java) { TerminalSnapshotDecoder().parse(full.copyOf(length)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            TerminalSnapshotDecoder().parse(packet(1, 0, listOf(Row(10, 1, "a"), Row(10, 1, "b"))))
        }
    }

    @Test fun failedImageSectionDoesNotPublishNewRows() {
        val decoder = TerminalSnapshotDecoder()
        decoder.parse(packet(1, 0, listOf(Row(10, 1, "a"))))
        val bad = packet(2, 1, listOf(Row(10, 2, "b"))).apply { this[lastIndex] = 1 }
        assertThrows(IllegalArgumentException::class.java) { decoder.parse(bad) }
        assertTrue(decoder.frameRows.isEmpty())
        assertEquals(0, decoder.frameRevision)
    }

    @Test fun concealAndStyleSurvivePublicApiSerialization() {
        val decoder = TerminalSnapshotDecoder()
        val hidden = decoder.parse(packet(1, 0, listOf(Row(10, 1, "a")), 32 or 4)).rows.single().runs.single()
        assertEquals(hidden.foregroundArgb, hidden.backgroundArgb)
        assertFalse(hidden.faint)
        val styled = decoder.parse(packet(2, 0, listOf(Row(10, 2, "b")), 1 or 2 or 64 or 128 or 256)).rows.single().runs.single()
        assertTrue(styled.bold && styled.italic && styled.underline && styled.strikethrough && styled.overline)
    }
}
