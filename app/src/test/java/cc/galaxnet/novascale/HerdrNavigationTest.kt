/* NovaScale for Android. Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale

import cc.galaxnet.novascale.core.TailnetPeer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class HerdrNavigationTest {
    private val peer = TailnetPeer("node-1", "Build host", "host.example", listOf("100.64.0.5"), true, true)

    @Test
    fun unsavedSshConfigurationRetainsHerdrAsThePendingAction() {
        assertEquals(
            SshEditor.Tailnet(peer, PendingHostAction.HERDR),
            tailnetHerdrDestination(peer, "profile", hasSavedProfile = false),
        )
    }

    @Test
    fun savedSshConfigurationOpensStableProfileScopedHerdrController() {
        val destination = tailnetHerdrDestination(peer, "profile", hasSavedProfile = true)
        assertEquals(AppDestination.Herdr(peer, tailnetHerdrKey("profile", peer)), destination)
        assertNotEquals(tailnetHerdrKey("profile", peer), tailnetHerdrKey("other-profile", peer))
    }

    @Test
    fun coreHasIndependentControllersAndSurvivesSshSetup() {
        assertEquals(SshEditor.Tailnet(peer, PendingHostAction.HERDR_CORE),
            tailnetHerdrDestination(peer, "profile", hasSavedProfile = false, core = true))
        val key = tailnetHerdrKey("profile", peer)
        val core = tailnetHerdrDestination(peer, "profile", hasSavedProfile = true, core = true)
        assertEquals(AppDestination.Herdr(peer, herdrProviderKey(key, true), core = true), core)
        assertNotEquals(key, herdrProviderKey(key, true))
        assertNotEquals(herdrProviderKey("direct", true), herdrProviderKey("direct", false))
        assertNotEquals(core, tailnetHerdrDestination(peer, "other", hasSavedProfile = true, core = true))
    }
}
