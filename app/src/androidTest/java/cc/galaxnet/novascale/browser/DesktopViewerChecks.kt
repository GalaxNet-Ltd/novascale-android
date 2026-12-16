// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.desktop.*
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.terminalfeature.TerminalLifecycle
import kotlinx.coroutines.runBlocking

/** Real encrypted host store, application meter, TextureView and foreground return policy. */
internal object DesktopViewerChecks {
    fun run(instrumentation: Instrumentation, activity: Activity, port: Int) {
        val app = activity.application as NovaScaleApplication
        val config = RemoteConnectionConfig(host = "127.0.0.1", username = "unused", transport = SshTransport.DIRECT)
        val host = runBlocking { app.traditionalHosts.save(null, "Desktop fixture", config) }
        val target = DesktopTarget.saved(host, config)
        val secrets = DesktopSecrets(app)
        // An upgrade can already have recorded visits. Compare the persisted
        // allowance after initialization instead of the loading placeholder.
        val herdr = runBlocking {
            app.herdrUsage.tick()
            app.herdrUsage.state.value.also { check(it.loaded && !it.storageError) }
        }
        var now = 0L
        val lifecycle = TerminalLifecycle({ now }, { false }, {})
        val window = Any()
        val viewer = DesktopController(app, target, lifecycle)
        var view: DesktopCanvas? = null
        fun ui(block: () -> Unit) = instrumentation.runOnMainSync(block)
        fun waitFor(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                var ok = false
                ui { ok = condition() }
                if (ok) return
                SystemClock.sleep(30)
            }
            error("Desktop timeout waiting for $label (message resource ${viewer.error})")
        }
        fun waitForPicture() {
            waitFor("viewer") { checkNotNull(view).update(viewer.display); viewer.control && app.desktopUsage.state.value.activeVisits == 1 }
            waitFor("statistics") { "37 ms" in viewer.stats }
        }
        fun leave(duration: Long) {
            ui {
                viewer.setResumed(false)
                lifecycle.stopped(window, false)
                check(!viewer.picture && !viewer.text(viewer.display?.epoch ?: 0, "blocked"))
            }
            waitFor("suspend billing") { app.desktopUsage.state.value.activeVisits == 0 }
            ui {
                now += duration
                lifecycle.started(window)
                viewer.setResumed(true)
            }
        }
        fun stall() {
            ui { check(viewer.text(checkNotNull(viewer.display).epoch, "pause-frames")) }
            SystemClock.sleep(600) // Drain any frames sent before the fixture paused output.
        }
        try {
            ui {
                lifecycle.started(window)
                viewer.setResumed(true)
            }
            DesktopControlsChecks(instrumentation, activity, viewer).run(port)
            ui {
                view = DesktopCanvas(activity, viewer)
                activity.setContentView(view)
                viewer.showStats = true
                viewer.connect(port, "viewer", saved = false, remember = true)
            }
            waitForPicture()
            waitFor("credential confirmation") { runBlocking { secrets.has(target, port) } }
            runBlocking {
                check(secrets.read(target, port) == "viewer")
                check(secrets.lastPort(target) == port)
                check(!secrets.has(target, port % 65535 + 1))
                check(!secrets.has(target.copy(address = "127.0.0.2"), port))
                check(!secrets.has(target.copy(profile = "other"), port))
            }
            ui { viewer.setHelp(true) }
            waitFor("help") { !viewer.picture && app.desktopUsage.state.value.activeVisits == 0 }
            ui { viewer.setHelp(false) }
            waitForPicture()
            leave(30_000)
            waitForPicture()
            lateinit var oldKeyboard: android.view.inputmethod.InputConnection
            ui { oldKeyboard = checkNotNull(view).onCreateInputConnection(android.view.inputmethod.EditorInfo()) }
            val oldPicture = viewer.presentationId
            leave(30_001)
            waitForPicture()
            check(viewer.presentationId > oldPicture)
            ui { check(!oldKeyboard.commitText("stale", 1)) }
            stall()
            ui { lifecycle.networkChanged(); viewer.checkNetworkChange(); check(!viewer.control) }
            waitForPicture()
            check(app.desktopUsage.state.value.retainedVisits == 1)
            ui { viewer.cancel() }
            val old = secrets.generation()
            runBlocking {
                secrets.forget(target)
                check(!secrets.any(target))
                check(runCatching { secrets.confirmed(target, port, "stale", old) }.isFailure)
            }
            ui { viewer.connect(port, "once", saved = false, remember = false) }
            waitForPicture()
            leave(30_001)
            waitForPicture() // A healthy one-time login must survive a long absence.
            stall()
            leave(30_001)
            waitFor("manual credential prompt") { !viewer.busy && viewer.error == R.string.desktop_return }
            runBlocking {
                check(!secrets.has(target, port))
                secrets.confirmed(target, port, "cleanup", secrets.generation())
            }
            check(app.herdrUsage.state.value == herdr) { "Desktop changed the Herdr allowance" }
        } finally {
            ui { viewer.close(); view?.dispose() }
            runBlocking { app.traditionalHosts.delete(host); check(!secrets.any(target)) }
        }
        waitFor("release visit") { app.desktopUsage.state.value.retainedVisits == 0 }
    }
}
