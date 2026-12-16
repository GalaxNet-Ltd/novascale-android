/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import cc.galaxnet.novascale.safeTerminalTitle
import org.json.JSONObject

/** Memory only. The system intent carries an opaque receipt, never a server-provided identifier. */
internal data class HerdrAlertTarget(
    val sessionId: Long,
    val coreTarget: HerdrCoreTarget? = null,
    val bootId: String = "",
    val paneId: String = "",
)

internal typealias HerdrAlertCallback = (target: HerdrAlertTarget, reason: String, title: String?) -> Unit

/**
 * Native subscriptions establish silent baselines and compare every transition before coalescing
 * display updates. Recheck the live destination and sequence here, never the rendered agent text.
 */
internal class HerdrAlerts(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Pending(val target: HerdrAlertTarget, val reason: String, val eventTitle: String?, val created: Long)
    private val pending = ArrayDeque<Pending>()
    private val recent = linkedMapOf<Pair<HerdrAlertTarget, String>, Long>()

    fun clear() {
        pending.clear()
        recent.clear()
    }

    fun tui(session: Long, navigation: HerdrNavigation, payload: JSONObject,
        presented: Boolean = false,
        emit: HerdrAlertCallback) {
        val boot = payload.opt("bootId") as? String ?: return
        val pane = payload.opt("paneId") as? String ?: return
        if (boot.isBlank() || boot != navigation.bootId || !navigation.hasPane(pane)) return
        if ((payload.opt("reason") as? String) !in setOf("completed", "attention")) return
        projection(session, navigation, presented, emit)
        deliver(HerdrAlertTarget(session, bootId = boot, paneId = pane), "", payload) { target, reason ->
            if (presented && navigation.isFocused(pane)) return@deliver
            val eventTitle = safeTerminalTitle(payload.opt("title") as? String)
            if (navigation.ready) emit(target, reason, eventTitle ?: navigation.paneTitle(pane))
            else if (pending.size < 8) pending.addLast(Pending(target, reason, eventTitle, clock()))
        }
    }

    // A new snapshot can identify the correct pane before the matching surface
    // authorizes navigation. Wait only for a live, ready projection. Never carry
    // a pending alert across a missing pane, reconnect or foreground viewing.
    fun projection(session: Long, navigation: HerdrNavigation, presented: Boolean,
        emit: HerdrAlertCallback) {
        if (pending.isEmpty()) return
        val now = clock()
        repeat(pending.size) {
            val item = pending.removeFirstOrNull() ?: return
            val target = item.target
            if (target.sessionId != session || target.bootId != navigation.bootId ||
                !navigation.hasPane(target.paneId) || now - item.created >= 5_000 ||
                (presented && navigation.isFocused(target.paneId))) return@repeat
            if (navigation.ready) emit(target, item.reason, item.eventTitle ?: navigation.paneTitle(target.paneId))
            else pending.addLast(item)
        }
    }

    fun core(session: Long, inventory: HerdrCoreInventory, payload: JSONObject,
        emit: HerdrAlertCallback) {
        val terminal = payload.opt("terminalId") as? String ?: return
        val target = inventory.target(terminal) ?: return
        if (payload.opt("coreId") != target.coreId ||
            payload.has("machineCoreId") != (target.machineCoreId != null) ||
            payload.opt("machineCoreId") != target.machineCoreId) return
        val record = payload.opt("recordId") as? String ?: return
        if (record.toByteArray().size > 256 || record.any(Char::isISOControl)) return
        deliver(HerdrAlertTarget(session, coreTarget = target), record, payload) { destination, reason ->
            // The inventory's highest-priority status can belong to a different record.
            val title = safeTerminalTitle(payload.opt("title") as? String)
                ?: safeTerminalTitle(inventory.byId[terminal]?.title)
            emit(destination, reason, title)
        }
    }

    private fun deliver(destination: HerdrAlertTarget, record: String, payload: JSONObject,
        emit: (HerdrAlertTarget, String) -> Unit) {
        val reason = payload.opt("reason") as? String ?: return
        if (reason !in setOf("attention", "permission", "auth", "question", "completed", "failed")) return
        val sequence = payload.opt("sequence")
        if (sequence !is Long && sequence !is Int) return
        val next = payload.optLong("sequence", 0)
        val key = destination to record
        if (next <= (recent[key] ?: 0L)) return
        recent.remove(key)
        if (recent.size >= 128) recent.remove(recent.keys.first())
        recent[key] = next
        emit(destination, reason)
    }
}
