/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

/** A terminal can appear in multiple spaces, and two tabs can have the same label. */
internal sealed interface CorePickerRow {
    val key: String

    class Terminal(val terminal: HerdrCoreTerminal, group: String) : CorePickerRow {
        override val key = "$group/terminal/${terminal.id}"
    }

    class Space(val space: HerdrCoreSpace) : CorePickerRow {
        // The machine alias cannot contain '/'. Space IDs are opaque, so prefix their length.
        override val key = "space/${space.machine.orEmpty()}/${space.id.length}:${space.id}"
    }

    class Tab(val tab: HerdrCoreSpaceTab, group: String, index: Int) : CorePickerRow {
        override val key = "$group/tab/$index"
    }

    class Machine(val machine: HerdrCoreMachine) : CorePickerRow {
        override val key = "machine/${machine.id}"
    }
}

internal fun HerdrCoreTerminal.pinLabel(): String = if (label == id) id else "$label ($id)"

/** Reserve space for the list at large font sizes. Confirmation and TalkBack keep the full host. */
internal fun String.coreHostForAction(): String {
    if (codePointCount(0, length) <= 16) return this
    return substring(0, offsetByCodePoints(0, 9)) + "…" + substring(offsetByCodePoints(length, -6))
}

internal fun HerdrCoreInventory.pickerRows(section: CoreSection, pins: Set<String>): List<CorePickerRow> = buildList {
    when (section) {
        CoreSection.SPACES -> {
            val placed = spaces.flatMap { it.tabs.flatMap(HerdrCoreSpaceTab::terminals) }.toSet()
            val unplaced = terminals.filter { it.id !in placed && it.spaceId != null }
                .groupBy { it.machineCoreId to it.spaceId }
            for (space in spaces) {
                val heading = CorePickerRow.Space(space)
                add(heading)
                for ((index, tab) in space.tabs.withIndex()) {
                    if (tab.terminals.isEmpty()) continue
                    val title = CorePickerRow.Tab(tab, heading.key, index)
                    add(title)
                    for (id in tab.terminals) byId[id]?.let { add(CorePickerRow.Terminal(it, title.key)) }
                }
                for (terminal in unplaced[space.machineCoreId to space.id].orEmpty()) {
                    add(CorePickerRow.Terminal(terminal, heading.key))
                }
            }
        }
        CoreSection.MACHINES -> {
            val byMachine = terminals.groupBy { it.machineCoreId }
            for (machine in machines) {
                val heading = CorePickerRow.Machine(machine)
                add(heading)
                for (terminal in byMachine[machine.id].orEmpty()) {
                    if (terminal.id.substringBefore('/') == machine.name) add(CorePickerRow.Terminal(terminal, heading.key))
                }
            }
        }
        CoreSection.TERMINALS -> terminals.sortedByDescending { it.id in pins }
            .forEach { add(CorePickerRow.Terminal(it, section.name)) }
        CoreSection.INBOX -> inbox.forEach { add(CorePickerRow.Terminal(it, section.name)) }
        CoreSection.PINNED -> terminals.filter { it.id in pins }
            .forEach { add(CorePickerRow.Terminal(it, section.name)) }
    }
}
