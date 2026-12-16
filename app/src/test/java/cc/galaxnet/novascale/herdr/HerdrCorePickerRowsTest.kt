/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HerdrCorePickerRowsTest {
    private val local = HerdrCoreTerminal("t1", "shell", spaceId = "primary")
    private val unplaced = HerdrCoreTerminal("t2", "t2", spaceId = "primary",
        status = HerdrCoreStatus("working", null, null, null, null))
    private val remote = HerdrCoreTerminal("build/t1", "shell", "worker", spaceId = "primary",
        status = HerdrCoreStatus("blocked", "permission", null, null, null))
    private val inventory = HerdrCoreInventory(
        coreId = "local", canCreate = true, terminals = listOf(local, unplaced, remote),
        machines = listOf(HerdrCoreMachine("build", "worker", "connected")),
        spaces = listOf(
            HerdrCoreSpace("primary", "Development", null, null, null,
                List(2) { HerdrCoreSpaceTab("Shell", listOf(local.id)) }),
            HerdrCoreSpace("primary", "Development", null, "build", "worker", emptyList()),
        ),
    )

    private fun terminals(section: CoreSection, vararg pins: String) =
        inventory.pickerRows(section, pins.toSet()).filterIsInstance<CorePickerRow.Terminal>()

    @Test fun pinsDisambiguateSameNameAndReorderWithoutChangingKeys() {
        assertEquals("shell (t1)", local.pinLabel())
        assertEquals("shell (build/t1)", remote.pinLabel())
        assertEquals("t2", unplaced.pinLabel())
        val before = terminals(CoreSection.TERMINALS)
        val after = terminals(CoreSection.TERMINALS, remote.id)
        assertEquals(listOf(remote, local, unplaced), after.map { it.terminal })
        assertEquals(before.associate { it.terminal to it.key }, after.associate { it.terminal to it.key })
        assertEquals(remote, terminals(CoreSection.PINNED, remote.id).single().terminal)
        assertTrue(terminals(CoreSection.PINNED, "missing").isEmpty())
    }

    @Test fun spaceRowsSupportRepeatedTabsAndUnplacedTerminalsOnSeparateMachines() {
        val rows = inventory.pickerRows(CoreSection.SPACES, emptySet())
        assertEquals(rows.size, rows.map { it.key }.distinct().size)
        val groups = rows.filterIsInstance<CorePickerRow.Space>()
        assertEquals(listOf(null, "worker"), groups.map { it.space.machineCoreId })
        assertEquals(listOf(local, local, unplaced, remote), terminals(CoreSection.SPACES).map { it.terminal })
        assertEquals(remote, terminals(CoreSection.MACHINES).single().terminal)
    }

    @Test fun inboxPreservesAttentionPriorityEvenWhenWorkingTerminalIsPinned() {
        assertEquals(listOf(remote, unplaced), terminals(CoreSection.INBOX, unplaced.id).map { it.terminal })
    }

    @Test fun machineActionBoundsLongHostNamesWithoutSplittingUnicode() {
        assertEquals("studio-linux", "studio-linux".coreHostForAction())
        assertEquals("hosting-🚀…💻.test", "hosting-🚀-development-💻.test".coreHostForAction())
    }
}
