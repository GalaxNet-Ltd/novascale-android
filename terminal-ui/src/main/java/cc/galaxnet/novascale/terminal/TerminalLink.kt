// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminal

import cc.galaxnet.novascale.core.TerminalLinkSpan

/** User-initiated only. Do not stringify remote targets or retain them in saved state. */
class TerminalLink internal constructor(
    val uri: String,
    val direct: Boolean,
    val sendClick: (() -> Unit)?,
)

internal class LinkHit(val row: Int, val span: TerminalLinkSpan, val x: Float, val y: Float)
