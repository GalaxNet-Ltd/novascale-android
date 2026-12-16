// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale

import cc.galaxnet.novascale.core.TailnetPeer
import org.junit.Assert.*
import org.junit.Test

class TerminalAlertsTest {
    @Test fun hostIsTakenFromTheLivePeerWithoutShowingAnInternalIdOrConnectionString() {
        val peer = TailnetPeer("internal", "Work", "work.invalid", listOf("100.64.0.1"), true, true)
        assertEquals("Work (100.64.0.1)", terminalAlertHost(peer))
        assertEquals("100.64.0.1", terminalAlertHost(peer, ""))
        assertEquals("100.64.0.1", terminalAlertHost(peer, "100.64.0.1"))
        assertEquals("Work (work.invalid)", terminalAlertHost(peer.copy(addresses = emptyList())))
        assertEquals("Work", terminalAlertHost(peer.copy(addresses = emptyList(), dnsName = "ssh://me:secret@work")))
        assertNull(terminalAlertHost(peer.copy(displayName = "", addresses = emptyList(), dnsName = null)))
    }

    @Test fun remoteTitlesAreSingleLineBoundedAndFreeOfBidiOverrides() {
        assertEquals("Deploy ✓", safeTerminalTitle("  De\u202eploy\r\n\t✓\u0007  "))
        assertNull(safeTerminalTitle("\u2066\u2067\u2069"))
        assertNull(safeTerminalTitle("x".repeat(1025)))
        assertEquals("🌊".repeat(128), safeTerminalTitle("🌊".repeat(129)))
        assertNull(safeTerminalTitle("clone https://me:pass@example.invalid"))
        assertNull(safeTerminalTitle("building TOKEN=private"))
        assertNull(safeTerminalTitle("pass\u202eword=private"))
        assertNull(safeTerminalTitle("-----BEGIN OPENSSH PRIVATE KEY-----"))
    }

    @Test fun privateMessagesAreAllowlisted() {
        val supported = listOf("attention", "permission", "question", "auth", "completed", "failed")
        assertEquals(6, supported.mapNotNull(::terminalAlertText).toSet().size)
        assertNull(terminalAlertText("untrusted title"))
        assertNull(terminalAlertText("permission\nquestion"))
    }

    @Test fun staleReplayedAndForgedReceiptsCannotNavigate() {
        var now = 0L
        val inbox = AlertReceipts<String> { now }
        val owner = Any()
        var live = true
        val token = checkNotNull(inbox.issue(owner) { if (live) "original" else null })
        assertNull(inbox.redeem(token + "extra"))
        assertNull(inbox.issue(owner) { "duplicate" })
        live = false
        assertNull(inbox.redeem(token))
        live = true
        assertNull(inbox.redeem(token))
        val other = checkNotNull(inbox.issue(owner) { "tab" })
        assertEquals("tab", inbox.redeem(other))
        assertNull(inbox.redeem(other))
        val old = checkNotNull(inbox.issue(owner) { "expired" })
        now += AlertReceipts.LIFETIME
        assertNull(inbox.redeem(old))
    }

    @Test fun rateLimitAndOwnerInvalidation() {
        var now = 0L
        val inbox = AlertReceipts<Int> { now }
        val owners = List(11) { Any() }
        repeat(10) { i -> assertNotNull(inbox.issue(owners[i]) { i }) }
        inbox.ownedBy(owners.first()).forEach(inbox::drop)
        assertEquals(9, inbox.ownedBy(null).size)
        assertNull(inbox.issue(owners.last()) { 100 })
        now = 60_000
        assertNotNull(inbox.issue(owners.last()) { 100 })
    }
}
