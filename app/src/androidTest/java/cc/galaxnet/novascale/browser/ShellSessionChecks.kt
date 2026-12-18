// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.WindowManager
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.nativecore.NativeEvent
import cc.galaxnet.novascale.nativecore.NativeSession
import cc.galaxnet.novascale.nativecore.NativeSessionRequest
import cc.galaxnet.novascale.nativecore.ShellChoices
import cc.galaxnet.novascale.nativecore.ShellOptions
import cc.galaxnet.novascale.nativecore.ShellTarget
import cc.galaxnet.novascale.nativecore.ShellTool
import cc.galaxnet.novascale.nativecore.SshAuthentication
import cc.galaxnet.novascale.remote.KnownHostStore
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.terminalfeature.TerminalConnectionController
import cc.galaxnet.novascale.terminalfeature.TerminalLifecycle
import java.lang.reflect.Proxy
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Drives the isolated SSH host created by scripts/test-ssh-shell.py. */
internal object ShellSessionChecks {
    fun checkPicker(test: Instrumentation, activity: ProxyTestActivity) {
        test.runOnMainSync { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        ShellPickerUiChecks(test, activity).run()
    }

    fun run(test: Instrumentation, activity: ProxyTestActivity, port: Int, fingerprint: String, herdrName: String) {
        require(port in 1..65535 && fingerprint.startsWith("SHA256:"))
        fun open(user: String, options: ShellOptions? = null): NativeSession {
            val start = NativeSession.prepareSsh(
                NativeSessionRequest(
                    host = "ssh-fixture.invalid", username = user,
                    authentication = SshAuthentication.None, expectedHostKey = fingerprint,
                    shellOptions = options,
                ),
            )
            val owned = Socket("127.0.0.1", port).use { socket ->
                // API 28 can alias the original Socket until the descriptor is duplicated.
                ParcelFileDescriptor.fromSocket(socket).use { it.dup() }
            }
            return owned.use { start(it.detachFd()) }
        }

        val options = ShellOptions(tmux = true, herdr = true, tmuxPath = "/fixture/tmux", herdrPath = "/fixture/herdr")
        val tmux = ShellTarget(ShellTool.TMUX, "work demo")
        val herdr = ShellTarget(ShellTool.HERDR, herdrName)
        open("plain").use { it.exitPlainShell() }
        open("alerts").use { session ->
            session.await("ready")
            for ((progress, ack) in listOf(42 to "M", 27 to "N")) {
                val update = checkNotNull(session.await("terminal_metadata").payload)
                check(update.getLong("shellEpoch") == 0L && update.getString("title") == "Deploy")
                check(update.getString("progress") == "normal" && update.getInt("percent") == progress)
                check(session.sendInput(ack.toByteArray()))
            }
            val reasons = mutableListOf<String>()
            val titles = mutableListOf<String>()
            while (reasons.size < 3) {
                val payload = checkNotNull(session.await("program_alert").payload)
                check(listOf("private", "cHJpdmF0ZQ==", "build", "msg").none { it in payload.toString() })
                val batch = payload.getJSONArray("reasons")
                val labels = payload.getJSONArray("titles")
                check(labels.length() == batch.length())
                repeat(batch.length()) {
                    reasons.add(batch.getString(it))
                    titles.add(labels.getString(it))
                }
            }
            check(reasons == listOf("permission", "completed", "failed"))
            check(titles == listOf("Plan", "Deploy", "Cleanup"))
            check(session.sendInput("exit\r".toByteArray()))
            check(session.await("closed").exitStatus == 0)
        }
        open("plain", options.copy(resume = ShellTarget.plain)).use { it.exitPlainShell() }
        open("missing", ShellOptions(tmux = true, tmuxPath = "/missing/tmux")).use { it.exitPlainShell() }
        open("fixture", options).use { session ->
            val choices = ShellChoices.parse(session.await("shell_choices").payload)
            check(choices.sessions[ShellTool.TMUX] == listOf(tmux.name))
            check(choices.sessions[ShellTool.HERDR] == listOf(herdr.name))
            check(session.selectShell(tmux))
            session.detach(tmux, "\u0002d")
        }
        open("fixture", options.copy(resume = tmux)).use { it.detach(tmux, "\u0002d") }
        open("fixture", options.copy(resume = tmux.copy(name = "gone"))).use { session ->
            val choices = ShellChoices.parse(session.await("shell_choices").payload)
            check(choices.failure == "missing")
            check(session.selectShell(ShellTarget.plain))
            session.exitPlainShell()
        }
        open("fixture", options).use { session ->
            session.await("shell_choices")
            check(session.selectShell(herdr))
            session.detach(herdr, "\u0002q")
        }
        open("herdr-alerts", options.copy(tmux = false)).use { session ->
            session.await("shell_choices")
            check(session.selectShell(herdr))
            session.checkHerdrAlerts(herdr)
        }
        checkControllers(test, activity, port, fingerprint, tmux)
    }

    private fun NativeSession.checkHerdrAlerts(target: ShellTarget) {
        check(ShellTarget.fromReady(await("ready").payload) == target)
        // Hide the tab before the remote client requests focus reports.
        check(setShellFocus(false, 0))
        check(sendInput("A".toByteArray()))
        // The host waits for an acknowledgment before sending each next transition.
        // Replayed, ambiguous idle and duplicate reports must stay silent.
        for ((reason, ack) in listOf("attention" to "B", "completed" to "C")) {
            val payload = checkNotNull(await("program_alert").payload)
            val reasons = payload.getJSONArray("reasons")
            check(payload.getLong("shellEpoch") == 0L)
            check(reasons.length() == 1 && reasons.getString(0) == reason)
            check(!payload.toString().contains("private") && !payload.toString().contains("w1:p1"))
            check(sendInput(ack.toByteArray()))
        }
        check(setShellFocus(false, 0)) // Duplicate loss must not emit another escape sequence.
        check(setShellFocus(true, 0))
        check(sendInput("\u0002q".toByteArray()))
        await("shell_detached")
        val ready = checkNotNull(await("ready").payload)
        check(ShellTarget.fromReady(ready) == ShellTarget.plain)
        val epoch = ready.getLong("shellEpoch")
        check(epoch > 0)
        await("snapshot_changed") // The replacement PTY has requested mode 1004.
        check(setShellFocus(false, 0)) // Late loss for the old client must be discarded.
        check(sendInput("exit\r".toByteArray(), epoch))
        check(await("closed").exitStatus == 0)
    }

    private fun checkControllers(
        test: Instrumentation, activity: ProxyTestActivity, port: Int, fingerprint: String, target: ShellTarget,
    ) {
        val context = test.targetContext
        val config = RemoteConnectionConfig(
            host = "127.0.0.1", port = port.toString(), transport = SshTransport.DIRECT,
            username = "lifecycle", shellOptions = ShellOptions(tmux = true, tmuxPath = "/fixture/tmux"),
        )
        // The disposable key never enters the application's real known-host store.
        val prefs = "shell_fixture_trust_$port"
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(prefs, mode)
        }
        val backend = Proxy.newProxyInstance(
            TailnetBackend::class.java.classLoader, arrayOf(TailnetBackend::class.java),
        ) { _, _, _ -> error("A local SSH fixture cannot use a tailnet") } as TailnetBackend
        try {
            KnownHostStore(isolated).trust(config, fingerprint)
            runBlocking(Dispatchers.Main.immediate) {
                var now = 0L
                val window = Any()
                val lifecycle = TerminalLifecycle({ now }, { true }, {})
                val controller = TerminalConnectionController(isolated, backend, this, lifecycle)
                val exited = CompletableDeferred<Unit>()
                controller.onExited = { exited.complete(Unit) }
                suspend fun awaitFrame(marker: String) {
                    controller.state.first {
                        check(it.hostKeyPrompt == null) { "Fixture host key mismatch" }
                        it.connected && it.snapshot?.accessibleText()?.contains(marker) == true
                    }
                }
                suspend fun awaitHealthyOriginal() {
                    withTimeout(4_000) {
                        while (controller.checkingTransport) delay(10)
                    }
                    val state = controller.state.value
                    check(state.connected && !state.busy && state.snapshot?.accessibleText()?.contains("NOVA_ATTACH_1") == true) {
                        "A responsive SSH transport was replaced"
                    }
                }
                fun returnAfter(millis: Long) {
                    controller.setPresented("view", false, config)
                    lifecycle.stopped(window, changingConfiguration = false)
                    now += millis
                    lifecycle.started(window)
                    controller.setPresented("view", true, config)
                }
                try {
                    withTimeout(30_000) {
                        lifecycle.started(window)
                        controller.connect(config)
                        controller.setPresented("view", true, config)
                        val choices = checkNotNull(controller.state.first {
                            check(it.hostKeyPrompt == null) { "Fixture host key mismatch" }
                            it.shellChoices != null
                        }.shellChoices)
                        controller.selectShell(choices, target, create = false)
                        awaitFrame("NOVA_ATTACH_1")
                        returnAfter(30_000)
                        controller.send("?".toByteArray())
                        awaitFrame("NOVA_ORIGINAL_ALIVE")
                        // A long absence is a reason to check the socket. A negative global
                        // SSH reply still proves the authenticated peer is responsive.
                        returnAfter(30_001)
                        controller.setPresented("second", true, config)
                        awaitHealthyOriginal()
                        controller.setPresented("second", false, config)
                        lifecycle.networkChanged()
                        controller.checkNetworkChange()
                        controller.checkNetworkChange()
                        awaitHealthyOriginal()

                        // Simulate successful service promotion. It must not suppress checks.
                        lifecycle.setSessionCount(1)
                        check(lifecycle.serviceStarted { it == 1 })
                        returnAfter(30_001)
                        awaitFrame("NOVA_HELD_PROBE")
                        check(controller.checkingTransport)
                        controller.setPresented("view", false, config)
                        lifecycle.stopped(window, changingConfiguration = false)
                        lifecycle.networkChanged()
                        controller.checkNetworkChange()
                        check(!controller.checkingTransport)
                        now += 1
                        lifecycle.started(window)
                        controller.setPresented("view", true, config)
                        awaitHealthyOriginal()

                        // The fixture now drops one global reply without closing the TCP
                        // connection. Only the timeout should lead to a new exact attachment.
                        returnAfter(30_001)
                        awaitFrame("NOVA_ATTACH_2")
                        controller.send("\u0002d".toByteArray())
                        awaitFrame("NOVA_PLAIN_2")
                        // Only removing the last presented view loses PTY focus.
                        controller.setPresented("second", true, config)
                        controller.setPresented("view", false, config)
                        controller.send("V".toByteArray())
                        awaitFrame("NOVA_STILL_VISIBLE")
                        controller.setPresented("second", false, config)
                        awaitFrame("NOVA_FOCUS_LOST")
                        controller.setPresented("view", true, config)
                        awaitFrame("NOVA_FOCUS_GAINED")
                        returnAfter(30_001)
                        lifecycle.networkChanged()
                        controller.checkNetworkChange()
                        check(!controller.checkingTransport)
                        controller.send("exit\r".toByteArray())
                        exited.await()
                    }
                } finally {
                    controller.close()
                }
            }
            val uploads = ShellUploadUiChecks(test, activity)
            uploads.run(isolated, backend, config.copy(
                username = "paste", shellOptions = ShellOptions(herdr = true, herdrPath = "/fixture/herdr"),
            ))
            uploads.run(isolated, backend, config.copy(username = "paste-tmux"))
            uploads.runIncoming(config.copy(username = "share", shellOptions = ShellOptions()), fingerprint)
        } finally {
            context.deleteSharedPreferences(prefs)
        }
    }

    private fun NativeSession.await(expected: String): NativeEvent {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val event = pollEvent(250) ?: continue
            if (event.type == "connected" || event.type == "authenticated") continue
            if ((event.type == "snapshot_changed" || event.type == "terminal_metadata") && expected != event.type) continue
            check(event.type == expected) { "Expected $expected, received ${event.type} (${event.category})" }
            return event
        }
        error("Timed out waiting for $expected")
    }

    private fun NativeSession.detach(target: ShellTarget, keys: String) {
        check(ShellTarget.fromReady(await("ready").payload) == target)
        check(sendInput(keys.toByteArray()))
        await("shell_detached")
        check(probeShell(1) == null)
        // The remote client's exit must lead to a new PTY on this same SSH connection.
        exitPlainShell(afterDetach = true)
    }

    private fun NativeSession.exitPlainShell(afterDetach: Boolean = false) {
        val ready = await("ready").payload
        check(ShellTarget.fromReady(ready) == ShellTarget.plain)
        val epoch = ready?.optLong("shellEpoch") ?: 0L
        if (afterDetach) {
            check(epoch > 0L)
            check(sendInput("stale paste\r".toByteArray(), shellEpoch = 0))
        }
        check(sendInput("exit\r".toByteArray(), epoch))
        check(await("closed").exitStatus == 0)
    }
}
