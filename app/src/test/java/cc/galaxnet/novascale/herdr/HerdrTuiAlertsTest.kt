// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.herdr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HerdrTuiAlertsTest {
    private var time = 0L
    private val alerts = HerdrAlerts { time }
    private val nav = HerdrNavigation(
        ready = true, bootId = "boot", focusedPaneId = "p",
        agents = listOf(HerdrAgent("p", "w", "t", "name", "done", true)),
    )
    private val waiting = nav.copy(ready = false)
    private val emitted = mutableListOf<Pair<HerdrAlertTarget, String>>()
    private val titles = mutableListOf<String?>()
    private val receive: HerdrAlertCallback = { target, reason, title ->
        emitted += target to reason
        titles += title
    }

    private fun report(sequence: Long, reason: String = "completed") = JSONObject()
        .put("bootId", "boot").put("paneId", "p").put("reason", reason).put("sequence", sequence)

    @Test fun matchingSurfaceReleasesOneDeferredCompletion() {
        repeat(2) { alerts.tui(1, waiting, report(1), emit = receive) }
        alerts.projection(1, waiting, false, receive)
        assertTrue(emitted.isEmpty())
        repeat(2) { alerts.projection(1, nav, false, receive) }
        alerts.tui(1, nav, report(1), emit = receive)
        assertEquals(listOf(HerdrAlertTarget(1, bootId = "boot", paneId = "p") to "completed"), emitted)
    }

    @Test fun deferredAlertReadsOnlyTheMatchingPaneTitleWhenTheFrameIsReady() {
        val projection = JSONObject("""{
            "boot_id":"boot","ready":false,"focused_pane_id":"other",
            "agents":[{"pane_id":"other","title":"Unrelated title"},
                {"pane_id":"p","name":"Agent label","title":"Earlier title","terminal_title_stripped":"Task title"}]
        }""")
        alerts.tui(1, HerdrNavigation.parse(projection), report(1), emit = receive)
        projection.getJSONArray("agents").getJSONObject(1).remove("title")
        val ready = HerdrNavigation.parse(projection.put("ready", true))
        alerts.projection(1, ready, false, receive)
        alerts.tui(1, waiting, report(2).put("title", "Explicit title"), emit = receive)
        alerts.projection(1, ready, false, receive)
        alerts.tui(1, nav, report(3).put("msg", "Private message"), emit = receive)
        val sensitive = nav.copy(agents = listOf(nav.agents.single().copy(title = "password=fixture")))
        alerts.tui(1, sensitive, report(4), emit = receive)
        assertEquals(listOf("Task title", "Explicit title", null, null), titles)
        assertEquals(1, emitted.map { it.first }.distinct().size)
    }

    @Test fun detachedRetiredMissingAndExpiredTargetsNeverReplay() {
        alerts.tui(1, waiting, report(1), emit = receive)
        alerts.projection(1, waiting.copy(agents = emptyList()), false, receive)
        alerts.projection(1, nav, false, receive)
        alerts.tui(1, waiting, report(2), emit = receive)
        alerts.projection(1, nav.copy(bootId = "restart"), false, receive)
        alerts.tui(1, waiting, report(3), emit = receive)
        alerts.projection(2, nav, false, receive)
        alerts.tui(1, waiting, report(4), emit = receive)
        time += 5_000
        alerts.projection(1, nav, false, receive)
        alerts.tui(1, waiting, report(5), emit = receive)
        alerts.clear()
        alerts.projection(1, nav, false, receive)
        assertTrue(emitted.isEmpty())
    }

    @Test fun suppressViewedPaneAtReceiptAndWhileWaitingForTheFrame() {
        alerts.tui(1, waiting, report(1), presented = true, emit = receive)
        alerts.projection(1, nav, false, receive)
        alerts.tui(1, waiting, report(2), emit = receive)
        alerts.projection(1, nav, true, receive)
        alerts.projection(1, nav, false, receive)
        assertTrue(emitted.isEmpty())
        alerts.tui(1, nav.copy(focusedPaneId = "other"), report(3, "attention"), presented = true, emit = receive)
        assertEquals("attention", emitted.single().second)
    }

    @Test fun paneOnlyNotificationUsesTheProjectedIdentityAndFocusCapability() {
        val projection = HerdrNavigation.parse(JSONObject("""{
            "boot_id":"boot","ready":true,"methods":["pane.focus"],
            "panes":[{"pane_id":"p"}],"focused_pane_id":"p"
        }"""))
        assertTrue(projection.isFocused("p"))
        assertTrue(projection.allows(HerdrAction("pane.focus", "p")))
        assertFalse(projection.allows(HerdrAction("pane.focus", "gone")))
        alerts.tui(1, projection, report(1, "custom"), emit = receive)
        alerts.tui(1, projection, report(2, "attention"), emit = receive)
        assertEquals("attention", emitted.single().second)
    }
}
