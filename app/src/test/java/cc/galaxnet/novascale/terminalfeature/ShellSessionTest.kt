// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import cc.galaxnet.novascale.nativecore.ShellChoices
import cc.galaxnet.novascale.nativecore.ShellOptions
import cc.galaxnet.novascale.nativecore.ShellTarget
import cc.galaxnet.novascale.nativecore.ShellTool
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellSessionTest {
    private val profile = RemoteConnectionConfig(
        host = "dev.example", username = "dev", tailnetProfileId = "lab",
        shellOptions = ShellOptions(tmux = true, herdr = true, tmuxPath = "/opt/bin/tmux"),
    )

    @Test fun legacyProfilesAndNonTerminalRequestsLeaveDiscoveryOff() {
        val defaults = ShellOptions.fromSettings(null)
        assertFalse(defaults.enabled)
        val request = profile.request(null)
        assertFalse(JSONObject(request.toJson()).has("shellOptions"))
        assertFalse(JSONObject(request.copy(shellOptions = defaults).toJson()).has("shellOptions"))
    }

    @Test fun resumeIsEphemeralAndCanOnlyAttach() {
        val target = ShellTarget(ShellTool.TMUX, "work 'one'")
        val options = profile.shellOptions.copy(resume = target)
        val request = profile.request(null).copy(shellOptions = options)
        val resume = JSONObject(request.toJson()).getJSONObject("shellOptions").getJSONObject("resume")
        assertEquals(target, ShellTarget.fromReady(resume))
        assertFalse(resume.has("create"))
        assertEquals(profile.shellOptions, ShellOptions.fromSettings(options.toSettingsJson()))
        assertEquals(ShellTarget.plain, ShellTarget.fromReady(null))
        assertEquals(ShellTarget.plain, ShellTarget.fromReady(JSONObject("""{"tool":"plain","shellEpoch":1}""")))
    }

    @Test fun changedRouteOrIdentityCannotReuseAnotherTabsTarget() {
        assertTrue(profile.sameShellDestination(profile.copy(password = "new")))
        assertFalse(profile.sameShellDestination(null))
        assertFalse(profile.sameShellDestination(profile.copy(host = "elsewhere.example")))
        assertFalse(profile.sameShellDestination(profile.copy(username = "other")))
        assertFalse(profile.sameShellDestination(profile.copy(transport = SshTransport.DIRECT)))
        assertFalse(profile.sameShellDestination(profile.copy(tailnetProfileId = "work")))
        assertFalse(profile.sameShellDestination(profile.copy(port = "2222")))
        assertFalse(profile.sameShellDestination(profile.copy(shellOptions = ShellOptions())))
    }

    @Test fun installedToolsRemainAvailableForCreationAndErrorsStayTyped() {
        val choices = ShellChoices.parse(JSONObject("""{"tmux":[],"failure":"missing"}"""))
        assertTrue(choices.sessions.getValue(ShellTool.TMUX).isEmpty())
        assertNull(choices.sessions[ShellTool.HERDR])
        assertEquals("missing", choices.failure)
        val running = ShellChoices.parse(JSONObject("""{"tmux":["dev"],"herdr":["dev"]}"""))
        assertEquals(listOf("dev"), running.sessions[ShellTool.HERDR])
        assertEquals(listOf("dev"), running.sessions[ShellTool.TMUX])
    }

    @Test fun validateProgramPathsAndToolSpecificSessionNames() {
        assertTrue(ShellOptions.validPath(""))
        assertTrue(ShellOptions.validPath("/opt/local tools/bin/tmux"))
        for (bad in listOf("/", "relative", "/tmp/path\ncmd", "/tmp/\u0000", "/" + "界".repeat(1500))) {
            assertFalse(ShellOptions.validPath(bad))
        }
        assertTrue(ShellTool.TMUX.validNewName("build 'one'"))
        for (bad in listOf("", " ", "a.b", "a:b", "a\\b", "abc\n", "界".repeat(86))) {
            assertFalse(ShellTool.TMUX.validNewName(bad))
        }
        assertTrue(ShellTool.HERDR.validNewName("work.1"))
        assertFalse(ShellTool.HERDR.validNewName("../bad"))
        assertFalse(ShellTool.HERDR.validNewName("x".repeat(65)))
        assertFalse(ShellTool.PLAIN.validNewName("session"))
    }
}
