// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Cell coordinates in one immutable viewport. End is exclusive, including wide-cell spacers. */
data class TerminalFindSpan(val row: Int, val start: Int, val end: Int, val selected: Boolean)

data class TerminalFindResult(
    val frameRevision: Long,
    /** One-based position from the start of history, or zero for no matches. */
    val position: Int,
    val total: Int,
    val spans: List<TerminalFindSpan>,
) {
    companion object {
        fun pending(packet: ByteArray) = packet.size == 1 && packet[0] == 2.toByte()

        /** Independent of frame v2. This packet never contains the query or matched text. */
        fun parse(packet: ByteArray): TerminalFindResult? {
            if (packet.size !in 20..(20 + 4096 * 8) || (packet.size - 20) % 8 != 0) return null
            val input = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            if (input.int != 1) return null
            val frame = input.long
            val newestFirst = input.int
            val total = input.int
            if (frame <= 0 || total < 0 || newestFirst !in 0..total ||
                (total == 0 && input.hasRemaining()) || (total > 0 && newestFirst == 0)) return null
            val spans = List(input.remaining() / 8) {
                val row = input.short.toInt()
                val start = input.short.toInt()
                val end = input.short.toInt()
                val selected = input.short.toInt()
                if (row !in 0..299 || start !in 0..499 || end !in (start + 1)..500 || selected !in 0..1) return null
                TerminalFindSpan(row, start, end, selected == 1)
            }
            return TerminalFindResult(frame, if (total == 0) 0 else total - newestFirst + 1, total, spans)
        }
    }
}
