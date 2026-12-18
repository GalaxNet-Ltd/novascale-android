// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Owns one window's pages for the lifetime of a single authenticated browser route. */
internal class BrowserPages {
    private val pages = mutableMapOf<BrowserTab, WebView>()
    private var detachAudio: (() -> Unit)? = null
    private var videoCallback: WebChromeClient.CustomViewCallback? = null
    var active by mutableStateOf<WebView?>(null)
        private set
    var video by mutableStateOf<View?>(null)
        private set
    var revoked by mutableStateOf(false)
        private set

    operator fun get(tab: BrowserTab): WebView? = pages[tab]

    fun attach(
        container: FrameLayout,
        tab: BrowserTab,
        session: ProxySession,
        audio: BrowserAudioController?,
        create: () -> WebView,
    ) {
        if (revoked) return
        active?.let(::detach)
        val retained = pages[tab]
        val page = retained ?: create().also { pages[tab] = it }
        container.addView(page)
        active = page
        detachAudio = audio?.attach(page, session)
        page.onResume()
        if (retained == null) tab.requestedUrl?.let(page::loadUrl)
    }

    fun detach(page: WebView) {
        if (active !== page) return
        active = null
        closeVideo()
        detachAudio?.invoke()
        detachAudio = null
        page.clearFocus()
        page.onPause()
        (page.parent as? ViewGroup)?.removeView(page)
    }

    fun showVideo(custom: View?, callback: WebChromeClient.CustomViewCallback?) {
        closeVideo()
        video = custom
        videoCallback = callback
    }

    fun closeVideo() {
        val callback = videoCallback
        videoCallback = null
        video = null
        callback?.onCustomViewHidden()
    }

    fun close(tab: BrowserTab) {
        val page = pages.remove(tab) ?: return
        detach(page)
        page.stopLoading()
        page.destroy()
    }

    fun revoke() {
        if (revoked) return
        revoked = true
        pages.keys.toList().forEach { tab ->
            close(tab)
            tab.endSession()
        }
    }
}
