// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale

import cc.galaxnet.novascale.core.TailnetPeer

private val sensitiveTitle = Regex(
    """(?i)(?:[a-z][a-z0-9+.-]*://[^\s/]*:[^\s/]*@|-----BEGIN [^-]*PRIVATE KEY|(?:password|passwd|token|api[_-]?key|secret)\s*[:=])"""
)

/** One bounded plain-text label. Remote titles never identify a session or select an action. */
internal fun safeTerminalTitle(raw: String?): String? {
    if (raw == null || raw.length > 1024 || raw.isBlank()) return null
    val out = StringBuilder()
    var gap = false
    var i = 0
    var count = 0
    while (i < raw.length && count < 128) {
        val cp = raw.codePointAt(i)
        i += Character.charCount(cp)
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
            gap = out.isNotEmpty()
            continue
        }
        if (Character.isISOControl(cp) || cp in 0xD800..0xDFFF ||
            Character.getType(cp) == Character.FORMAT.toInt()) continue
        if (gap) {
            if (count == 127) break
            out.append(' ')
            count++
            gap = false
        }
        out.appendCodePoint(cp)
        count++
    }
    val label = out.toString()
    return label.takeUnless { it.isBlank() || sensitiveTitle.containsMatchIn(it) || sensitiveTitle.containsMatchIn(raw) }
}

/** Use the live peer's address, never a credential, connection string or reverse DNS lookup. */
internal fun terminalAlertHost(peer: TailnetPeer, displayName: String = peer.displayName): String? {
    val name = safeTerminalTitle(displayName)
    val endpoint = peer.addresses.firstOrNull { it.isNotBlank() } ?: peer.dnsName
    val address = endpoint?.trim()?.takeIf { value ->
        value.length in 1..253 && value.all { it.isLetterOrDigit() || it in ".:_-[]" }
    }
    return when {
        name == null -> address
        address == null || name.equals(address, ignoreCase = true) -> name
        else -> "$name ($address)"
    }
}
