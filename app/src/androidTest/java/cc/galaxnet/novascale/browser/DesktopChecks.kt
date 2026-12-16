// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Activity
import android.app.Instrumentation
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import cc.galaxnet.novascale.desktop.DesktopVideo
import cc.galaxnet.novascale.desktop.desktopCodecs
import cc.galaxnet.novascale.nativecore.DesktopEvent
import cc.galaxnet.novascale.nativecore.DesktopNative
import cc.galaxnet.novascale.remote.dialDirect
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking

/** Synthetic host only. Run with scripts/test-desktop.py, which verifies commands on the wire. */
internal object DesktopChecks {
    private const val LOOPBACK = "127.0.0.1"

    private fun connect(port: Int): DesktopNative {
        val start = DesktopNative.prepare(LOOPBACK, setOf("vp8"))
        return runBlocking { dialDirect(LOOPBACK, port).use { start(it.detachFd()) } }
    }

    private fun login(port: Int, password: String, test: DesktopNative.() -> Unit) {
        connect(port).use { desktop ->
            check(desktop.poll(2_000) == DesktopEvent.Challenge)
            check(!desktop.text(1, "blocked"))
            check(desktop.login(password))
            check(!desktop.login(password))
            desktop.test()
        }
    }

    private fun DesktopNative.state(control: Boolean, after: Long = 0): DesktopEvent.State {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            when (val event = poll(500)) {
                is DesktopEvent.State -> {
                    check(event.controllable == control && event.epoch > after)
                    check(event.display == 0 && event.displays.single().let { it.width == 320 && it.height == 240 })
                    check(!presented(event.epoch))
                    check(!pointer(event.epoch, 0f, 0f, "click"))
                    if (after > 0) check(!presented(after) && !key(after, "Tab"))
                    return event
                }
                null, is DesktopEvent.Video -> Unit // Still draining the previous generation.
                else -> error("Unexpected desktop state $event")
            }
        }
        error("Timed out waiting for a permission transition")
    }

    class DisplaySurface(private val bufferWidth: Int = 320, private val bufferHeight: Int = 240) :
        TextureView.SurfaceTextureListener {
        val ready = CountDownLatch(1)
        val pictures = AtomicInteger()
        lateinit var surface: Surface
        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            texture.setDefaultBufferSize(bufferWidth, bufferHeight)
            surface = Surface(texture)
            ready.countDown()
        }
        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { pictures.incrementAndGet() }
        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean = true
    }

    private fun DesktopNative.render(target: DisplaySurface, state: DesktopEvent.State) {
        val rendered = CountDownLatch(1)
        val initial = target.pictures.get()
        val deadline = SystemClock.elapsedRealtime() + 12_000
        DesktopVideo(target.surface, state.epoch, "vp8", state.displays.single(), {
            rendered.countDown()
        }).use { video ->
            while (SystemClock.elapsedRealtime() < deadline) {
                when (val event = poll(25)) {
                    is DesktopEvent.Video -> {
                        check(event.epoch == state.epoch && event.key && event.codec == "vp8")
                        check(!text(state.epoch, "blocked"))
                        video.queue(event)
                    }
                    null -> video.drain()
                    else -> error("Unexpected event during desktop decode $event")
                }
                if (rendered.count == 0L && target.pictures.get() > initial) {
                    check(presented(state.epoch))
                    check(latencyMs == 37)
                    return
                }
            }
            error("VP8 did not render to the TextureView")
        }
    }

    fun run(instrumentation: Instrumentation, activity: Activity, port: Int) {
        require(port in 1..65535)
        check("vp8" in desktopCodecs())
        val target = DisplaySurface()
        instrumentation.runOnMainSync {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.setContentView(TextureView(activity).apply { surfaceTextureListener = target })
        }
        check(target.ready.await(8, TimeUnit.SECONDS))
        try {
            login(port, "wrong") {
                check(poll(2_000) == DesktopEvent.Failure("password"))
            }
            login(port, "fixture") {
                check(poll(2_000) == DesktopEvent.Ready)
                val first = state(true)
                render(target, first)
                check(pointer(first.epoch, 0.5f, 0.5f, "click"))
                val blocked = state(false, first.epoch)
                render(target, blocked)
                check(!pointer(blocked.epoch, 0f, 0f, "click"))
                check(!text(blocked.epoch, "blocked"))
                val restored = state(true, blocked.epoch)
                render(target, restored)
                check(!text(first.epoch, "blocked"))
                check(text(restored.epoch, "fixture"))
                state(false, restored.epoch)
            }
            login(port, "") {
                check(poll(2_000) == DesktopEvent.Waiting)
                check(poll(2_000) == DesktopEvent.Ready)
                val viewOnly = state(false)
                render(target, viewOnly)
                check(!key(viewOnly.epoch, "Enter"))
            }
            checkCancellation()
            DesktopViewerChecks.run(instrumentation, activity, port)
        } finally {
            target.surface.release()
        }
    }

    private fun checkCancellation() {
        ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { server ->
            server.soTimeout = 2_000
            connect(server.localPort).use { desktop ->
                server.accept().use { host ->
                    host.soTimeout = 2_000
                    check(!desktop.login("blocked"))
                    host.getOutputStream().write(3) // Incomplete four-byte frame header.
                    check(desktop.poll(80) == null)
                    desktop.close()
                    check(desktop.poll() == DesktopEvent.Failure("closed"))
                    check(host.getInputStream().read() == -1)
                }
            }
        }
    }
}
