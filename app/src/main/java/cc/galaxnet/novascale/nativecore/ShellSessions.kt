// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.nativecore

import org.json.JSONObject

internal enum class ShellTool(val wireName: String) {
    PLAIN("plain"),
    TMUX("tmux"),
    HERDR("herdr"),
}

/** The last confirmed attachment belongs to one live tab. A retry can never request creation. */
internal data class ShellTarget(val tool: ShellTool, val name: String = "") {
    fun toJson(): JSONObject = JSONObject().put("tool", tool.wireName).put("name", name)

    companion object {
        val plain = ShellTarget(ShellTool.PLAIN)

        fun fromReady(payload: JSONObject?): ShellTarget {
            val tool = ShellTool.entries.firstOrNull { it.wireName == payload?.optString("tool") }
            val name = payload?.optString("name").orEmpty()
            return if (tool == null || tool == ShellTool.PLAIN || name.isEmpty()) plain else ShellTarget(tool, name)
        }
    }
}

internal data class ShellOptions(
    val tmux: Boolean = false,
    val herdr: Boolean = false,
    val tmuxPath: String = "",
    val herdrPath: String = "",
    val resume: ShellTarget? = null,
) {
    val enabled get() = tmux || herdr

    fun toSettingsJson(): JSONObject = JSONObject()
        .put("tmux", tmux).put("herdr", herdr)
        .put("tmuxPath", tmuxPath).put("herdrPath", herdrPath)

    fun toRequestJson(): JSONObject = toSettingsJson().apply {
        resume?.let { put("resume", it.toJson()) }
    }

    companion object {
        fun fromSettings(document: JSONObject?) = ShellOptions(
            tmux = document?.optBoolean("tmux") == true,
            herdr = document?.optBoolean("herdr") == true,
            tmuxPath = document?.optString("tmuxPath").orEmpty(),
            herdrPath = document?.optString("herdrPath").orEmpty(),
        )

        fun validPath(path: String): Boolean = path.isEmpty() ||
            (path.startsWith('/') && path.length > 1 && path.toByteArray().size < 4096 && path.none(Char::isISOControl))
    }
}

/** The presence of an empty list means the tool is installed and can create a session. */
internal data class ShellChoices(
    val sessions: Map<ShellTool, List<String>>,
    val failure: String? = null,
) {
    companion object {
        fun parse(payload: JSONObject?): ShellChoices {
            val sessions = buildMap {
                for (tool in listOf(ShellTool.TMUX, ShellTool.HERDR)) {
                    val names = payload?.optJSONArray(tool.wireName) ?: continue
                    put(tool, List(names.length()) { names.getString(it) })
                }
            }
            return ShellChoices(sessions, payload?.optString("failure")?.ifBlank { null })
        }
    }
}
