/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HerdrCoreInventoryTest {
    private fun inventory(vararg ids: String, create: Boolean = true, core: String = "core-A") =
        JSONObject().put("coreId", core).put("canCreate", create).put("terminals", JSONArray().apply {
            ids.forEach { put(JSONObject().put("id", it).put("label", "shared label")) }
        })

    private fun ready(id: String, core: String = "core-A") =
        JSONObject().put("coreId", core).put("terminalId", id)

    @Test fun exactTargetRequiresBothIdsAcrossInventoryChanges() {
        val first = HerdrCoreInventory.parse(inventory("t1", "t1b"))!!
        assertNull(first.selection("shared label"))
        val attach = first.selection("t1b")!!
        assertNull(attach.confirm(ready("t1")))
        assertNull(attach.confirm(ready("t1b", "core-B")))
        val target = attach.confirm(ready("t1b"))!!
        assertEquals(HerdrCoreTarget("core-A", "t1b"), target)
        assertNull(HerdrCoreInventory.parse(inventory("t1b", core = "core-B"))!!.reattach(target))
        assertNull(HerdrCoreInventory.parse(inventory("t1"))!!.reattach(target))
        val refreshed = HerdrCoreInventory.parse(inventory("t1", "t1b"))!!
        assertNotSame(attach.inventory, refreshed)
        assertEquals("t1b", refreshed.reattach(target)!!.terminalId)
    }

    @Test fun creationNeedsPermissionAndAConfirmedNewLocalAddress() {
        assertNull(HerdrCoreInventory.parse(inventory(create = false))!!.selection(null))
        val create = HerdrCoreInventory.parse(inventory("t1"))!!.selection(null)!!
        assertNull(create.confirm(null))
        assertNull(create.confirm(ready("t1")))
        assertNull(create.confirm(ready("t2", "other")))
        assertNull(create.confirm(ready("alias/t2")))
        val target = create.confirm(ready("t2"))!!
        val current = HerdrCoreInventory.parse(inventory("t2", create = false))!!
        assertEquals("t2", current.reattach(target)!!.terminalId)
    }

    @Test fun malformedOrAmbiguousInventoryCannotAuthorizeSelection() {
        listOf("", "t0", "t00", "t1a", "t2A", "t1\n", "t123456789", "other/t1", "1").forEach {
            assertNull(it, HerdrCoreInventory.parse(inventory(it)))
        }
        assertNull(HerdrCoreInventory.parse(inventory("t1", "t1")))
        assertNull(HerdrCoreInventory.parse(inventory(core = "猫".repeat(86))))
        assertNull(HerdrCoreInventory.parse(inventory(core = "bad\nid")))
        assertNull(HerdrCoreInventory.parse(inventory().put("canCreate", "true")))
        assertNull(HerdrCoreInventory.parse(inventory().put("coreId", 5)))
        assertNull(HerdrCoreInventory.parse(inventory(*(1..1025).map { "t$it" }.toTypedArray())))
        val sanitized = inventory("t99")
        sanitized.getJSONArray("terminals").getJSONObject(0).put("label", " \u202E\n")
        assertEquals("t99", HerdrCoreInventory.parse(sanitized)!!.terminals.single().label)
    }

    @Test fun onlyDiscoveryOrAbsoluteExecutableIsAllowed() {
        assertTrue(isValidHerdrCoreExecutable(""))
        assertTrue(isValidHerdrCoreExecutable("/opt/my tools/hc"))
        listOf("hc", ".", "/", "/tmp/\u0000", "/tmp/hc\n", "/" + "猫".repeat(1365)).forEach {
            assertFalse(isValidHerdrCoreExecutable(it))
        }
    }

    @Test fun admissionSeparatesProvidersAndRetainsLegacyVisitDigest() {
        val config = RemoteConnectionConfig("example.org", SshTransport.DIRECT, username = "tester")
        val tui = herdrVisitIdentity(config, "hostA", "", "t1")
        assertEquals("7d7ac4b5472af9bf609078ba18e2cdc2b43f513009ac4e0146b38cc53d6a31dd", tui)
        val core = herdrVisitIdentity(config, "hostA", "", "t1", "core-A")
        assertNotEquals(tui, core)
        assertNotEquals(core, herdrVisitIdentity(config, "hostA", "", "t1", "core-B"))
        assertNotEquals(core, herdrVisitIdentity(config, "hostA", "", "t2", "core-A"))
        assertTrue(config.sameCoreDestination(config.copy(password = "changed")))
        assertFalse(config.sameCoreDestination(config.copy(username = "other")))
        assertFalse(config.sameCoreDestination(config.copy(transport = SshTransport.TAILNET)))
        assertFalse(config.sameCoreDestination(config.copy(tailnetProfileId = "other")))
    }

    @Test fun fastHistoryFlingDoesNotFillTheInputQueueOrCrossEpochs() = runTest {
        val received = mutableListOf<Pair<Int, HerdrInputTarget>>()
        val current = HerdrInputTarget(7, 4)
        val replacement = current.copy(epoch = 5)
        val dispatcher = HerdrInputDispatcher(
            backgroundScope, { _, _ -> true }, { fail("Unexpected send error") },
            StandardTestDispatcher(testScheduler), deliverScroll = { rows, target -> received.add(rows to target) },
        )
        repeat(800) { assertTrue(dispatcher.offerScroll(-1, current)) }
        assertTrue(dispatcher.offer("a".toByteArray(), current))
        runCurrent()
        assertEquals(listOf(-800 to current), received)
        assertTrue(dispatcher.offerScroll(20, current))
        assertTrue(dispatcher.offerScroll(-3, replacement))
        runCurrent()
        assertEquals(-3 to replacement, received.last())
        dispatcher.stop()
        assertFalse(dispatcher.offerScroll(1, replacement))
    }

    @Test fun queueDoesNotReplayOrDeliverCancelledCreation() = runTest {
        val calls = mutableListOf<HerdrCoreSelection>()
        val dispatcher = HerdrInputDispatcher(
            backgroundScope, { _, _ -> true }, { fail("Unexpected send error") },
            StandardTestDispatcher(testScheduler), deliverCore = { calls.add(it) },
        )
        val first = HerdrCoreInventory.parse(inventory("t1"))!!.selection("t1")!!
        assertTrue(dispatcher.offerCore(first))
        runCurrent()
        assertEquals(listOf(first), calls)
        assertTrue(dispatcher.offerCore(HerdrCoreInventory.parse(inventory())!!.selection(null)!!))
        dispatcher.stop()
        runCurrent()
        assertEquals(listOf(first), calls)
    }
}
