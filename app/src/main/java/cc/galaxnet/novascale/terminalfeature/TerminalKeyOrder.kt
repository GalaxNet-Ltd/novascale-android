// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

/** Only these built-in keys may reach the terminal through a saved layout. */
internal val DefaultTerminalKeys = listOf(
    "/", "-", "_", "|", "~", ".", ":", ";", "$", "@", "#", "&", "*",
    "(", ")", "{", "}", "[", "]", "'", "\"", "`", "!",
) + (1..12).map { "F$it" } + listOf("PgUp", "PgDn", "End", "Home", "Del", "=", "\\", "<", ">", "?", "^")

// No key contains a space. Keep the saved order and append future additions once.
internal fun terminalKeyOrder(saved: String?): List<String> {
    if (saved.isNullOrBlank()) return DefaultTerminalKeys
    return (saved.split(' ').filter { it in DefaultTerminalKeys } + DefaultTerminalKeys).distinct()
}

internal fun List<String>.moveTerminalKey(from: Int, to: Int): List<String> {
    if (from !in indices || to !in indices || from == to) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}
