/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import java.security.MessageDigest
import org.json.JSONObject

internal fun isValidHerdrCoreExecutable(path: String): Boolean =
    path.isEmpty() || (path.startsWith('/') && path.toByteArray().size in 2..4095 && path.none(Char::isISOControl))

internal fun RemoteConnectionConfig.sameCoreDestination(other: RemoteConnectionConfig): Boolean =
    transport == other.transport && tailnetProfileId == other.tailnetProfileId &&
        host.trim() == other.host.trim() && port == other.port && username.trim() == other.username.trim()

private val terminalIdPattern = Regex("t[1-9][0-9bcdfghjkmnpqrstvwxyz]{0,7}")

internal data class HerdrCoreTerminal(
    val id: String, val label: String, val machineCoreId: String? = null, val title: String? = null,
    val cwd: String? = null, val spaceId: String? = null, val status: HerdrCoreStatus? = null,
)
internal data class HerdrCoreTarget(val coreId: String, val terminalId: String, val machineCoreId: String? = null)

internal data class HerdrCoreStatus(val state: String, val kind: String?, val app: String?, val title: String?, val message: String?) {
    val priority get() = when (state) {
        "blocked", "error" -> 0
        "done" -> 1
        "working" -> 2
        else -> 3
    }
}
internal data class HerdrCoreMachine(val name: String, val id: String, val state: String)
internal data class HerdrCoreSpaceTab(val name: String, val terminals: List<String>)
internal data class HerdrCoreSpace(
    val id: String, val name: String, val folder: String?, val machine: String?, val machineCoreId: String?,
    val tabs: List<HerdrCoreSpaceTab>,
)
internal data class HerdrCoreCreation(val name: String? = null, val cwd: String? = null, val spaceId: String? = null)

private val aliasPattern = Regex("[A-Za-z0-9._-]{1,32}")
private val namePattern = Regex("[a-z0-9._-]{1,32}")
private fun String.validId(max: Int = 256) = isNotEmpty() && toByteArray().size <= max &&
    none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
private fun String.validCore() = validId() && '/' !in this && none(Char::isWhitespace)
private fun String.prefix(limit: Int) = if (length <= limit) this
    else take(offsetByCodePoints(0, minOf(limit, codePointCount(0, length))))
private fun JSONObject.text(key: String, limit: Int = 128): String? =
    (opt(key) as? String)?.prefix(limit)?.filterNot {
        it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029'
    }?.trim()?.takeIf(String::isNotBlank)

private fun JSONObject.directory(key: String) =
    (opt(key) as? String)?.takeIf { it.startsWith('/') && it.validId(4095) }

/** A picker action belongs to this exact publication, even when the next inventory looks identical. */
internal class HerdrCoreInventory(
    val coreId: String,
    val canCreate: Boolean,
    val terminals: List<HerdrCoreTerminal>,
    val machines: List<HerdrCoreMachine> = emptyList(),
    val spaces: List<HerdrCoreSpace> = emptyList(),
    val canUpload: Boolean = false,
) {
    val byId = terminals.associateBy { it.id }
    val inbox = terminals.filter { it.status != null }.sortedBy { it.status?.priority }
    fun target(id: String) = byId[id]?.let { HerdrCoreTarget(coreId, id, it.machineCoreId) }
    fun selection(terminalId: String?, epoch: Long = 0L, creation: HerdrCoreCreation? = null): HerdrCoreSelection? {
        if (epoch < 0 || terminalId == null && !canCreate) return null
        if (terminalId != null && (terminalId !in byId || creation != null)) return null
        if (creation?.spaceId != null && spaces.none { it.id == creation.spaceId && it.machineCoreId == null }) return null
        if (creation?.name != null && !namePattern.matches(creation.name)) return null
        if (creation?.cwd != null && (!creation.cwd.startsWith('/') || !creation.cwd.validId(4095))) return null
        return HerdrCoreSelection(this, terminalId, epoch, creation)
    }

    fun reattach(target: HerdrCoreTarget): HerdrCoreSelection? =
        if (target == this.target(target.terminalId)) selection(target.terminalId) else null

    fun creationDefaults(source: HerdrCoreTarget?, space: HerdrCoreSpace? = null): HerdrCoreCreation {
        val local = source?.takeIf { it.machineCoreId == null && target(it.terminalId) == it }?.let { byId[it.terminalId] }
        val memberships = spaces.filter { candidate -> local != null && candidate.machine == null &&
            candidate.tabs.any { local.id in it.terminals } }
        val inferred = memberships.singleOrNull() ?: if (memberships.isEmpty()) spaces.firstOrNull {
            it.machine == null && it.id == local?.spaceId
        } else null
        val chosen = space ?: inferred
        val dir = local?.cwd?.takeIf { space == null || space == inferred || space in memberships } ?: chosen?.folder
        return HerdrCoreCreation(cwd = dir, spaceId = chosen?.id)
    }

    companion object {
        fun parse(payload: JSONObject?): HerdrCoreInventory? {
            payload ?: return null
            val coreId = payload.opt("coreId") as? String ?: return null
            if (!coreId.validCore()) return null
            val canCreate = payload.opt("canCreate") as? Boolean ?: return null
            val machines = mutableMapOf<String, HerdrCoreMachine>()
            val idsByMachine = mutableSetOf<String>()
            val registered = payload.optJSONArray("machines")
            if ((registered?.length() ?: 0) > 64) return null
            for (i in 0 until (registered?.length() ?: 0)) {
                val item = registered?.optJSONObject(i) ?: return null
                val alias = item.opt("name") as? String ?: return null
                val id = item.opt("id") as? String ?: return null
                val state = item.opt("state") as? String ?: return null
                if (!aliasPattern.matches(alias) || !id.validCore() || alias in machines ||
                    id == coreId || !idsByMachine.add(id) || item.opt("temporary") == true ||
                    state !in setOf("connected", "connecting", "needs_login", "unreachable")) return null
                machines[alias] = HerdrCoreMachine(alias, id, state)
            }
            val array = payload.optJSONArray("terminals") ?: return null
            if (array.length() > 1024) return null
            val seen = mutableSetOf<String>()
            val terminals = ArrayList<HerdrCoreTerminal>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return null
                val id = item.opt("id") as? String ?: return null
                if (!terminalIdPattern.matches(id.substringAfter('/')) || !seen.add(id)) return null
                val machineId = if (item.has("machineCoreId")) item.opt("machineCoreId") as? String ?: return null else null
                if ('/' in id) {
                    val owner = machines[id.substringBefore('/')]
                    if (owner == null || owner.id != machineId || owner.state != "connected") return null
                } else if (machineId != null) return null
                val label = item.opt("label") as? String ?: return null
                if (label.length > 256 || label.codePointCount(0, label.length) > 128) return null
                val display = item.text("label") ?: id
                val status = item.optJSONObject("status")?.let { report ->
                    val state = report.text("state", 32) ?: return@let null
                    HerdrCoreStatus(state, report.text("kind", 32), report.text("app", 64),
                        report.text("title"), report.text("msg", 240))
                }
                terminals.add(HerdrCoreTerminal(id, display, machineId, item.text("title"),
                    item.directory("cwd"), (item.opt("spaceId") as? String)?.takeIf { it.validId() }, status))
            }
            val layouts = payload.optJSONArray("spaces")
            if ((layouts?.length() ?: 0) > 1024) return null
            val spaces = mutableListOf<HerdrCoreSpace>()
            val ids = mutableSetOf<Pair<String?, String>>()
            var remaining = 4096
            for (index in 0 until (layouts?.length() ?: 0)) {
                val item = layouts?.optJSONObject(index) ?: return null
                val id = item.opt("id") as? String ?: return null
                val alias = if (item.has("machine")) item.opt("machine") as? String ?: return null else null
                val machineId = if (item.has("machineCoreId")) item.opt("machineCoreId") as? String ?: return null else null
                if (!id.validId() || !ids.add(alias to id)) return null
                if (alias != null && (machineId == null || machines[alias]?.id != machineId || machines[alias]?.state != "connected")) return null
                if (alias == null && machineId != null) return null
                val groups = mutableListOf<HerdrCoreSpaceTab>()
                val tabs = item.optJSONArray("tabs")
                for (i in 0 until (tabs?.length() ?: 0)) {
                    if (--remaining < 0) return null
                    val tab = tabs?.optJSONObject(i) ?: return null
                    val addresses = tab.optJSONArray("terminals") ?: continue
                    val rows = mutableListOf<String>()
                    for (j in 0 until addresses.length()) {
                        if (--remaining < 0) return null
                        val raw = addresses.opt(j) as? String ?: return null
                        val address = if (alias != null && '/' !in raw) "$alias/$raw" else raw
                        if (address in seen && address.substringBefore('/', "") == alias.orEmpty()) rows += address
                    }
                    groups += HerdrCoreSpaceTab(tab.text("name") ?: (i + 1).toString(), rows.distinct())
                }
                spaces += HerdrCoreSpace(id, item.text("name") ?: id, item.directory("folder"), alias, machineId, groups)
            }
            return HerdrCoreInventory(coreId, canCreate, terminals, machines.values.toList(), spaces,
                payload.opt("canUpload") == true)
        }
    }
}

/** Null is an explicit create request. Only a verified first frame produces a reconnectable target. */
internal class HerdrCoreSelection(val inventory: HerdrCoreInventory, val terminalId: String?,
    val epoch: Long = 0L, val creation: HerdrCoreCreation? = null) {
    val coreId get() = inventory.coreId
    val machineCoreId get() = terminalId?.let { inventory.byId[it]?.machineCoreId }

    /** A status update during quota admission can refresh rows without changing authority. */
    fun revalidate(latest: HerdrCoreInventory?): HerdrCoreSelection? {
        if (latest === inventory) return this
        if (latest == null || latest.coreId != coreId) return null
        if (terminalId != null && inventory.target(terminalId) != latest.target(terminalId)) return null
        creation?.spaceId?.let { space ->
            fun folder(rows: HerdrCoreInventory) = rows.spaces.firstOrNull { it.id == space && it.machine == null }?.folder
            if (folder(inventory) != folder(latest)) return null
        }
        return latest.selection(terminalId, epoch, creation)
    }

    fun confirm(payload: JSONObject?): HerdrCoreTarget? {
        payload ?: return null
        val id = payload.opt("terminalId") as? String ?: return null
        if (payload.opt("coreId") != coreId || !terminalIdPattern.matches(id.substringAfter('/'))) return null
        if (payload.has("machineCoreId") != (machineCoreId != null) || payload.opt("machineCoreId") != machineCoreId) return null
        if (terminalId == null && '/' in id) return null
        if (terminalId != null && terminalId != id) return null
        if (terminalId == null && inventory.terminals.any { it.id == id }) return null
        return HerdrCoreTarget(coreId, id, machineCoreId)
    }
}

/** Keep the original TUI field order. Core adds a provider and the server's persistent identity. */
internal fun herdrVisitIdentity(
    config: RemoteConnectionConfig,
    hostIdentity: String,
    executable: String,
    name: String,
    coreId: String? = null,
    machineCoreId: String? = null,
): String {
    val host = listOf(config.transport.name, config.tailnetProfileId.orEmpty(), hostIdentity,
        config.host.trim(), config.portNumber.toString(), config.username.trim())
    val target = if (coreId == null) listOf(executable.ifBlank { "herdr" }, name)
        else listOfNotNull("herdr-core", executable.ifBlank { "hc" }, coreId, machineCoreId, name)
    val encoded = (host + target).joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray()).joinToString("") { "%02x".format(it) }
}
