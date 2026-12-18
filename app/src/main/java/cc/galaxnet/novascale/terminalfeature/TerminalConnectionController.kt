/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature

import android.content.Context
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.files.LinkedSftpHost
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.core.TerminalRenderSnapshot
import cc.galaxnet.novascale.nativecore.NativeSession
import cc.galaxnet.novascale.nativecore.NativeTerminalTheme
import cc.galaxnet.novascale.nativecore.ShellChoices
import cc.galaxnet.novascale.nativecore.ShellTarget
import cc.galaxnet.novascale.remote.HostKeyPrompt
import cc.galaxnet.novascale.remote.KnownHostStore
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.remote.SshSecurity
import cc.galaxnet.novascale.remote.sshStartError
import cc.galaxnet.novascale.remote.startSshSession
import cc.galaxnet.novascale.safeTerminalTitle
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploadRoute
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploads
import cc.galaxnet.novascale.ui.UiText
import cc.galaxnet.novascale.ui.asUiText
import cc.galaxnet.novascale.ui.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest

/** A detached multiplexer can return to a new shell on the same SSH connection. */
internal data class ShellInputTarget(val sessionId: Long, val epoch: Long)

/** The opaque view token changes when switching tabs or opening a new window. */
internal data class ShellUploadTarget(val input: ShellInputTarget, val viewToken: Any)

internal data class TerminalConnectionState(
    val status: UiText = uiText(R.string.terminal_status_preparing),
    val busy: Boolean = false,
    val connected: Boolean = false,
    val snapshot: TerminalRenderSnapshot? = null,
    val hostKeyPrompt: HostKeyPrompt? = null,
    val security: SshSecurity? = null,
    val shellChoices: ShellChoices? = null,
    val inputTarget: ShellInputTarget? = null,
)

/** Never reuse a tab's target after editing the destination, account or discovery settings. */
internal fun RemoteConnectionConfig.sameShellDestination(other: RemoteConnectionConfig?): Boolean =
    other != null && host.trim() == other.host.trim() && port == other.port &&
        username.trim() == other.username.trim() && transport == other.transport &&
        tailnetProfileId == other.tailnetProfileId && shellOptions == other.shellOptions

internal interface TerminalRuntime : AutoCloseable {
    val metadata: TerminalMetadata? get() = null
    val uploads: TerminalUploads<ShellUploadTarget>? get() = null
    val clipboardWrites: kotlinx.coroutines.flow.Flow<String> get() = kotlinx.coroutines.flow.emptyFlow()
    val state: StateFlow<TerminalConnectionState>
    /** Main-thread notification of a confirmed remote shell exit, not a lost connection. */
    var onExited: (() -> Unit)?
    /** Route of the actual in-flight/live connection, independent of later profile edits. */
    val activeTransport: SshTransport? get() = null

    fun connect(config: RemoteConnectionConfig)

    fun connectIfNeeded(config: RemoteConnectionConfig)

    fun setPresented(viewId: String, presented: Boolean, config: RemoteConnectionConfig) = Unit
    fun checkNetworkChange() = Unit

    fun acceptHostKey()

    fun rejectHostKey()

    fun selectShell(choices: ShellChoices, target: ShellTarget, create: Boolean) = Unit

    fun send(bytes: ByteArray)
    fun linkHost(target: ShellInputTarget): LinkedSftpHost? = null
    /** Share review must name the live login, even after a saved profile edit. */
    fun shareEndpoint(target: ShellInputTarget): String? =
        linkHost(target)?.config?.let { "${it.username.trim()}@${it.endpoint}" }
    fun pasteUpload(bytes: ByteArray, target: ShellInputTarget): Boolean = false

    fun resize(newColumns: Int, newRows: Int)

    fun resizeWithMetrics(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int) = resize(columns, rows)

    fun scroll(rows: Int)

    fun applyTheme(theme: NativeTerminalTheme)

    fun disconnect()
}

internal class TerminalConnectionController(
    context: Context,
    private val tailnet: TailnetBackend,
    private val scope: CoroutineScope,
    private val lifecycle: TerminalLifecycle? = (context.applicationContext as? NovaScaleApplication)?.terminalLifecycle,
) : TerminalRuntime {
    private val clipboardEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    override val clipboardWrites: kotlinx.coroutines.flow.Flow<String> = clipboardEvents
    private val app = context.applicationContext
    private val knownHosts = KnownHostStore(context)
    private val mutableState = MutableStateFlow(TerminalConnectionState())
    override val state: StateFlow<TerminalConnectionState> = mutableState.asStateFlow()
    override val metadata = TerminalMetadata()
    override var onExited: (() -> Unit)? = null

    private var nativeSession: NativeSession? = null
    private var connectJob: Job? = null
    private var eventJob: Job? = null
    private var displayJob: Job? = null
    private var lastConfig: RemoteConnectionConfig? = null
    private var connectionFingerprint: String? = null
    private var confirmedTarget: ShellTarget? = null
    private val presentedViews = mutableMapOf<String, RemoteConnectionConfig>()
    private val alerts = (context.applicationContext as? NovaScaleApplication)?.terminalAlerts
    internal val isPresented get() = presentedViews.isNotEmpty()
    private var returnTicket: TerminalReturnTicket? = null
    private var recovering = false
    private var probeSequence = 0L
    private var probeJob: Job? = null
    internal val checkingTransport get() = probeJob != null
    private var resumeProbe = false
    private var retriedLoss = false
    private var retryOnDemand = false
    private var shellEpoch = 0L
    private data class ShellFocus(val target: ShellInputTarget, val focused: Boolean)
    private val shellFocus = MutableStateFlow<ShellFocus?>(null)
    override val uploads = TerminalUploads(context.applicationContext, scope, ::uploadRoute)

    private fun activeShell(target: ShellInputTarget): NativeSession? {
        val session = nativeSession ?: return null
        val current = state.value
        return session.takeIf {
            current.connected && !current.busy && !recovering && current.inputTarget == target &&
                it.id == target.sessionId && target.epoch == shellEpoch
        }
    }

    override fun linkHost(target: ShellInputTarget): LinkedSftpHost? {
        activeShell(target) ?: return null
        return verifiedHost()
    }

    private fun verifiedHost(): LinkedSftpHost? {
        val config = lastConfig ?: return null
        val verified = connectionFingerprint ?: return null
        if (knownHosts.fingerprint(config) != verified) return null
        return LinkedSftpHost(config, tailnet, verified)
    }

    private fun uploadRoute(target: ShellUploadTarget): TerminalUploadRoute.Sftp? {
        val session = activeShell(target.input) ?: return null
        val host = verifiedHost() ?: return null
        return TerminalUploadRoute.Sftp(session, host.config, host.tailnet, host.fingerprint)
    }

    override fun pasteUpload(bytes: ByteArray, target: ShellInputTarget): Boolean {
        val session = activeShell(target) ?: return false
        if (!isPresented || bytes.isEmpty()) return false
        // JNI can wait for available queue space. Rust rechecks the captured shell epoch.
        scope.launch(inputDispatcher) { session.sendInput(bytes, target.epoch) }
        return true
    }
    private data class Geometry(val columns: Int = 80, val rows: Int = 24, val cellWidth: Int = 8, val cellHeight: Int = 16)
    private val geometry = MutableStateFlow(Geometry())
    private var terminalTheme: NativeTerminalTheme? = null
    override val activeTransport: SshTransport?
        get() = if (nativeSession != null || connectJob?.isActive == true) lastConfig?.transport else null

    override fun connect(config: RemoteConnectionConfig) = startConnection(config, automatic = false)

    private fun startConnection(config: RemoteConnectionConfig, automatic: Boolean) {
        config.validate()?.let { error ->
            mutableState.value = mutableState.value.copy(status = error)
            return
        }
        cancelProbe()
        retriedLoss = automatic
        if (!config.sameShellDestination(lastConfig)) confirmedTarget = null
        val options = config.shellOptions.takeIf { it.enabled }?.copy(resume = confirmedTarget)
        connectionFingerprint = null
        // Stop any in-flight write, but keep a confirmed path available for Copy.
        // A replacement session has a different input target and cannot receive it.
        uploads.cancel()
        lastConfig = config
        returnTicket = null
        recovering = automatic
        retryOnDemand = false
        connectJob?.cancel()
        val job = scope.launch {
            val previous = mutableState.value.snapshot.takeIf { automatic }
            closeNative()
            ensureActive()
            mutableState.value = TerminalConnectionState(
                status = uiText(R.string.terminal_status_dialing, config.endpoint),
                busy = true,
                snapshot = previous,
            )
            try {
                val expected = knownHosts.fingerprint(config)
                val initialSize = geometry.value
                val session = startSshSession(app, config, tailnet, expected) { request ->
                    NativeSession.prepareSsh(request.withTerminal(initialSize.columns, initialSize.rows, terminalTheme, options))
                }
                nativeSession = session
                connectionFingerprint = expected
                // One writer per session preserves keyboard resize order. StateFlow
                // also replays geometry that changed during dial/handshake and drops
                // obsolete animation sizes. Never target a later session from an old job.
                displayJob = scope.launch(Dispatchers.IO) {
                    // Serialize focus changes off the main thread. A new PTY must receive the
                    // current visibility even if the user backgrounded us during the handshake.
                    launch {
                        shellFocus.collect { change ->
                            if (change != null && change.target.sessionId == session.id) {
                                session.setShellFocus(change.focused, change.target.epoch)
                            }
                        }
                    }
                    geometry.collectLatest { size ->
                        while (!session.resize(size.columns, size.rows, size.cellWidth, size.cellHeight)) {
                            // A full native command queue must not lose the final size.
                            // A newer size cancels this retry; session disposal cancels the worker.
                            delay(16)
                        }
                    }
                }
                // A preference change can race the dial/handshake. Re-send the
                // latest palette after ownership is published so that change is
                // never lost between request construction and session creation.
                terminalTheme?.let { latest ->
                    withContext(Dispatchers.IO) { session.setTerminalTheme(latest) }
                }
                mutableState.value = mutableState.value.copy(
                    status = uiText(R.string.terminal_status_negotiating),
                )
                eventJob = scope.launch(Dispatchers.IO) { pollEvents(session) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                recovering = false
                mutableState.value = TerminalConnectionState(
                    status = error.sshStartError(R.string.terminal_status_start_failed),
                    snapshot = previous,
                )
            }
        }
        connectJob = job
        job.invokeOnCompletion {
            if (connectJob === job) connectJob = null
        }
    }

    override fun connectIfNeeded(config: RemoteConnectionConfig) {
        val state = mutableState.value
        if (nativeSession != null || connectJob?.isActive == true || state.connected || state.hostKeyPrompt != null) return
        // Navigation and tailnet updates can run this for every tab. Leave interrupted
        // attachments to the visible owner, and failed retries to explicit user action.
        if (config == lastConfig && confirmedTarget?.let { it != ShellTarget.plain } == true) return
        connect(config)
    }

    override fun setPresented(viewId: String, presented: Boolean, config: RemoteConnectionConfig) {
        if (!presented) {
            if (presentedViews.remove(viewId) != null && presentedViews.isEmpty()) {
                shellFocus.value = shellFocus.value?.copy(focused = false)
                retriedLoss = false
                cancelProbe(resumeOnDemand = true)
                if (recovering) {
                    stopConnection()
                    retryOnDemand = true
                }
            }
            return
        }
        if (presentedViews.put(viewId, config) == config) return
        shellFocus.value = shellFocus.value?.copy(focused = true)
        recoverIfNeeded(config)
    }

    override fun checkNetworkChange() {
        if (!mutableState.value.connected || recovering || checkingTransport) return
        presentedConfig()?.let(::recoverIfNeeded)
    }

    private fun presentedConfig() = presentedViews.values.lastOrNull { it.sameShellDestination(lastConfig) }

    private fun recoverIfNeeded(config: RemoteConnectionConfig) {
        val target = confirmedTarget ?: return
        val current = mutableState.value
        if (target == ShellTarget.plain || !config.sameShellDestination(lastConfig) || !isPresented ||
            recovering || checkingTransport || current.busy || current.shellChoices != null || current.hostKeyPrompt != null) return
        if (retryOnDemand && !current.connected) {
            if (!retriedLoss) startConnection(config, automatic = true)
            return
        }
        val session = nativeSession ?: return
        if (!current.connected || (returnTicket?.claim() != true && !resumeProbe)) return
        resumeProbe = false
        val sequence = ++probeSequence
        val epoch = shellEpoch
        // Leave the current viewer, keyboard and status intact while SSH checks the
        // authenticated transport. Only the owner of this exact attachment can replace it.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val healthy = withContext(Dispatchers.IO) { session.probeShell(sequence) }
            ensureActive()
            if (sequence != probeSequence || nativeSession !== session) return@launch
            probeJob = null
            val active = presentedConfig() ?: return@launch
            val state = mutableState.value
            if (!state.connected || state.busy || state.hostKeyPrompt != null || state.shellChoices != null ||
                recovering || shellEpoch != epoch || confirmedTarget != target) return@launch
            when (healthy) {
                true -> retriedLoss = false
                false -> startConnection(active, automatic = true)
                null -> Unit
            }
        }
        probeJob = job
        job.start()
    }

    private fun cancelProbe(resumeOnDemand: Boolean = false) {
        if (!resumeOnDemand) resumeProbe = false
        val job = probeJob ?: return
        probeJob = null
        resumeProbe = resumeOnDemand
        nativeSession?.cancelShellProbe(probeSequence)
        job.cancel()
    }

    override fun acceptHostKey() {
        val config = lastConfig ?: return
        val prompt = mutableState.value.hostKeyPrompt ?: return
        knownHosts.trust(config, prompt.fingerprint)
        connect(config)
    }

    override fun rejectHostKey() {
        mutableState.value = mutableState.value.copy(
            hostKeyPrompt = null,
            busy = false,
            connected = false,
            status = uiText(R.string.host_key_not_trusted),
        )
        scope.launch { closeNative() }
    }

    override fun selectShell(choices: ShellChoices, target: ShellTarget, create: Boolean) {
        val session = nativeSession ?: return
        val state = mutableState.value
        if (state.shellChoices !== choices) return
        mutableState.value = state.copy(shellChoices = null, busy = true, status = uiText(R.string.shell_opening))
        scope.launch {
            val accepted = withContext(Dispatchers.IO) { session.selectShell(target, create) }
            if (!accepted && nativeSession === session) {
                mutableState.value = state.copy(shellChoices = choices.copy(failure = "attach"))
            }
        }
    }

    // Keep rapid key presses in dispatch order, including a Quick Keys choice followed by Enter.
    private val inputDispatcher = Dispatchers.IO.limitedParallelism(1)

    override fun send(bytes: ByteArray) {
        val session = nativeSession ?: return
        if (bytes.isEmpty() || !mutableState.value.connected) return
        // A queued paste for a remote client must never reach its replacement shell.
        val epoch = shellEpoch
        scope.launch(inputDispatcher) { session.sendInput(bytes, epoch) }
    }

    override fun resize(newColumns: Int, newRows: Int) =
        resizeWithMetrics(newColumns, newRows, geometry.value.cellWidth, geometry.value.cellHeight)

    override fun resizeWithMetrics(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int) {
        geometry.value = Geometry(columns.coerceIn(20, 500), rows.coerceIn(5, 300),
            cellWidth.coerceIn(1, 512), cellHeight.coerceIn(1, 512))
    }

    override fun scroll(rows: Int) {
        if (rows == 0) return
        scope.launch(Dispatchers.IO) { nativeSession?.scrollTerminal(rows.coerceIn(-300, 300)) }
    }

    override fun applyTheme(theme: NativeTerminalTheme) {
        terminalTheme = theme
        scope.launch(Dispatchers.IO) { nativeSession?.setTerminalTheme(theme) }
    }

    override fun disconnect() {
        stopConnection()
    }

    private suspend fun pollEvents(session: NativeSession) {
        while (scope.isActive && nativeSession === session) {
            val event = session.pollEvent(750) ?: continue
            when (event.type) {
                "authenticated" -> update(session) {
                    it.copy(status = uiText(R.string.terminal_status_authenticated),
                        security = SshSecurity.authenticated(session.id, event.payload))
                }
                "ssh_security_changed" -> update(session) {
                    it.copy(security = it.security?.rekey(session.id, event.payload))
                }
                "shell_choices" -> {
                    val choices = ShellChoices.parse(event.payload)
                    update(session) {
                        recovering = false
                        it.copy(
                            shellChoices = choices,
                            status = uiText(R.string.shell_choose),
                            busy = true,
                            connected = false,
                        )
                    }
                }
                "shell_detached" -> update(session) {
                    // The CLI has exited. Even if opening the plain PTY fails, a
                    // transport error can no longer authorize reattaching it.
                    cancelProbe()
                    alerts?.invalidate(this)
                    returnTicket = null
                    confirmedTarget = ShellTarget.plain
                    shellFocus.value = null
                    metadata.clear()
                    it.copy(inputTarget = null)
                }
                "ready" -> {
                    val snapshot = runCatching { session.terminalSnapshot() }.getOrNull()
                    update(session) {
                        cancelProbe()
                        alerts?.invalidate(this)
                        metadata.clear()
                        confirmedTarget = ShellTarget.fromReady(event.payload)
                        recovering = false
                        returnTicket = lifecycle?.newTicket()
                        shellEpoch = event.payload?.optLong("shellEpoch") ?: 0L
                        val target = ShellInputTarget(session.id, shellEpoch)
                        shellFocus.value = ShellFocus(target, isPresented)
                        it.copy(
                            inputTarget = target,
                            status = uiText(R.string.status_connected),
                            busy = false,
                            connected = true,
                            shellChoices = null,
                            snapshot = snapshot,
                        )
                    }
                }
                "terminal_metadata" -> {
                    val payload = event.payload ?: continue
                    update(session) { state ->
                        if (state.connected) metadata.accept(session.id, state.inputTarget, payload)
                        state
                    }
                }
                "program_alert" -> {
                    val payload = event.payload ?: continue
                    val reasons = payload.optJSONArray("reasons") ?: continue
                    val titles = payload.optJSONArray("titles")?.takeIf { it.length() == reasons.length() }
                    val epoch = payload.optLong("shellEpoch", -1L)
                    update(session) { state ->
                        val target = ShellInputTarget(session.id, epoch)
                        if (state.connected && state.inputTarget == target) {
                            repeat(minOf(8, reasons.length())) { index ->
                                val title = safeTerminalTitle(titles?.opt(index) as? String)
                                alerts?.shell(this, reasons.optString(index), title = title) {
                                    nativeSession === session && mutableState.value.inputTarget == target && mutableState.value.connected
                                }
                            }
                        }
                        state
                    }
                }
                "clipboard_write" -> {
                    val text = event.payload?.optString("text")?.takeIf { it.isNotEmpty() && it.length <= 1024 * 1024 } ?: continue
                    update(session) {
                        clipboardEvents.tryEmit(text)
                        it
                    }
                }
                "snapshot_changed" -> {
                    val snapshot = runCatching { session.terminalSnapshot() }.getOrNull() ?: continue
                    update(session) { it.copy(snapshot = snapshot) }
                }
                "host_key_unknown", "host_key_changed" -> {
                    val fingerprint = event.fingerprint ?: continue
                    update(session) {
                        recovering = false
                        it.copy(
                            status = if (event.type == "host_key_changed") {
                                uiText(R.string.host_key_changed_warning)
                            } else {
                                uiText(R.string.host_key_confirmation)
                            },
                            busy = false,
                            connected = false,
                            hostKeyPrompt = HostKeyPrompt(
                                fingerprint = fingerprint,
                                algorithm = event.algorithm,
                                expectedFingerprint = event.expectedFingerprint,
                            ),
                        )
                    }
                }
                "error" -> {
                    finishSession(session) {
                        it.copy(
                            status = if (it.hostKeyPrompt != null) it.status else event.message?.asUiText()
                                ?: uiText(R.string.terminal_status_failed),
                            busy = false,
                            connected = false,
                        )
                    }
                    break
                }
                "closed", "event_stream_closed" -> {
                    finishSession(session, shellExited = event.type == "closed" && event.exitStatus != null) {
                        it.copy(
                            status = event.exitStatus?.let {
                                uiText(R.string.terminal_status_exited, it)
                            } ?: uiText(R.string.terminal_status_closed),
                            busy = false,
                            connected = false,
                        )
                    }
                    break
                }
            }
        }
    }

    private fun stopDisplayUpdates() {
        displayJob?.cancel()
        displayJob = null
        shellFocus.value = null
        metadata.clear()
    }

    private suspend fun closeNative() {
        connectionFingerprint = null
        alerts?.invalidate(this)
        stopDisplayUpdates()
        eventJob?.cancel()
        eventJob = null
        val session = nativeSession
        nativeSession = null
        withContext(NonCancellable + Dispatchers.IO) { runCatching { session?.releaseShell() } }
    }

    private suspend fun finishSession(session: NativeSession, shellExited: Boolean = false,
        block: (TerminalConnectionState) -> TerminalConnectionState) {
        try {
            withContext(Dispatchers.Main.immediate) {
                if (nativeSession === session) {
                    cancelProbe()
                    uploads.cancel()
                    connectionFingerprint = null
                    alerts?.invalidate(this@TerminalConnectionController)
                    val wasConnected = mutableState.value.connected
                    retryOnDemand = wasConnected && !shellExited && confirmedTarget?.let { it != ShellTarget.plain } == true
                    recovering = false
                    returnTicket = null
                    nativeSession = null
                    stopDisplayUpdates()
                    eventJob = null
                    mutableState.value = block(mutableState.value).copy(shellChoices = null, inputTarget = null, security = null)
                    if (shellExited && wasConnected) onExited?.invoke()
                    // One immediate attempt on confirmed loss while displayed. A failed dial,
                    // rejected trust prompt or repeatedly dropped replacement cannot loop.
                    else if (retryOnDemand && !retriedLoss) presentedConfig()?.let(::recoverIfNeeded)
                }
            }
        } finally {
            // Retire the native entry even if exit handling cancels this poller.
            withContext(NonCancellable + Dispatchers.IO) { runCatching { session.releaseShell() } }
        }
    }

    private suspend fun update(session: NativeSession, block: (TerminalConnectionState) -> TerminalConnectionState) {
        withContext(Dispatchers.Main.immediate) {
            if (nativeSession === session) mutableState.value = block(mutableState.value)
        }
    }

    override fun close() {
        presentedViews.clear()
        stopConnection()
    }

    private fun stopConnection() {
        cancelProbe()
        uploads.cancel()
        connectionFingerprint = null
        alerts?.invalidate(this)
        returnTicket = null
        recovering = false
        retryOnDemand = false
        stopDisplayUpdates()
        connectJob?.cancel()
        connectJob = null
        eventJob?.cancel()
        eventJob = null
        val session = nativeSession
        nativeSession = null
        mutableState.value = mutableState.value.copy(
            status = uiText(R.string.terminal_status_disconnected),
            security = null,
            inputTarget = null,
            hostKeyPrompt = null,
            shellChoices = null,
            busy = false,
            connected = false,
        )
        scope.launch(Dispatchers.IO) { runCatching { session?.releaseShell() } }
    }
}
