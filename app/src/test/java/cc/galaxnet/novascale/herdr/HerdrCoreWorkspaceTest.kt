/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.terminalfeature.upload.CORE_AND_IMAGE_LIMIT
import cc.galaxnet.novascale.terminalfeature.upload.UploadTooLarge
import cc.galaxnet.novascale.terminalfeature.upload.coreUploadReceipt
import cc.galaxnet.novascale.terminalfeature.upload.stageCoreDocument
import cc.galaxnet.novascale.terminalfeature.upload.validUploadFileName
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HerdrCoreWorkspaceTest {
    private fun rows() = JSONObject("""
        {
          "coreId":"local", "canCreate":true, "canUpload":true,
          "machines":[{"name":"lab","id":"worker","state":"connected"}],
          "spaces":[
            {"id":"s1","name":"Editor","folder":"/project","tabs":[
                {"name":"Review","terminals":["t1","lab/t1","t1","t4"]}]},
            {"id":"s2","name":"Build","folder":"/other","tabs":[]},
            {"id":"s3","name":"CI","folder":"/service","machine":"lab","machineCoreId":"worker",
                "tabs":[{"name":"Tests","terminals":["lab/t1","t1"]}]}
          ],
          "terminals":[
            {"id":"t1","label":"Editor","cwd":"/project/subdir","status":{"state":"working"}},
            {"id":"t2","label":"Logs","status":{"state":"done","title":"Tests"}},
            {"id":"lab/t1","label":"Editor","machineCoreId":"worker","cwd":"/service/app",
              "status":{"state":"blocked","kind":"permission","msg":"Access requested"}}
          ]
        }
    """)
    private fun inventory() = checkNotNull(HerdrCoreInventory.parse(rows()))

    @Test fun relayRequiresMatchingAliasAndStableOwnershipOnSelectionRevalidationAndFirstFrame() {
        val inventory = inventory()
        val target = HerdrCoreTarget("local", "lab/t1", "worker")
        assertEquals(target, inventory.target("lab/t1"))
        val request = inventory.selection("lab/t1", epoch = 9)!!
        assertEquals(9L, request.revalidate(inventory())!!.epoch)
        val frame = JSONObject().put("coreId", "local").put("terminalId", "lab/t1")
        assertNull(request.confirm(frame))
        assertNull(request.confirm(frame.put("machineCoreId", "other")))
        assertEquals(target, request.confirm(frame.put("machineCoreId", "worker")))
        assertNull(request.confirm(frame.put("terminalId", "t1")))
        val replaced = HerdrCoreInventory.parse(JSONObject(rows().toString().replace("worker", "other")))!!
        assertNull(replaced.reattach(target))
        assertNull(request.revalidate(replaced))
        assertNotEquals(corePinKey("A", target), corePinKey("A", replaced.target("lab/t1")!!))
        assertNotEquals(corePinKey("A", target), corePinKey("B", target))
        assertNotEquals(corePinKey("A", target), corePinKey("A", inventory.target("t1")!!))
    }

    @Test fun registrationMustBeConnectedUniquePermanentAndDistinctFromTheLocalServer() {
        for ((field, value) in listOf("name" to "lab/other", "id" to "local", "id" to "wrong",
            "state" to "unreachable", "state" to "unknown", "temporary" to true)) {
            val body = rows()
            body.getJSONArray("machines").getJSONObject(0).put(field, value)
            assertNull(field, HerdrCoreInventory.parse(body))
        }
        val malformedOwner = rows()
        malformedOwner.getJSONArray("terminals").getJSONObject(0).put("machineCoreId", 17)
        assertNull(HerdrCoreInventory.parse(malformedOwner))
        val local = inventory().selection("t1")!!
        assertNull(local.confirm(JSONObject("""{"coreId":"local","terminalId":"t1","machineCoreId":17}""")))
        val duplicate = rows()
        duplicate.getJSONArray("machines").put(JSONObject("""{"name":"alias","id":"worker","state":"connected"}"""))
        assertNull(HerdrCoreInventory.parse(duplicate))
    }

    @Test fun spacesOnlyGroupAuthoritativeLiveRowsAndInboxRanksBlockedWorkFirst() {
        val inventory = inventory()
        assertTrue(inventory.canUpload)
        assertEquals(listOf("t1"), inventory.spaces[0].tabs.single().terminals)
        assertEquals(listOf("lab/t1"), inventory.spaces[2].tabs.single().terminals)
        assertEquals(listOf("lab/t1", "t2", "t1"), inventory.inbox.map { it.id })
        assertEquals("permission", inventory.inbox[0].status!!.kind)
        assertEquals("Access requested", inventory.inbox[0].status!!.message)
        assertEquals("Tests", inventory.inbox[1].status!!.title)
    }

    @Test fun creationInheritsOnlyMatchingLocalSpaceAndValidatesNameAndAbsoluteDirectory() {
        val rows = inventory()
        val local = rows.target("t1")
        val defaults = HerdrCoreCreation(cwd = "/project/subdir", spaceId = "s1")
        assertEquals(defaults, rows.creationDefaults(local))
        assertEquals(HerdrCoreCreation(cwd = "/other", spaceId = "s2"), rows.creationDefaults(local, rows.spaces[1]))
        assertEquals(HerdrCoreCreation(), rows.creationDefaults(rows.target("lab/t1")))
        assertEquals(HerdrCoreCreation(), rows.creationDefaults(HerdrCoreTarget("foreign", "t1")))
        assertNull(rows.selection(null, creation = defaults.copy(spaceId = "s3")))
        assertNull(rows.selection(null, creation = defaults.copy(spaceId = "missing")))
        assertNull(rows.selection("t2", creation = defaults))
        assertNull(rows.selection("t2", epoch = -1L))
        assertNull(rows.selection(null, creation = defaults.copy(cwd = "relative")))
        assertNull(rows.selection(null, creation = defaults.copy(cwd = "/tmp/\n")))
        assertNull(rows.selection(null, creation = defaults.copy(cwd = "/" + "猫".repeat(1365))))
        for (bad in listOf("", "a b", "Some", "a".repeat(33), "../shell", "1\n")) {
            assertNull(rows.selection(null, creation = defaults.copy(name = bad)))
        }
        val creation = rows.selection(null, 3L, defaults.copy(name = "shell_1.test-2"))!!
        val changed = this.rows()
        changed.getJSONArray("spaces").getJSONObject(0).put("folder", "/different")
        assertNull(creation.revalidate(HerdrCoreInventory.parse(changed)))
        assertNull(creation.revalidate(HerdrCoreInventory.parse(this.rows().put("canCreate", false))))
    }

    @Test fun documentsHandleSizeWithoutTrustingTheProviderAndStopOnCancellation() {
        val sink = object : OutputStream() {
            var copied = 0
            override fun write(b: Int) { copied++ }
            override fun write(b: ByteArray, off: Int, len: Int) { copied += len }
        }
        val bytes = ByteArray(CORE_AND_IMAGE_LIMIT + 1)
        assertEquals(CORE_AND_IMAGE_LIMIT.toLong(),
            stageCoreDocument(ByteArrayInputStream(bytes, 0, CORE_AND_IMAGE_LIMIT), sink) { })
        assertEquals(CORE_AND_IMAGE_LIMIT, sink.copied)
        sink.copied = 0
        assertTrue(runCatching {
            stageCoreDocument(ByteArrayInputStream(bytes), sink) { }
        }.exceptionOrNull() is UploadTooLarge)
        assertTrue(sink.copied <= CORE_AND_IMAGE_LIMIT)
        sink.copied = 0
        assertTrue(runCatching {
            stageCoreDocument(ByteArrayInputStream(bytes), sink) { if (sink.copied > 0) throw CancellationException() }
        }.exceptionOrNull() is CancellationException)
        assertTrue(sink.copied in 1 until CORE_AND_IMAGE_LIMIT)
        for (bad in listOf("", " ", ".", "..", "/etc", "x\\y", "receipt\n", "a\u202eb", "猫".repeat(86))) {
            assertFalse(validUploadFileName(bad))
        }
        assertTrue(validUploadFileName("测试 result.pdf"))
    }

    @Test fun receiptMustConfirmExactByteCountAndAnUnambiguousPath() {
        val receipt = JSONObject().put("ok", true).put("bytes", 7).put("path", "/files/project.txt")
        assertEquals("/files/project.txt", coreUploadReceipt(receipt, 7).path)
        assertNull(coreUploadReceipt(receipt, 6).path)
        for (bad in listOf("", "/", "./receipt", "/file\n", "/file\u202e", "/a".repeat(2048))) {
            assertEquals(R.string.herdr_core_upload_unknown, coreUploadReceipt(receipt.put("path", bad), 7).error)
        }
        assertNull(coreUploadReceipt(receipt.put("path", "/valid").put("ok", false), 7).path)
    }

    @Test fun coreAlertsAreSequenceScopedToIndividualVerifiedRecordsAndNeverForwardMessages() {
        val handler = HerdrAlerts()
        val received = mutableListOf<Pair<HerdrAlertTarget, String>>()
        val payload = JSONObject("""{"coreId":"local","terminalId":"lab/t1","machineCoreId":"worker",
            "recordId":"","reason":"permission","sequence":2,"app":"untrusted","msg":"private"}""")
        fun deliver(data: JSONObject = payload) {
            handler.core(11, inventory(), data) { to, reason, title ->
                assertNull(title)
                received += to to reason
            }
        }
        deliver()
        deliver()
        deliver(payload.put("sequence", 1))
        deliver(payload.put("sequence", 2).put("recordId", "child"))
        deliver(payload.put("recordId", "").put("sequence", 3))
        deliver(payload.put("sequence", 4).put("reason", "auth"))
        deliver(payload.put("sequence", 5).put("reason", "unknown"))
        deliver(payload.put("reason", "completed").put("machineCoreId", "other"))
        deliver(payload.put("machineCoreId", "worker").put("coreId", "different"))
        deliver(payload.put("coreId", "local").put("terminalId", "lab/t3"))
        assertEquals(listOf("permission", "permission", "permission", "auth"), received.map { it.second })
        assertEquals(listOf(HerdrAlertTarget(11, HerdrCoreTarget("local", "lab/t1", "worker"))),
            received.map { it.first }.distinct())
        handler.clear()
        deliver(payload.put("terminalId", "lab/t1").put("sequence", 2))
        assertEquals("completed", received.last().second)
    }

    @Test fun coreTitleComesFromTheExactRecordOrItsOwnTerminal() {
        val data = rows()
        data.getJSONArray("terminals").getJSONObject(0).put("title", "Other terminal")
        data.getJSONArray("terminals").getJSONObject(2).put("title", "Remote terminal")
        val inventory = checkNotNull(HerdrCoreInventory.parse(data))
        val alerts = HerdrAlerts()
        val titles = mutableListOf<String?>()
        val event = JSONObject("""{"coreId":"local","terminalId":"lab/t1","machineCoreId":"worker",
            "recordId":"child","reason":"completed","sequence":1,"title":"Child job","msg":"private"}""")
        fun deliver() = alerts.core(11, inventory, event) { _, _, title -> titles += title }
        deliver()
        event.put("sequence", 2).put("title", "  ")
        deliver()
        // t2 has a status title belonging to a different record and no terminal title.
        event.remove("machineCoreId")
        event.put("terminalId", "t2").put("title", 42)
        deliver()
        assertEquals(listOf("Child job", "Remote terminal", null), titles)
    }

    @Test fun tuiAlertsRequireTheCurrentProjectionBootPaneAndAnIncreasingSequence() {
        val handler = HerdrAlerts()
        val events = mutableListOf<HerdrAlertTarget>()
        val nav = HerdrNavigation(true, "boot", agents = listOf(HerdrAgent("p", "w", "t", "name", "done", false)))
        val data = JSONObject("""{"bootId":"boot","paneId":"p","reason":"completed","sequence":2}""")
        fun deliver(projection: HerdrNavigation = nav) {
            handler.tui(7, projection, data) { target, _, _ -> events += target }
        }
        deliver(nav.copy(ready = false))
        deliver(nav.copy(bootId = "different"))
        deliver(nav.copy(agents = emptyList()))
        assertTrue(events.isEmpty())
        repeat(2) { deliver() }
        data.put("sequence", 1)
        deliver()
        data.put("sequence", 3)
        deliver()
        assertEquals(List(2) { HerdrAlertTarget(7L, bootId = "boot", paneId = "p") }, events)
    }
}
