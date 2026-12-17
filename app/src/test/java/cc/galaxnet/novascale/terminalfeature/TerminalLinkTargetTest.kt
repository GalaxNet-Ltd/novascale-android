// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import cc.galaxnet.novascale.terminalfeature.TerminalLinkTarget.Kind
import org.junit.Assert.*
import org.junit.Test

class TerminalLinkTargetTest {
    @Test fun actionsRequireExplicitSupportedSchemes() {
        assertEquals(Kind.WEB, TerminalLinkTarget.parse("HTTPS://[::1]:3000/文?q=x#l")?.kind)
        assertEquals(Kind.MAIL, TerminalLinkTarget.parse("mailto:team@example.org?subject=A%20B")?.kind)
        listOf("intent://app", "javascript:alert(1)", "data:text/plain,1", "ssh://server", "content://files/a")
            .forEach { assertEquals(Kind.COPY_ONLY, TerminalLinkTarget.parse(it)?.kind) }
        val limit = "https://a/" + "文".repeat(1362)
        assertEquals(4096, limit.toByteArray().size)
        assertNotNull(TerminalLinkTarget.parse(limit))
        assertNull(TerminalLinkTarget.parse(limit + "a"))
    }

    @Test fun filePathsDecodeOnceAndNeverRedirectTheSshConnection() {
        val link = requireNotNull(TerminalLinkTarget.parse("file://BOX/tmp/文%20a%252Fb%23c#L10"))
        assertEquals(Kind.FILE, link.kind)
        assertEquals("/tmp/文 a%2Fb#c", link.path)
        assertFalse(link.sftpDestination("box", emptyList())!!.needsConfirmation)
        assertFalse(link.sftpDestination("100.64.0.1", listOf("box"))!!.needsConfirmation)
        assertTrue(link.sftpDestination("box.evil", emptyList())!!.needsConfirmation)
        assertEquals("/tmp", TerminalLinkTarget.parse("file:///tmp/")?.path)
        assertEquals("/", TerminalLinkTarget.parse("file:///")?.path)
        for (uri in listOf("file://localhost/src", "file:///src")) {
            assertFalse(TerminalLinkTarget.parse(uri)!!.sftpDestination("box", emptyList())!!.needsConfirmation)
        }
    }

    @Test fun shellHostnameCanDifferFromTheVerifiedSshAddress() {
        val link = requireNotNull(TerminalLinkTarget.parse("file://local-mac/Users/demo/hello%20world.txt#L2"))
        val destination = requireNotNull(link.sftpDestination("dev.tail.example", listOf("dev", "100.64.0.1")))
        assertEquals("dev.tail.example", destination.address)
        assertTrue(destination.needsConfirmation)
        assertEquals("/Users/demo/hello world.txt", link.path)
        assertNull(link.sftpDestination(null, listOf("local-mac")))
        assertNull(link.sftpDestination("", emptyList()))
    }

    @Test fun inAppBrowserKeepsTheWebDestinationAndBlocksLocalAddresses() {
        for (raw in listOf("https://example.org/docs", "http://dev:8080/health?q=a%20b#top")) {
            assertEquals(raw, TerminalLinkTarget.parse(raw)!!.browserAddress())
        }
        for (raw in listOf("http://127.0.0.1:8080/health", "http://localhost/", "http://[::1]/", "file:///src")) {
            assertNull(TerminalLinkTarget.parse(raw)!!.browserAddress())
        }
    }

    @Test fun rejectAmbiguousAuthoritiesControlsAndMalformedPaths() {
        listOf("www.example.org", "https:///x", "https://a@b", "http://a:0", "https://a:65536",
            "https://a\\@b/", "https://a/a\nb", "https://x/\u202eabc", "https://x/%E2%80%AEabc",
            "mailto:?foo", "mailto:user@example.org?subject=hi%0d%0aBcc:x",
            "file:relative", "file://u@host/tmp", "file://host:42/a", "file://host/tmp?query",
            "file:////other/a", "file:///%00", "file:///abc%zz", "file:///a/%2e%2e/b",
            "file:///a/%ff", "file:///a%0a").forEach { assertNull(it, TerminalLinkTarget.parse(it)) }
    }
}
