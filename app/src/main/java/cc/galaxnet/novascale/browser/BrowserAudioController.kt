// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.webkit.WebView
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Playback stays in the site's audio element. No stream URL, cookies, JS bridge or
 * page metadata cross into the service. Only an attached page can own playback.
 */
internal class BrowserAudioController(
    private val app: Application,
    private val proxy: BrowserProxyController,
    enabled: Flow<Boolean>,
    private val scope: CoroutineScope,
) {
    private class Page(val view: WebView, val session: ProxySession) {
        val activity = view.context.activity()
        var visible = true
        var monitor: Job? = null
        var index = -1
        var inhibited = false
    }

    private val pages = mutableSetOf<Page>()
    private val manager = app.getSystemService(AudioManager::class.java)
    private var allowed = false
    private var current: Page? = null
    private var generation: String? = null
    private var service: BrowserAudioService? = null
    private var paused = false
    private var timeout: Job? = null

    init {
        scope.launch {
            enabled.distinctUntilChanged().collect { value ->
                allowed = value
                if (!value) finish(pause = current?.visible == false)
                pages.toList().forEach(::monitor)
            }
        }
        scope.launch {
            proxy.state.collect { state ->
                pages.filter { it.session !== state.session }.forEach(::detach)
            }
        }
    }

    fun attach(view: WebView, session: ProxySession): () -> Unit {
        val page = Page(view, session)
        pages.add(page)
        monitor(page)
        return { detach(page) }
    }

    private fun detach(page: Page) {
        if (!pages.remove(page)) return
        page.monitor?.cancel()
        if (current === page) finish(pause = false)
        page.view.pauseMedia()
    }

    fun started(activity: Activity) {
        pages.filter { it.activity === activity }.forEach {
            it.visible = true
            monitor(it)
        }
    }

    fun stopped(activity: Activity) {
        pages.filter { it.activity === activity }.forEach {
            it.visible = false
            if (it !== current || !allowed || service == null) {
                it.view.pauseMedia()
                if (it === current) finish(pause = false)
                it.monitor?.cancel()
            } else {
                it.view.pauseMedia(videoOnly = true)
            }
        }
    }

    // Sample only when enabled and only ask the renderer about audio while Android
    // reports music or a player needs controls. Never expose a native callback to JS.
    private fun monitor(page: Page) {
        page.monitor?.cancel()
        if (!allowed || (!page.visible && page !== current)) return
        page.monitor = scope.launch {
            while (allowed && page in pages && page.session === proxy.state.value.session &&
                (page.visible || page === current)) {
                val index = if (current === page || manager.isMusicActive) page.view.playingAudio() else -1
                if (index < 0) {
                    page.inhibited = false
                    if (current === page) setPaused(true)
                } else if (current === page) {
                    page.index = index
                    setPaused(false)
                } else if (page.visible && !page.inhibited && page.view.hasWindowFocus()) {
                    begin(page, index)
                }
                delay(750)
            }
        }
    }

    private fun begin(page: Page, index: Int) {
        if (page.session !== proxy.state.value.session || !allowed) return
        finish(pause = true)
        current = page
        page.index = index
        val id = UUID.randomUUID().toString()
        generation = id
        try {
            BrowserAudioService.start(app, id)
        } catch (_: RuntimeException) {
            // If Android refuses promotion, continue in the foreground only.
            page.inhibited = true
            finish(pause = false)
        }
    }

    fun connect(player: BrowserAudioService, id: String?): Boolean {
        val page = current ?: return false
        if (generation != id || !allowed || proxy.state.value.session !== page.session) return false
        if (!player.promote(paused)) {
            page.inhibited = true
            finish(pause = !page.visible)
            return false
        }
        service = player
        proxy.setPlayback(page.session)
        return true
    }

    fun disconnected(player: BrowserAudioService) {
        if (service !== player) return
        service = null
        current?.inhibited = true
        finish(pause = true)
    }

    fun control(player: BrowserAudioService, action: String?) {
        val page = current ?: return
        if (service !== player || proxy.state.value.session !== page.session) return
        when (action) {
            BrowserAudioService.PAUSE -> {
                page.view.pauseMedia()
                setPaused(true)
            }
            BrowserAudioService.PLAY -> if (paused) {
                // The index was parsed as a bounded integer. The page supplies no script.
                page.view.evaluateJavascript(
                    "void document.querySelectorAll('audio')[${page.index}]?.play()", null)
            }
            BrowserAudioService.STOP -> {
                page.inhibited = true
                finish(pause = true)
            }
        }
    }

    private fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        service?.showControls(value)
        timeout?.cancel()
        if (value) timeout = scope.launch {
            // Leave a short interval for Resume or the site's next song.
            delay(BrowserProxyController.RETURN_GRACE_MS)
            finish(pause = true)
        }
    }

    private fun finish(pause: Boolean) {
        val page = current ?: return
        current = null
        generation = null
        paused = false
        timeout?.cancel()
        if (pause) page.view.pauseMedia()
        service?.dismiss()
        service = null
        proxy.setPlayback(null)
    }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

private suspend fun WebView.playingAudio(): Int = withTimeoutOrNull(2000) {
    suspendCancellableCoroutine { result ->
        evaluateJavascript(
            "Array.from(document.querySelectorAll('audio')).findIndex(" +
                "a => !a.paused && !a.ended && !a.muted && a.volume > 0 && a.readyState >= 2)"
        ) { index -> if (result.isActive) result.resume(index?.toIntOrNull()?.takeIf { it in 0..4095 } ?: -1) }
    }
} ?: -1

private fun WebView.pauseMedia(videoOnly: Boolean = false) {
    val selector = if (videoOnly) "video" else "audio,video"
    evaluateJavascript("document.querySelectorAll('$selector').forEach(a => a.pause())", null)
}
