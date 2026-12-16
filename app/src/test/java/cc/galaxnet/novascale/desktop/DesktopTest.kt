// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.remote.TraditionalHost
import org.junit.Assert.*
import org.junit.Test

class DesktopTest {
    private val peer = TailnetPeer("stable", "host", "host.invalid", listOf("100.64.0.1"), true, true,
        nodeKeyDigest = "a".repeat(64))

    @Test fun routeRequiresUniqueAddressAndCurrentKey() {
        val target = DesktopTarget.discovered(peer, "p")
        assertTrue(target.matches(listOf(peer)))
        assertFalse(target.matches(listOf(peer, peer.copy(stableNodeId = "other"))))
        assertFalse(target.matches(listOf(peer.copy(addresses = listOf("100.64.0.2")))))
        assertFalse(target.matches(listOf(peer.copy(nodeKeyDigest = "b".repeat(64)))))
        assertFalse(target.matches(listOf(peer.copy(stableNodeId = "other"))))
        assertFalse(DesktopTarget.discovered(peer.copy(nodeKeyDigest = null), "p").matches(listOf(peer)))
        val id = target.identity(21118)
        assertFalse(id.contains("host"))
        assertNotEquals(id, target.copy(profile = "q").identity(21118))
        assertNotEquals(id, target.copy(peerDigest = "b".repeat(64)).identity(21118))
        assertNotEquals(id, target.identity(21119))
    }

    @Test fun savedRouteBindsAddressAndTransportWithoutReusingSshCredentials() {
        val config = RemoteConnectionConfig(host = "host", username = "ssh", password = "secret", tailnetProfileId = "p")
        val target = DesktopTarget.saved(TraditionalHost("id", "saved"), config)
        assertTrue(target.matches(config.copy(port = "23")))
        assertFalse(target.matches(config.copy(tailnetProfileId = "q")))
        assertFalse(target.matches(config.copy(host = "old")))
        assertFalse(target.matches(config.copy(transport = SshTransport.DIRECT)))
        assertEquals("", target.route(21118).password)
        assertEquals("", target.route(21118).username)
        assertEquals("21118", target.route(21118).port)
    }

    @Test fun letterboxZoomAndPanUseTheSameRemoteCoordinates() {
        val view = DesktopViewport()
        assertNull(view.map(0f, 0f))
        view.fit(1000, 1000, 1920, 960)
        assertEquals(.5f to .5f, view.map(500f, 500f))
        assertNull(view.map(500f, 249f))
        assertEquals(0f to 0f, view.map(-2f, 120f, true))
        val start = view.map(250f, 500f)
        view.zoom(8f, 250f, 500f, 0f, 0f)
        assertEquals(start, view.map(250f, 500f))
        assertEquals(4_000f, view.width)
        view.zoom(1f, 0f, 0f, 10_000f, -10_000f)
        assertEquals(0f to 1f, view.map(0f, 1000f))
        view.zoom(.01f, 0f, 0f, 0f, 0f)
        assertEquals(.5f to .5f, view.map(500f, 500f))
        assertNull(view.map(Float.NaN, 0f))
    }
}
