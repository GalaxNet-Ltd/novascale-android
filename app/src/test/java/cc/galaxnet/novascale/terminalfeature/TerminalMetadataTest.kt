// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import cc.galaxnet.novascale.terminalfeature.TerminalCommandProgress.State
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalMetadataTest {
    private val metadata = TerminalMetadata()
    private val target = ShellInputTarget(11, 2)

    private fun report(progress: String, percent: Any? = null, title: Any? = null): JSONObject =
        JSONObject().put("shellEpoch", target.epoch).put("progress", progress).put("percent", percent).put("title", title)

    @Test fun defaultsAndMasterSwitchRespectIndependentPreferences() {
        val defaults = TerminalSettings()
        assertTrue(defaults.remoteTitlesEnabled && defaults.commandProgressEnabled)
        val hidden = defaults.copy(advancedTerminalIntegration = false).normalized()
        assertFalse(hidden.remoteTitlesEnabled || hidden.commandProgressEnabled)
        assertTrue(hidden.showRemoteTitles && hidden.showCommandProgress)
        val titles = defaults.copy(showCommandProgress = false)
        assertTrue(titles.remoteTitlesEnabled && !titles.commandProgressEnabled)
        val progress = defaults.copy(showRemoteTitles = false)
        assertTrue(!progress.remoteTitlesEnabled && progress.commandProgressEnabled)
    }

    @Test fun staleTransportEpochAndDetachedShellCannotPublish() {
        metadata.accept(11, target, report("normal", 25, "Build"))
        val stale = report("error", 90, "Expired")
        metadata.accept(10, target, stale)
        metadata.accept(11, null, stale)
        metadata.accept(11, target, stale.put("shellEpoch", 1))
        metadata.accept(11, target, stale.put("shellEpoch", "2"))
        assertEquals("Build", metadata.title.value)
        assertEquals(TerminalCommandProgress(State.Running, 25), metadata.progress.value)
        metadata.clear()
        assertNull(metadata.title.value)
        assertNull(metadata.progress.value)
    }

    @Test fun fullStateReplacesBothFieldsAndKeepsTitlesPlain() {
        metadata.accept(11, target, report("normal", 0, "  Build\n  client\u202e "))
        assertEquals("Build client", metadata.title.value)
        assertEquals(TerminalCommandProgress(State.Running, 0), metadata.progress.value)
        metadata.accept(11, target, report("paused", 67L, "token=private"))
        assertNull(metadata.title.value)
        assertEquals(TerminalCommandProgress(State.Paused, 67), metadata.progress.value)
        metadata.accept(11, target, report("error", title = JSONObject.NULL))
        assertEquals(TerminalCommandProgress(State.Error, null), metadata.progress.value)
        assertNull(metadata.title.value)
        metadata.accept(11, target, report("none", title = "Shell"))
        assertNull(metadata.progress.value)
        assertEquals("Shell", metadata.title.value)
        metadata.accept(11, target, report("unknown"))
        assertNull(metadata.title.value)
        assertNull(metadata.progress.value)
    }

    @Test fun invalidOrAbsentPercentIsNeverDisplayedAsDeterminate() {
        for (value in listOf(null, -1, 101, 1.5, "25", Long.MAX_VALUE)) {
            metadata.accept(11, target, report("normal", value))
            assertEquals(TerminalCommandProgress(State.Indeterminate, null), metadata.progress.value)
        }
        metadata.accept(11, target, report("normal", 100))
        assertEquals(TerminalCommandProgress(State.Running, 100), metadata.progress.value)
        metadata.accept(11, target, report("indeterminate", 100))
        assertEquals(TerminalCommandProgress(State.Indeterminate, null), metadata.progress.value)
    }
}
