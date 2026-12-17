/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale

import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.desktop.DesktopTarget
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.remote.TraditionalHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NovaScaleNavigationModelTest {
    @Test
    fun settingsChildrenReturnToTheirParentAfterSwitchingTabs() {
        val model = NovaScaleNavigationModel()
        val parents = listOf(
            AppDestination.TerminalAppearance to AppDestination.TerminalSettings,
            AppDestination.Versions to AppDestination.Source,
        ) + PackagedLegalDocument.entries.map { AppDestination.LegalDocument(it) to AppDestination.Source }
        for ((child, parent) in parents) {
            model.open(AppSection.SETTINGS, child)
            model.selectSection(AppSection.HOME)
            model.selectSection(AppSection.SETTINGS)
            assertEquals(parent, model.uiState.value.destination.settingsParent())
            assertNull(parent.settingsParent())
        }
        assertNull(AppDestination.BackgroundSettings.settingsParent())
    }

    @Test
    fun eachSectionRestoresItsOwnDestination() {
        val model = NovaScaleNavigationModel()
        val peer = testPeer("host")
        model.open(AppDestination.Files(peer))

        model.selectSection(AppSection.SETTINGS)
        assertEquals(AppSection.SETTINGS, model.uiState.value.section)
        assertNull(model.uiState.value.destination)

        model.open(AppDestination.Source)
        model.selectSection(AppSection.HOME)

        assertEquals(AppSection.HOME, model.uiState.value.section)
        assertEquals(AppDestination.Files(peer), model.uiState.value.destination)

        model.selectSection(AppSection.SETTINGS)
        assertEquals(AppSection.SETTINGS, model.uiState.value.section)
        assertEquals(AppDestination.Source, model.uiState.value.destination)
    }

    @Test
    fun openingAWindowCanSetItsOwningSectionAtomically() {
        val model = NovaScaleNavigationModel()

        model.open(AppSection.SETTINGS, AppDestination.Source)

        assertEquals(AppSection.SETTINGS, model.uiState.value.section)
        assertEquals(AppDestination.Source, model.uiState.value.destination)
        assertNull(model.uiState.value.destinationFor(AppSection.HOME))
    }

    @Test
    fun openingWithinOneSectionDoesNotChangeTheOtherStack() {
        val model = NovaScaleNavigationModel()
        val peer = testPeer("host")
        model.open(AppDestination.Host(peer))
        model.open(AppSection.SETTINGS, AppDestination.TerminalSettings)

        model.open(AppDestination.Source)

        assertEquals(AppDestination.Host(peer), model.uiState.value.destinationFor(AppSection.HOME))
        assertEquals(AppDestination.Source, model.uiState.value.destinationFor(AppSection.SETTINGS))
    }

    @Test
    fun resetClearsBothStacksAfterGlobalLogin() {
        val model = NovaScaleNavigationModel()
        val peer = testPeer("host")
        model.open(AppDestination.Host(peer))
        model.open(AppSection.SETTINGS, AppDestination.Source)

        model.resetToHome()

        assertEquals(NovaScaleNavigationState(), model.uiState.value)
    }

    @Test fun changingProfileClearsPeerDestinationsInEverySection() {
        val model = NovaScaleNavigationModel()
        model.bindProfile("a")
        model.open(AppDestination.Files(testPeer("same-id")))
        model.open(AppSection.SETTINGS, AppDestination.Tailnets)
        model.bindProfile("b")
        assertNull(model.uiState.value.homeDestination)
        assertEquals(AppDestination.Tailnets, model.uiState.value.settingsDestination)
    }

    @Test fun editingLoginServerKeepsSetupOpenWhileOldHostDestinationsAreCleared() {
        val model = NovaScaleNavigationModel()
        model.bindProfile("original")
        model.open(AppDestination.Host(testPeer("old-network")))
        model.open(AppSection.SETTINGS, AppDestination.Login)
        model.invalidateTailnetDestinations()
        model.bindProfile("replacement")
        assertEquals(AppDestination.Login, model.uiState.value.destination)
        assertNull(model.uiState.value.homeDestination)
    }

    @Test
    fun sshEditorLeavesTheCurrentSessionAndItsReturnPathInPlace() {
        val model = NovaScaleNavigationModel()
        val peer = testPeer("host")
        val terminal = AppDestination.Terminal(peer, "reattached", returnToHost = false)
        model.open(terminal)
        model.open(SshEditor.Tailnet(peer))
        assertEquals(terminal, model.uiState.value.destination)
        assertEquals(SshEditor.Tailnet(peer), model.uiState.value.editor)
        model.dismissEditor()
        assertNull(model.uiState.value.editor)
        assertEquals(terminal, model.uiState.value.destination)
    }

    @Test
    fun firstConnectionSetupIsDismissedByNavigationAndProfileChanges() {
        val model = NovaScaleNavigationModel()
        val peer = testPeer("host")
        model.bindProfile("original")
        model.open(AppDestination.Host(peer))
        model.open(tailnetHerdrDestination(peer, "original", hasSavedProfile = false, core = true))
        assertEquals(AppDestination.Host(peer), model.uiState.value.destination)
        assertEquals(SshEditor.Tailnet(peer, PendingHostAction.HERDR_CORE), model.uiState.value.editor)
        model.bindProfile("replacement")
        assertNull(model.uiState.value.editor)
        assertNull(model.uiState.value.destination)

        model.open(SshEditor.Traditional())
        model.open(AppSection.HOME, AppDestination.Files(peer))
        assertNull(model.uiState.value.editor)
        assertEquals(AppDestination.Files(peer), model.uiState.value.destination)
    }

    @Test
    fun desktopSetupStaysOnItsHostAndCannotReopenOverAnotherScreen() {
        val model = NovaScaleNavigationModel()
        val host = AppDestination.Host(testPeer("host"))
        val target = DesktopTarget.discovered(host.peer, "profile")
        model.open(host)
        val before = model.uiState.value
        model.openDesktop(target)
        assertEquals(before.copy(desktop = target), model.uiState.value)
        model.dismissDesktop()
        assertEquals(before, model.uiState.value)

        model.openDesktop(target)
        model.selectSection(AppSection.SETTINGS)
        assertNull(model.uiState.value.desktop)
        model.selectSection(AppSection.HOME)
        assertEquals(before, model.uiState.value)
        model.openDesktop(target)
        model.open(AppSection.HOME, AppDestination.Host(testPeer("other")))
        model.openDesktop(target)
        assertNull(model.uiState.value.desktop)
    }

    @Test
    fun changingProfileDropsRoutedDesktopButKeepsAnIndependentDirectViewer() {
        val model = NovaScaleNavigationModel()
        model.bindProfile("a")
        val host = AppDestination.TraditionalHostDetail(TraditionalHost("saved", "Lab"))
        val direct = DesktopTarget.saved(host.host, RemoteConnectionConfig(host = "lab.example", transport = SshTransport.DIRECT))
        model.open(host)
        model.openDesktop(direct)
        model.bindProfile("b")
        assertEquals(host, model.uiState.value.destination)
        assertEquals(direct, model.uiState.value.desktop)

        model.openDesktop(direct.copy(transport = SshTransport.TAILNET, profile = "b"))
        model.bindProfile("c")
        assertNull(model.uiState.value.desktop)
        assertNull(model.uiState.value.destination)
        val peer = testPeer("host")
        model.open(AppDestination.Host(peer))
        model.openDesktop(DesktopTarget.discovered(peer, "c"))
        model.bindProfile("d")
        assertNull(model.uiState.value.desktop)
        assertNull(model.uiState.value.destination)
    }

    private fun testPeer(id: String) = TailnetPeer(
        stableNodeId = id,
        displayName = id,
        dnsName = "$id.example",
        addresses = listOf("100.64.0.1"),
        online = true,
        sshAvailable = true,
    )
}
