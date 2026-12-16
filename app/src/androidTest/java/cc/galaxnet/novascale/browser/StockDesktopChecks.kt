// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.TextureView
import android.view.WindowManager
import cc.galaxnet.novascale.desktop.DesktopVideo
import cc.galaxnet.novascale.desktop.desktopCodecs
import cc.galaxnet.novascale.nativecore.DesktopEvent
import cc.galaxnet.novascale.nativecore.DesktopNative
import cc.galaxnet.novascale.remote.dialDirect
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

/** Only for scripts/test-desktop-stock.py and its isolated, disposable 640x480 X server. */
internal class StockDesktopChecks(arguments: Bundle) {
    private val codec = arguments.getString("codec")
    private val viewOnly = arguments.getString("viewOnly") == "true"
    private val fixture = checkNotNull(arguments.getString("fixture"))

    fun run(instrumentation: Instrumentation, activity: Activity, port: Int) {
        val selected = checkNotNull(codec)
        require(port in 1..65535 && selected in listOf("vp8", "vp9") && selected in desktopCodecs())
        require(fixture.matches(Regex("[0-9a-f]{24}")))
        val target = DesktopChecks.DisplaySurface(640, 480)
        instrumentation.runOnMainSync {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.setContentView(TextureView(activity).apply { surfaceTextureListener = target })
        }
        check(target.ready.await(8, TimeUnit.SECONDS))
        try {
            val start = DesktopNative.prepare("127.0.0.1", setOf(selected))
            val desktop = runBlocking { dialDirect("127.0.0.1", port).use { start(it.detachFd()) } }
            desktop.use { verify(it, target, selected) }
        } finally {
            target.surface.release()
        }
    }

    private fun verify(desktop: DesktopNative, target: DesktopChecks.DisplaySurface, selected: String) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        val rendered = AtomicBoolean()
        var ready = false
        var receivedKey = false
        var decoder: DesktopVideo? = null
        val initial = target.pictures.get()
        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                when (val event = desktop.poll(20)) {
                    DesktopEvent.Challenge -> check(desktop.login(fixture))
                    DesktopEvent.Ready -> ready = true
                    is DesktopEvent.State -> {
                        check(ready && event.display == 0 && event.platform == "Linux" && event.controllable == !viewOnly)
                        val display = event.displays.single()
                        check(display.width == 640 && display.height == 480)
                        if (decoder == null) {
                            decoder = DesktopVideo(target.surface, event.epoch, selected, display) { rendered.set(true) }
                        }
                        check(decoder.epoch == event.epoch)
                    }
                    is DesktopEvent.Video -> {
                        val video = checkNotNull(decoder)
                        check(event.codec == selected && event.epoch == video.epoch)
                        check(!desktop.pointer(event.epoch, 0.1f, 0.1f, "move"))
                        if (!receivedKey) check(event.key)
                        check(video.queue(event))
                        receivedKey = true
                    }
                    null -> decoder?.drain()
                    else -> error("Unexpected event for stock host $event")
                }
                if (receivedKey && rendered.get() && target.pictures.get() > initial) {
                    val epoch = checkNotNull(decoder).epoch
                    check(desktop.presented(epoch))
                    // The isolated X server checks actual motion, including no motion in view-only mode.
                    check(desktop.pointer(epoch, 0.25f, 0.25f, "move") == !viewOnly)
                    Thread.sleep(750)
                    return
                }
            }
            error("Stock desktop did not render a picture")
        } finally {
            decoder?.close()
        }
    }
}
