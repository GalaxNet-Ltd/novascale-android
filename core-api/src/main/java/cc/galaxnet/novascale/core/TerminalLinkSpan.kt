// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.core

/** A half-open column range owned by an immutable row. Never include destinations in toString. */
class TerminalLinkSpan internal constructor(val start: Int, val end: Int, private val bytes: ByteArray) {
    val byteCount: Int get() = bytes.size

    fun destination(): String? = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    internal fun sameTarget(other: TerminalLinkSpan) = bytes.contentEquals(other.bytes)
}

/** Expand only across soft wraps. Unrelated instances of the same URL stay separate. */
fun TerminalRenderSnapshot.linkRange(row: Int, span: TerminalLinkSpan): IntRange {
    var first = row
    var last = row
    var start = span.start
    var end = span.end
    while (start == 0 && first > 0) {
        val previous = rows[first - 1]
        val tail = previous.links.lastOrNull() ?: break
        if (!previous.linksWrap || tail.end != columns || !span.sameTarget(tail)) break
        start = tail.start
        first--
    }
    while (end == columns && last + 1 < rows.size && rows[last].linksWrap) {
        val head = rows[last + 1].links.firstOrNull() ?: break
        if (head.start != 0 || !span.sameTarget(head)) break
        end = head.end
        last++
    }
    return (first * columns + start) until (last * columns + end)
}
