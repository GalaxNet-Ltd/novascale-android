// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.herdr

import org.junit.Assert.*
import org.junit.Test

class HerdrShareTest {
    @Test fun sharesNeverOfferStoppedSessionsOrProposeNewNames() {
        val list = listOf(HerdrRemoteSession("default", false, true),
            HerdrRemoteSession("build", true, false), HerdrRemoteSession("gone", false, false))
        assertEquals(listOf("build"), herdrSessionOptions(list, "new", existingOnly = true).map { it.name })
        assertTrue(herdrSessionOptions(emptyList(), "default", existingOnly = true).isEmpty())
    }

    @Test fun aTuiShareRequiresTheChosenSessionAndAnIdentifiedPane() {
        val choice = HerdrShareChoice(sessionName = "build")
        val frame = HerdrInputTarget(1, 4)
        val target = HerdrUploadTarget(null, frame, "boot", "pane")
        assertTrue(choice.accepts(target, "build"))
        assertFalse(choice.accepts(target, "other"))
        assertFalse(choice.accepts(target.copy(paneId = ""), "build"))
        assertFalse(choice.accepts(target.copy(bootId = ""), "build"))
        choice.bind(target, "build", null)
        assertNull(choice.bound)
        choice.bind(target, "build", frame)
        val different = target.copy(frame = frame.copy(sessionId = 7), paneId = "other")
        choice.bind(different, "build", different.frame)
        assertEquals(target, choice.bound)
        assertFalse(choice.accepts(different, "build"))
        val retained = HerdrShareChoice(retained = target)
        assertTrue(retained.accepts(target.copy(frame = frame.copy(epoch = 5)), "build"))
        assertFalse(retained.accepts(target.copy(paneId = "other"), "build"))
    }

    @Test fun mutableCoreTitlesCannotRedirectSharingToAnotherMachineOrTerminal() {
        val terminal = HerdrCoreTarget("hub", "relay/t1", "machine")
        val choice = HerdrShareChoice(terminal)
        val target = HerdrUploadTarget(terminal, HerdrInputTarget(10, 1))
        assertTrue(choice.accepts(target, "Running"))
        assertTrue(choice.accepts(target, "Done"))
        assertFalse(choice.accepts(target.copy(terminal = terminal.copy(machineCoreId = "other")), "Done"))
        assertFalse(choice.accepts(target.copy(terminal = terminal.copy(terminalId = "relay/t2")), "Done"))
        assertFalse(choice.accepts(target.copy(terminal = terminal.copy(coreId = "other")), "Done"))
        assertFalse(choice.accepts(null, "Done"))
    }
}
