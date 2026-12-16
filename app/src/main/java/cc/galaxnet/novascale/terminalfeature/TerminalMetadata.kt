// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import cc.galaxnet.novascale.safeTerminalTitle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal data class TerminalCommandProgress(val state: State, val percent: Int?) {
    enum class State { Running, Indeterminate, Paused, Error }
}

/** Ephemeral PTY state. Keep title and progress updates out of the terminal frame and session lists. */
internal class TerminalMetadata {
    private val mutableTitle = MutableStateFlow<String?>(null)
    private val mutableProgress = MutableStateFlow<TerminalCommandProgress?>(null)
    val title = mutableTitle.asStateFlow()
    val progress = mutableProgress.asStateFlow()

    fun clear() {
        mutableTitle.value = null
        mutableProgress.value = null
    }

    fun accept(sessionId: Long, target: ShellInputTarget?, payload: JSONObject) {
        if (target == null || sessionId != target.sessionId || payload.integer("shellEpoch") != target.epoch) return

        // Each event replaces both fields, including explicit clears and absent values.
        mutableTitle.value = safeTerminalTitle(payload.opt("title") as? String)
        val percent = payload.integer("percent")?.takeIf { it in 0L..100L }?.toInt()
        val state = when (payload.opt("progress")) {
            "normal" -> if (percent != null) TerminalCommandProgress.State.Running else TerminalCommandProgress.State.Indeterminate
            "indeterminate" -> TerminalCommandProgress.State.Indeterminate
            "paused" -> TerminalCommandProgress.State.Paused
            "error" -> TerminalCommandProgress.State.Error
            else -> null
        }
        mutableProgress.value = state?.let {
            TerminalCommandProgress(it, if (it == TerminalCommandProgress.State.Indeterminate) null else percent)
        }
    }

    private fun JSONObject.integer(key: String): Long? = when (val value = opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }
}
