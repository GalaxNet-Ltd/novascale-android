// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import cc.galaxnet.novascale.core.LocalProxyEndpoint
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.core.TailnetState
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Main-thread owner of the one process-wide WebView route. Local Proxy has its own lifetime. */
internal class BrowserProxyController(
    private val backend: TailnetBackend,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private class Request(val identity: ProxyIdentity)
    private val request = MutableStateFlow<Request?>(null)
    private val mutableState = MutableStateFlow(ProxyUiState(stopReason = ProxyStopReason.INACTIVE))
    val state = mutableState.asStateFlow()
    private var owners = 0
    private var visible = false
    private var switchingProfile = false
    private var grace: Job? = null
    private var playback: ProxySession? = null
    private var identity: ProxyIdentity? = null

    init {
        backend.addStateListener { value ->
            val next = (value as? TailnetState.Running)?.let { running ->
                backend.currentProfileId?.let { ProxyIdentity(it, running.self.stableNodeId) }
            }
            scope.launch {
                identity = next
                reconcile()
            }
        }
        scope.launch {
            // Serialize replacement with teardown, even across a rapid logout and login.
            request.collectLatest { active ->
                if (active == null) return@collectLatest
                var endpoint: LocalProxyEndpoint? = null
                try {
                    val password = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
                    val realm = "Browser-${UUID.randomUUID()}"
                    endpoint = backend.startWebViewProxy("browser", password, realm)
                    ensureActive()
                    if (request.value !== active) return@collectLatest
                    val session = active.identity.session(endpoint, "browser", password, realm)
                    mutableState.value = ProxyUiState(ProxyStatus.RUNNING, session)
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (request.value === active) mutableState.value = ProxyUiState(ProxyStatus.FAILED)
                } finally {
                    endpoint?.let { withContext(NonCancellable + io) { backend.stopWebViewProxy(it.id) } }
                }
            }
        }
    }

    fun acquire(): () -> Unit {
        owners++
        reconcile()
        var released = false
        return {
            if (!released) {
                released = true
                owners--
                reconcile()
            }
        }
    }

    fun setVisible(value: Boolean) {
        if (visible == value) return
        visible = value
        grace?.cancel()
        grace = null
        if (!value && state.value.session != null) {
            grace = scope.launch {
                delay(RETURN_GRACE_MS)
                grace = null
                reconcile()
            }
        }
        reconcile()
    }

    fun setPlayback(session: ProxySession?) {
        if (session != null && state.value.session !== session) return
        playback = session
        reconcile()
    }

    fun beginProfileChange() {
        switchingProfile = true
        reconcile()
    }

    fun endProfileChange() {
        switchingProfile = false
        reconcile()
    }

    fun retry() = reconcile(retry = true)

    private fun reconcile(retry: Boolean = false) {
        val profile = identity
        val current = request.value
        // Background retention can extend an existing route only. Never start a new one there.
        val keep = current != null && current.identity == profile && state.value.session != null &&
            (grace != null || playback === state.value.session)
        if (switchingProfile || profile == null || owners == 0 || (!visible && !keep)) {
            playback = null
            mutableState.value = ProxyUiState(stopReason = if (profile == null && !switchingProfile)
                ProxyStopReason.TAILNET_REQUIRED else ProxyStopReason.INACTIVE)
            request.value = null
        } else if (current?.identity != profile || retry) {
            playback = null
            mutableState.value = ProxyUiState(ProxyStatus.STARTING)
            request.value = Request(profile)
        }
    }

    companion object {
        const val RETURN_GRACE_MS = 30_000L
    }
}
