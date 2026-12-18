/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import android.content.Context
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.files.LinkedSftpHost
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.core.TerminalRenderSnapshot
import cc.galaxnet.novascale.nativecore.NativeSession
import cc.galaxnet.novascale.nativecore.NativeTerminalTheme
import cc.galaxnet.novascale.remote.HostKeyPrompt
import cc.galaxnet.novascale.remote.KnownHostStore
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.remote.SshSecurity
import cc.galaxnet.novascale.remote.sshStartError
import cc.galaxnet.novascale.remote.startSshSession
import cc.galaxnet.novascale.terminalfeature.TerminalReturnTicket
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploadRoute
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploadState
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploads
import cc.galaxnet.novascale.ui.UiText
import cc.galaxnet.novascale.ui.asUiText
import cc.galaxnet.novascale.ui.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal data class HerdrRemoteSession(val name: String, val running: Boolean, val isDefault: Boolean)

internal fun herdrSessionOptions(sessions: List<HerdrRemoteSession>, selected: String, existingOnly: Boolean = false): List<HerdrRemoteSession> =
    (sessions + HerdrRemoteSession("default", false, true) + HerdrRemoteSession(selected, false, selected == "default"))
        .filter { isValidHerdrSessionName(it.name) && (!existingOnly || it.running) }.distinctBy { it.name }
        .sortedWith(compareByDescending<HerdrRemoteSession> { it.name == "default" }.thenByDescending { it.running }.thenBy { it.name })

internal fun isValidHerdrExecutable(value: String): Boolean =
    value.length < 4096 && value.none { it == '\u0000' || it == '\r' || it == '\n' }

/** The exact attachment and target epoch represented by a displayed snapshot. */
internal data class HerdrInputTarget(val sessionId: Long, val epoch: Long)

internal data class HerdrUploadTarget(
    val terminal: HerdrCoreTarget?,
    val frame: HerdrInputTarget,
    val bootId: String = "",
    val paneId: String = "",
) {
    fun matchesForPaste(current: HerdrUploadTarget?, displayed: HerdrInputTarget?): Boolean {
        if (current == null || current.frame != displayed || current.frame.sessionId != frame.sessionId) return false
        if (terminal != null) return current.terminal == terminal && current.frame == frame
        // The file picker or IME may resize a TUI without changing its actual input destination.
        return current.terminal == null && bootId.isNotBlank() && bootId == current.bootId &&
            paneId.isNotBlank() && paneId == current.paneId
    }
}

internal fun herdrInputAllowed(
    connected: Boolean,
    activeSessionId: Long?,
    current: HerdrInputTarget?,
    displayed: HerdrInputTarget?,
): Boolean = connected && displayed != null && displayed.epoch > 0 &&
    displayed == current && displayed.sessionId == activeSessionId

internal data class HerdrResize(val columns: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int)
internal data class HerdrDisplaySettings(val improveTextContrast: Boolean, val focused: Boolean)

/** One sender owns the JNI command path; input is bounded and resizes keep only the latest size. */
internal class HerdrInputDispatcher(
    scope: CoroutineScope,
    private val deliver: suspend (ByteArray, HerdrInputTarget) -> Boolean,
    private val onFailure: () -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val deliverResize: suspend (HerdrResize) -> Boolean = { true },
    private val deliverTheme: suspend (NativeTerminalTheme) -> Boolean = { true },
    private val deliverAttach: suspend (String, Boolean) -> Boolean = { _, _ -> true },
    private val deliverAction: suspend (HerdrActionRequest) -> Boolean = { true },
    private val deliverResume: suspend () -> Boolean = { true },
    private val deliverDisplay: suspend (HerdrDisplaySettings) -> Boolean = { true },
    private val deliverProbe: suspend (String) -> Boolean = { true },
    private val deliverCore: suspend (HerdrCoreSelection) -> Boolean = { true },
    private val deliverScroll: suspend (Int, HerdrInputTarget) -> Boolean = { _, _ -> true },
) {
    private sealed interface Command {
        data class Input(val bytes: ByteArray, val target: HerdrInputTarget) : Command
        data class Attach(val name: String, val existingOnly: Boolean) : Command
        data class Core(val selection: HerdrCoreSelection) : Command
        data class Scroll(val rows: Int, val target: HerdrInputTarget) : Command
        data class Resize(val size: HerdrResize) : Command
        data class Theme(val theme: NativeTerminalTheme) : Command
        data class Display(val settings: HerdrDisplaySettings) : Command
        data class Action(val request: HerdrActionRequest) : Command
        data object Resume : Command
        data class Probe(val nonce: String) : Command
    }
    private val queue = Channel<Command>(INPUT_QUEUE_CAPACITY)
    private val scrolls = Channel<Unit>(Channel.CONFLATED)
    private var pendingScroll: Command.Scroll? = null
    private val sizes = Channel<HerdrResize>(Channel.CONFLATED)
    private val themes = Channel<NativeTerminalTheme>(Channel.CONFLATED)
    private val displays = Channel<HerdrDisplaySettings>(Channel.CONFLATED)
    private val stopped = AtomicBoolean(false)
    private val worker = scope.launch(dispatcher) {
        try {
            while (true) {
                val command = select<Command> {
                    sizes.onReceive { Command.Resize(it) }
                    themes.onReceive { Command.Theme(it) }
                    displays.onReceive { Command.Display(it) }
                    queue.onReceive { it }
                    scrolls.onReceive {
                        synchronized(scrolls) { checkNotNull(pendingScroll).also { pendingScroll = null } }
                    }
                }
                val accepted = when (command) {
                    is Command.Input -> deliver(command.bytes, command.target)
                    is Command.Attach -> deliverAttach(command.name, command.existingOnly)
                    is Command.Core -> deliverCore(command.selection)
                    is Command.Scroll -> command.rows == 0 || deliverScroll(command.rows, command.target)
                    is Command.Resize -> deliverResize(command.size)
                    is Command.Theme -> deliverTheme(command.theme)
                    is Command.Display -> deliverDisplay(command.settings)
                    is Command.Action -> deliverAction(command.request)
                    Command.Resume -> deliverResume()
                    is Command.Probe -> deliverProbe(command.nonce)
                }
                if (!accepted) {
                    fail()
                    break
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            fail()
        }
    }

    fun offer(bytes: ByteArray, target: HerdrInputTarget): Boolean {
        if (stopped.get()) return false
        if (bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES || target.epoch <= 0) {
            fail()
            return false
        }
        // Callers may reuse their buffers after this returns. The copy is made
        // only for bounded payloads, and the queue retains at most 16 of them.
        if (queue.trySend(Command.Input(bytes.copyOf(), target)).isSuccess) return true
        fail()
        return false
    }

    fun offerAttach(name: String, existingOnly: Boolean): Boolean = enqueue(Command.Attach(name, existingOnly))
    fun offerCore(selection: HerdrCoreSelection): Boolean = enqueue(Command.Core(selection))
    /** A fast fling must never overflow the keyboard queue or close a healthy session. */
    fun offerScroll(rows: Int, target: HerdrInputTarget): Boolean = synchronized(scrolls) {
        if (stopped.get()) return false
        val previous = pendingScroll
        val carried = if (previous?.target == target) previous.rows else 0
        pendingScroll = Command.Scroll((carried + rows.coerceIn(-300, 300)).coerceIn(-2000, 2000), target)
        previous != null || scrolls.trySend(Unit).isSuccess
    }
    fun offerAction(request: HerdrActionRequest): Boolean = enqueue(Command.Action(request))
    fun offerResume(): Boolean = enqueue(Command.Resume)
    fun offerProbe(nonce: String): Boolean = enqueue(Command.Probe(nonce))

    fun offerResize(size: HerdrResize): Boolean {
        if (stopped.get()) return false
        if (sizes.trySend(size).isSuccess) return true
        fail()
        return false
    }

    fun offerTheme(theme: NativeTerminalTheme): Boolean {
        if (stopped.get()) return false
        if (themes.trySend(theme).isSuccess) return true
        fail()
        return false
    }

    fun offerDisplay(settings: HerdrDisplaySettings): Boolean {
        if (stopped.get()) return false
        if (displays.trySend(settings).isSuccess) return true
        fail()
        return false
    }

    private fun enqueue(command: Command): Boolean {
        if (stopped.get()) return false
        if (queue.trySend(command).isSuccess) return true
        fail()
        return false
    }

    private fun fail() {
        if (stopped.compareAndSet(false, true)) {
            queue.cancel()
            scrolls.cancel()
            sizes.cancel()
            themes.cancel()
            displays.cancel()
            onFailure()
        }
    }

    suspend fun stop() {
        stopped.set(true)
        queue.cancel()
        scrolls.cancel()
        sizes.cancel()
        themes.cancel()
        displays.cancel()
        worker.cancelAndJoin()
    }

    private companion object {
        const val INPUT_QUEUE_CAPACITY = 16
        const val MAX_INPUT_BYTES = 256 * 1024
    }
}

/** Identifies a remote session without retaining its authentication secrets. */
internal data class HerdrSessionIdentity(
    val tailnetId: String,
    val hostId: String,
    val port: Int,
    val username: String,
    val sessionName: String,
) {
    init {
        require(tailnetId.isNotBlank() && hostId.isNotBlank() && username.isNotBlank())
        require(port in 1..65535 && isValidHerdrSessionName(sessionName))
    }
}

internal fun isValidHerdrSessionName(name: String): Boolean =
    name.length in 1..64 && name != "." && name != ".." && name.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-'
    }

internal data class HerdrState(
    val status: UiText = uiText(R.string.terminal_status_preparing),
    val busy: Boolean = false,
    val connected: Boolean = false,
    val choosingSession: Boolean = false,
    val sessions: List<HerdrRemoteSession> = emptyList(),
    val sessionName: String? = null,
    val snapshot: TerminalRenderSnapshot? = null,
    val snapshotTarget: HerdrInputTarget? = null,
    val navigation: HerdrNavigation = HerdrNavigation(),
    val actionPending: Long? = null,
    val actionError: UiText? = null,
    val hostKeyPrompt: HostKeyPrompt? = null,
    val security: SshSecurity? = null,
    val recovering: Boolean = false,
    val stoppedByService: Boolean = false,
    val coreInventory: HerdrCoreInventory? = null,
    val coreTarget: HerdrCoreTarget? = null,
    val corePinScope: String = "",
)

internal data class HerdrSessionSummary(val key: String, val hostName: String, val sessionName: String,
    val connected: Boolean, val busy: Boolean, val core: Boolean = false)

/** One attachment; UI disposal must not call close when retaining a session. */
internal class HerdrController(
    context: Context,
    private val tailnet: TailnetBackend,
    private val scope: CoroutineScope,
    private val usage: cc.galaxnet.novascale.billing.HerdrUsageManager? = null,
    private val hostIdentity: String = "",
    val core: Boolean = false,
) : AutoCloseable {
    private val knownHosts = KnownHostStore(context.applicationContext)
    private val app = context.applicationContext
    private val lifecycle = (context.applicationContext as? NovaScaleApplication)?.terminalLifecycle
    private var returnTicket: TerminalReturnTicket? = null
    private val presentations = mutableSetOf<Any>()
    private val mutableState = MutableStateFlow(HerdrState())
    val state = mutableState.asStateFlow()
    private val mutableClipboardWrites = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val clipboardWrites = mutableClipboardWrites.asSharedFlow()
    private val mutableNotices = MutableSharedFlow<UiText>(extraBufferCapacity = 1)
    val notices = mutableNotices.asSharedFlow()
    private var session: NativeSession? = null
    private var connectJob: Job? = null
    private var eventJob: Job? = null
    private var inputDispatcher: HerdrInputDispatcher? = null
    private var config: RemoteConnectionConfig? = null
    val activeTransport: SshTransport?
        get() = if (session != null || connectJob?.isActive == true) config?.transport else null
    val configuredTransport: SshTransport? get() = config?.transport
    var executable = ""
        private set
    private var selectedName: String? = null
    private var coreTarget: HerdrCoreTarget? = null
    private var pendingCore: HerdrCoreSelection? = null
    private var coreFailure: UiText? = null
    private val alerts = HerdrAlerts(android.os.SystemClock::elapsedRealtime)
    private val pins by lazy { (app as NovaScaleApplication).herdrCorePins }
    val pinnedCore by lazy { pins.observe(state.map { it.corePinScope to it.coreInventory }) }
    private var confirmedCoreFrame: HerdrInputTarget? = null
    private var connectionFingerprint: String? = null
    val uploads = TerminalUploads(app, scope, ::uploadRoute)

    private fun uploadRoute(target: HerdrUploadTarget): TerminalUploadRoute? {
        val current = state.value
        val active = session ?: return null
        if (!current.connected || current.busy || current.actionPending != null || active.id != target.frame.sessionId) return null
        if (core) {
            // The foreground probe can briefly clear snapshotTarget after the file picker.
            val terminal = target.terminal ?: return null
            if (confirmedCoreFrame != target.frame || current.coreTarget != terminal ||
                current.coreInventory?.canUpload != true || current.coreInventory.target(terminal.terminalId) != terminal) return null
            return TerminalUploadRoute.Core(active, terminal.coreId, terminal.terminalId, terminal.machineCoreId, target.frame.epoch)
        }
        // Resizing the TUI (e.g. hiding the IME for Files) advances its input epoch.
        // The SFTP destination is the same SSH host. Reject a different viewer, boot or pane.
        val saved = config ?: return null
        val fingerprint = connectionFingerprint ?: return null
        if (target.terminal != null || target.bootId.isBlank() || target.bootId != current.navigation.bootId ||
            target.paneId != current.navigation.focusedPaneId || knownHosts.fingerprint(saved) != fingerprint) return null
        return TerminalUploadRoute.Sftp(active, saved, tailnet, fingerprint)
    }

    fun linkHost(target: HerdrInputTarget): LinkedSftpHost? {
        val current = state.value
        val saved = config ?: return null
        val fingerprint = connectionFingerprint ?: return null
        if (!current.connected || current.recovering || current.actionPending != null ||
            session?.id != target.sessionId || current.snapshotTarget != target ||
            knownHosts.fingerprint(saved) != fingerprint) return null
        // A registered machine behind Core is not necessarily the SSH endpoint.
        if (core && (current.coreTarget == null || current.coreTarget.machineCoreId != null)) return null
        return LinkedSftpHost(saved, tailnet, fingerprint)
    }

    fun uploadTarget(): HerdrUploadTarget? {
        val current = state.value
        val frame = current.snapshotTarget ?: return null
        if (!current.connected || current.recovering || current.busy || current.actionPending != null ||
            uploads.state.value.busy) return null
        if (core) {
            if (current.coreInventory?.canUpload != true) return null
            return HerdrUploadTarget(coreTarget ?: return null, frame)
        }
        val navigation = current.navigation
        if (!navigation.ready || navigation.bootId.isBlank() || connectionFingerprint == null) return null
        return HerdrUploadTarget(null, frame, navigation.bootId, navigation.focusedPaneId)
    }

    /** Called both at confirmation and immediately before descriptor handoff. */
    fun shareCurrent(target: HerdrUploadTarget, saved: RemoteConnectionConfig): Boolean {
        val active = config ?: return false
        val key = connectionFingerprint ?: return false
        val current = state.value
        return active.sameCoreDestination(saved) && knownHosts.fingerprint(active) == key &&
            !current.recovering && current.snapshotTarget != null && uploadRoute(target) != null &&
            if (core) current.snapshotTarget == target.frame
            else current.navigation.ready && target.paneId.isNotBlank()
    }

    fun pinCore(inventory: HerdrCoreInventory, address: String, enabled: Boolean) {
        val current = state.value
        val target = inventory.target(address) ?: return
        if (current.coreInventory !== inventory || current.corePinScope.isEmpty()) return
        scope.launch {
            try { pins.set(current.corePinScope, target, enabled) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableNotices.tryEmit(uiText(R.string.herdr_core_pin_error)) }
        }
    }

    fun scrollCore(rows: Int, displayed: HerdrInputTarget?) {
        val current = state.value
        if (!core || !current.connected || current.busy || current.recovering || displayed == null ||
            current.snapshotTarget != displayed) return
        inputDispatcher?.offerScroll(rows, displayed)
    }
    var onAlert: HerdrAlertCallback? = null
    var onAlertsInvalidated: (() -> Unit)? = null

    private fun invalidateAlerts() {
        alerts.clear()
        onAlertsInvalidated?.invoke()
    }

    fun canOpenAlert(target: HerdrAlertTarget): Boolean {
        val current = state.value
        if (target.sessionId != session?.id || !current.connected || current.busy || current.recovering ||
            current.hostKeyPrompt != null || current.actionPending != null) return false
        if (core) return target.coreTarget?.let { current.coreInventory?.reattach(it) } != null
        val nav = current.navigation
        return nav.ready && target.coreTarget == null && target.bootId == nav.bootId && nav.hasPane(target.paneId) &&
            (nav.isFocused(target.paneId) || nav.allows(HerdrAction("pane.focus", target.paneId)))
    }

    private fun selected(target: HerdrAlertTarget) = if (core) coreTarget == target.coreTarget
        else state.value.navigation.isFocused(target.paneId)

    private fun onTuiProjection(active: NativeSession) {
        val current = mutableState.value
        if (current.actionPending != null) return
        alerts.projection(active.id, current.navigation, presented) { target, reason, title ->
            if (canOpenAlert(target)) onAlert?.invoke(target, reason, title)
        }
    }

    fun isViewingAlert(target: HerdrAlertTarget): Boolean = presented && canOpenAlert(target) && selected(target)

    fun openAlert(target: HerdrAlertTarget): Boolean {
        if (!canOpenAlert(target)) return false
        if (selected(target)) return true
        if (core) {
            val current = state.value
            val inventory = current.coreInventory ?: return false
            if (current.snapshotTarget == null || uploads.state.value.busy) return false
            selectCore(inventory, target.coreTarget?.terminalId ?: return false)
            return state.value.busy
        }
        performAction(HerdrAction("pane.focus", target.paneId), target.bootId)
        return state.value.actionPending != null
    }
    private var actionSerial = 0L
    private var connectionGeneration = 0L
    private var columns = 80
    private var rows = 24
    private var cellWidth = 8
    private var cellHeight = 16
    private var theme: NativeTerminalTheme? = null
    private var improveTextContrast = true
    private var visitId: String? = null
    private var visitIdentity: String? = null
    private var visitConnected = false
    private var presented = false
    private var selectionJob: Job? = null
    private var recoveryJob: Job? = null
    private var recoverySerial = 0L
    private var needsRecovery = false
    private var replacingConnection = false
    private var healthProbe: Pair<String, CompletableDeferred<Boolean>>? = null
    private var restoreViewportAfterRecovery = false

    val usageState get() = usage?.state
    fun setPresented(owner: Any, visible: Boolean) {
        if (visible) presentations.add(owner) else presentations.remove(owner)
        val value = presentations.isNotEmpty()
        if (presented == value) return
        presented = value
        inputDispatcher?.offerDisplay(HerdrDisplaySettings(improveTextContrast, presented))
        if (!value) {
            cancelRecovery(clearNeeded = false)
        } else if (mutableState.value.hostKeyPrompt == null && !mutableState.value.stoppedByService) {
            // Check the retained endpoint after long absences and route changes.
            val ticket = returnTicket
            if (ticket != null && (ticket.claim() || !mutableState.value.connected)) {
                needsRecovery = true
            }
            recoverIfNeeded()
        }
        scope.launch { syncUsage() }
    }

    internal fun checkNetworkChange() {
        val current = mutableState.value
        if (!presented || current.stoppedByService || current.hostKeyPrompt != null ||
            current.busy || current.recovering || !current.connected || returnTicket?.claim() != true) return
        needsRecovery = true
        recoverIfNeeded()
    }
    private suspend fun syncUsage() {
        val id = visitId ?: return
        try { usage?.setActive(id, presented && mutableState.value.connected && !mutableState.value.recovering && !mutableState.value.busy) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutableNotices.tryEmit(uiText(R.string.pro_storage_error)) }
    }
    private suspend fun admit(config: RemoteConnectionConfig, executable: String, name: String?, coreId: String? = null,
        machineCoreId: String? = null) {
        val meter = usage ?: return
        val identity = name?.let { herdrVisitIdentity(config, hostIdentity, executable, it, coreId, machineCoreId) }
        if (visitId != null && identity != null && visitIdentity == identity) return
        finishVisit()
        visitId = if (identity == null) meter.reserveCreation() else meter.reserve(identity)
        visitIdentity = identity
        visitConnected = false
    }
    private suspend fun finishVisit() {
        val id = visitId ?: return
        usage?.end(id)
        visitId = null; visitIdentity = null; visitConnected = false
    }
    private suspend fun failedVisit() {
        syncUsage()
        if (!visitConnected) {
            try { finishVisit() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableNotices.tryEmit(uiText(R.string.pro_storage_error)) }
        }
    }

    private fun cancelRecovery(clearNeeded: Boolean = true) {
        recoverySerial++
        recoveryJob?.cancel()
        recoveryJob = null
        healthProbe = null
        if (replacingConnection) {
            connectJob?.cancel()
            session?.requestClose()
        }
        replacingConnection = false
        if (clearNeeded) { needsRecovery = false; restoreViewportAfterRecovery = false }
        mutableState.value = mutableState.value.copy(recovering = false)
    }

    private fun recoverIfNeeded() {
        val saved = config ?: return
        val name = selectedName ?: return
        if (!needsRecovery || !presented || recoveryJob?.isActive == true) return
        if (core && mutableState.value.busy) {
            // An explicit viewer switch has its own first-paint deadline. Never replace its
            // in-flight create with a return probe or replay it after an uncertain result.
            needsRecovery = false
            return
        }
        val serial = ++recoverySerial
        mutableState.value = mutableState.value.copy(recovering = true,
            status = uiText(R.string.herdr_restoring), snapshotTarget = null)
        recoveryJob = scope.launch {
            try {
                syncUsage()
                if (core) uploads.state.first { !it.busy }
                val healthy = if (session != null && mutableState.value.connected) {
                    val nonce = java.util.UUID.randomUUID().toString()
                    val response = CompletableDeferred<Boolean>()
                    healthProbe = nonce to response
                    inputDispatcher?.offerProbe(nonce) == true && withTimeoutOrNull(5_000) {
                        if (!response.await()) false else state.first {
                            !it.connected || it.snapshotTarget != null && (core || it.navigation.ready) && it.actionPending == null
                        }.connected
                    } == true
                } else false
                ensureActive()
                if (!healthy) {
                    // The server owns the shells. Replace only this client and
                    // retain the selected remote session and its usage visit.
                    replacingConnection = true
                    startConnection(saved, executable, name, preservePresentation = true)
                    val result = withTimeoutOrNull(20_000) {
                        connectJob?.join()
                        state.first { it.hostKeyPrompt != null || !it.busy && !it.connected || it.connected && it.snapshotTarget != null }
                    }
                    if (result == null) {
                        connectJob?.cancelAndJoin()
                        closeNative()
                        mutableState.value = mutableState.value.copy(connected = false, security = null, busy = false,
                            snapshotTarget = null, status = uiText(R.string.herdr_recovery_failed))
                    }
                } else mutableState.value = mutableState.value.copy(status = uiText(R.string.status_connected))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                connectJob?.cancelAndJoin()
                closeNative()
                mutableState.value = mutableState.value.copy(connected = false, security = null, busy = false,
                    snapshotTarget = null, status = uiText(R.string.herdr_recovery_failed))
            } finally {
                if (serial == recoverySerial) {
                    healthProbe = null
                    replacingConnection = false
                    needsRecovery = false
                    recoveryJob = null
                    mutableState.value = mutableState.value.copy(recovering = false)
                    if (restoreViewportAfterRecovery && mutableState.value.connected) {
                        if (!core) mutableState.value = mutableState.value.copy(snapshotTarget = null)
                        inputDispatcher?.offerResume()
                    }
                    restoreViewportAfterRecovery = false
                    syncUsage()
                }
            }
        }
    }

    fun connect(config: RemoteConnectionConfig, executable: String = "", sessionName: String? = null) {
        if (mutableState.value.stoppedByService) return
        if (core && !isValidHerdrCoreExecutable(executable)) {
            mutableState.value = mutableState.value.copy(status = uiText(R.string.herdr_core_invalid_executable))
            return
        }
        cancelRecovery()
        // A changed route, account, or command cannot inherit another server's target.
        if (core && (sessionName == null || executable != this.executable ||
                this.config?.let { config.sameCoreDestination(it) } != true)) coreTarget = null
        startConnection(config, executable, if (core && coreTarget == null) null else sessionName)
    }

    /** Discovery cannot displace a retained TUI until the user confirms switching sessions. */
    fun tuiSessionBrowser() = HerdrController(app, tailnet, scope)

    // A return probe or explicit retry may reconnect while the share review is visible.
    var reviewingShare = false

    fun switchToRunningSession(saved: RemoteConnectionConfig, executable: String, name: String) {
        if (core || state.value.stoppedByService || !isValidHerdrSessionName(name)) return
        cancelRecovery()
        // Discover again on the new authenticated connection. A vanished session must
        // not fall through to the ordinary TUI path that can start a new session.
        startConnection(saved, executable, name, existingOnly = true)
    }

    private fun startConnection(config: RemoteConnectionConfig, executable: String, sessionName: String?,
                                preservePresentation: Boolean = false, existingOnly: Boolean = reviewingShare) {
        config.validate()?.let { mutableState.value = HerdrState(status = it); return }
        require(core || sessionName == null || isValidHerdrSessionName(sessionName))
        require(isValidHerdrExecutable(executable))
        returnTicket = null
        invalidateAlerts()
        uploads.disconnected()
        pendingCore = null
        confirmedCoreFrame = null
        coreFailure = null
        val generation = ++connectionGeneration
        selectionJob?.cancel()
        session?.requestClose()
        this.config = config
        connectionFingerprint = null
        this.executable = executable
        selectedName = sessionName
        val previous = connectJob
        previous?.cancel()
        // Clear the old picker's/terminal's readiness before cleanup suspends.
        // Otherwise a rapid selection can target the session being retired.
        val connecting = if (preservePresentation) mutableState.value.copy(status = uiText(R.string.herdr_restoring),
            busy = true, connected = false, security = null, recovering = true, snapshotTarget = null, actionPending = null, actionError = null,
            hostKeyPrompt = null, coreInventory = null)
        else HerdrState(status = uiText(R.string.terminal_status_dialing, config.endpoint), busy = true, sessionName = sessionName,
            corePinScope = if (core) herdrVisitIdentity(config, hostIdentity, executable, "pins", "core") else "")
        mutableState.value = connecting
        connectJob = scope.launch {
            syncUsage()
            previous?.join()
            closeNative()
            coroutineContext.ensureActive()
            mutableState.value = connecting
            var created: NativeSession? = null
            try {
                if (sessionName == null) finishVisit()
                else if (!core) admit(config, executable, sessionName)
                val expected = knownHosts.fingerprint(config)
                created = startSshSession(app, config, tailnet, expected) { base ->
                    val request = base.withTerminal(columns, rows, theme)
                    if (core) NativeSession.prepareHerdrCore(request, executable)
                    else NativeSession.prepareHerdr(request, executable, sessionName,
                        improveTextContrast = improveTextContrast, focused = presented, existingOnly = existingOnly)
                }
                coroutineContext.ensureActive()
                val active = checkNotNull(created)
                session = active
                connectionFingerprint = expected
                created = null
                inputDispatcher = HerdrInputDispatcher(
                    scope = scope,
                    deliver = { bytes, target ->
                        // A view can detach or switch target while an item is
                        // queued. Discard it before JNI if it is no longer
                        // authorized; Rust checks the epoch again on receipt.
                        val allowed = withContext(Dispatchers.Main.immediate) {
                            val current = mutableState.value
                            session === active && connectionGeneration == generation && !current.recovering && current.actionPending == null && herdrInputAllowed(
                                current.connected, active.id, current.snapshotTarget, target,
                            )
                        }
                        !allowed || active.sendHerdrInput(bytes, target.epoch)
                    },
                    onFailure = {
                        scope.launch(Dispatchers.Main.immediate) {
                            if (session === active && connectionGeneration == generation) {
                                invalidateAlerts()
                                uploads.disconnected()
                                mutableState.value = mutableState.value.copy(
                                    status = if (creatingCore) uiText(R.string.herdr_core_create_unknown)
                                        else uiText(R.string.terminal_status_failed),
                                    busy = false, connected = false, security = null, snapshotTarget = null,
                                )
                                val probe = healthProbe?.second
                                closeNative()
                                probe?.complete(false)
                            }
                        }
                    },
                    deliverResize = { size ->
                        val valid = withContext(Dispatchers.Main.immediate) { session === active && connectionGeneration == generation }
                        !valid || active.resize(size.columns, size.rows, size.cellWidth, size.cellHeight)
                    },
                    deliverTheme = { next ->
                        val valid = withContext(Dispatchers.Main.immediate) { session === active && connectionGeneration == generation }
                        !valid || active.setTerminalTheme(next)
                    },
                    deliverDisplay = { next ->
                        val valid = withContext(Dispatchers.Main.immediate) { session === active && connectionGeneration == generation }
                        !valid || active.setHerdrDisplay(next.improveTextContrast, next.focused)
                    },
                    deliverAttach = { name, requireRunning ->
                        val valid = withContext(Dispatchers.Main.immediate) { session === active && connectionGeneration == generation }
                        !valid || active.attachHerdr(name, requireRunning)
                    },
                    deliverCore = { selection ->
                        val valid = withContext(Dispatchers.Main.immediate) {
                            session === active && connectionGeneration == generation && pendingCore === selection
                        }
                        val creation = selection.creation
                        !valid || if (selection.terminalId == null) active.createHerdrCore(selection.coreId,
                            creation?.name, creation?.cwd, creation?.spaceId, selection.epoch)
                            else active.attachHerdrCore(selection.coreId, selection.terminalId, selection.machineCoreId, selection.epoch)
                    },
                    deliverScroll = { rows, target ->
                        val valid = withContext(Dispatchers.Main.immediate) {
                            session === active && connectionGeneration == generation && state.value.snapshotTarget == target
                        }
                        !valid || active.scrollTerminal(rows)
                    },
                    deliverResume = {
                        val valid = withContext(Dispatchers.Main.immediate) { session === active && connectionGeneration == generation }
                        !valid || active.resumeHerdr()
                    },
                    deliverProbe = { nonce ->
                        val valid = withContext(Dispatchers.Main.immediate) { session === active && connectionGeneration == generation }
                        !valid || active.probeHerdr(nonce)
                    },
                    deliverAction = { request ->
                        val valid = withContext(Dispatchers.Main.immediate) { session === active && connectionGeneration == generation }
                        !valid || active.sendHerdrAction(request.id, request.bootId, request.action.method, request.action.targetId, request.action.label)
                    },
                )
                // Apply changes made while dialing or showing the session picker.
                theme?.let { inputDispatcher?.offerTheme(it) }
                inputDispatcher?.offerDisplay(HerdrDisplaySettings(improveTextContrast, presented))
                mutableState.value = mutableState.value.copy(status = uiText(R.string.terminal_status_negotiating))
                eventJob = scope.launch(Dispatchers.IO) { poll(active, generation) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: cc.galaxnet.novascale.billing.ProLimitReached) {
                mutableState.value = HerdrState(status = uiText(R.string.pro_herdr_limit), sessionName = sessionName)
            } catch (error: Exception) {
                if (connectionGeneration == generation) {
                    mutableState.value = HerdrState(status = error.sshStartError(R.string.terminal_status_start_failed), sessionName = sessionName)
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { created?.close() }
                if (session == null && connectionGeneration == generation) withContext(NonCancellable) { failedVisit() }
            }
        }
    }

    fun connectIfNeeded(config: RemoteConnectionConfig) {
        if (mutableState.value.stoppedByService || mutableState.value.hostKeyPrompt != null) return
        if (mutableState.value.recovering) { restoreViewportAfterRecovery = true; return }
        if (session == null && connectJob?.isActive != true) reconnect(config)
        else if (mutableState.value.connected) {
            // The Sessions list retains the bridge. Opening its screen must
            // restore the live viewport once, independently of layout/IME resizes.
            if (!core) mutableState.value = mutableState.value.copy(snapshotTarget = null)
            inputDispatcher?.offerResume()
        }
    }

    fun reconnect(config: RemoteConnectionConfig) = connect(config, executable, selectedName)

    fun discover(config: RemoteConnectionConfig, executable: String = this.executable) = connect(config, executable)

    private val creatingCore get() = pendingCore?.let { it.terminalId == null } == true

    private fun failCore(active: NativeSession, error: UiText) {
        if (session !== active) return
        coreFailure = error
        mutableState.value = mutableState.value.copy(
            status = error, busy = false, connected = false, security = null, choosingSession = false,
            coreInventory = null, snapshotTarget = null,
        )
        active.requestClose()
    }

    /** An inventory authorizes selection on this connection only. Never infer a target from a label. */
    private suspend fun publishCoreInventory(active: NativeSession, inventory: HerdrCoreInventory?) {
        if (inventory == null) return failCore(active, uiText(R.string.herdr_core_invalid_inventory))
        if (pendingCore != null || mutableState.value.connected) {
            if (inventory.coreId != (pendingCore?.coreId ?: coreTarget?.coreId)) {
                return failCore(active, uiText(R.string.herdr_core_target_missing))
            }
            if (pendingCore == null && coreTarget?.let(inventory::reattach) == null) {
                return failCore(active, uiText(R.string.herdr_core_target_missing))
            }
            if (pendingCore == null) {
                coreTarget?.let { inventory.byId[it.terminalId]?.label }?.let { selectedName = it }
            }
            mutableState.value = mutableState.value.copy(coreInventory = inventory, sessionName = selectedName)
            return
        }
        val retained = coreTarget
        val generation = connectionGeneration
        if (retained != null) {
            val exact = inventory.reattach(retained)
            if (exact != null) {
                // A fresh publication can arrive while the reservation write suspends.
                if (selectionJob?.isActive != true) beginCoreSelection(exact)
                else mutableState.value = mutableState.value.copy(coreInventory = inventory)
                return
            }
            selectionJob?.cancelAndJoin()
            if (session !== active || connectionGeneration != generation) return
            coreTarget = null
            selectedName = null
            try {
                finishVisit()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (connectionGeneration == generation) failCore(active, uiText(R.string.pro_storage_error))
                return
            }
            if (session !== active || connectionGeneration != generation) return
            mutableState.value = HerdrState(status = uiText(R.string.herdr_core_target_missing),
                corePinScope = mutableState.value.corePinScope,
                coreInventory = inventory, choosingSession = true)
            return
        }
        mutableState.value = if (selectionJob?.isActive == true)
            mutableState.value.copy(coreInventory = inventory)
        else mutableState.value.copy(coreInventory = inventory, choosingSession = true, busy = false)
    }

    fun selectCore(inventory: HerdrCoreInventory, terminalId: String?) = selectCore(inventory, terminalId, null)

    fun createCore(inventory: HerdrCoreInventory, creation: HerdrCoreCreation) =
        selectCore(inventory, null, creation)

    private fun selectCore(inventory: HerdrCoreInventory, terminalId: String?, creation: HerdrCoreCreation?): Boolean {
        val current = mutableState.value
        if (!core || current.coreInventory !== inventory || current.busy || current.recovering || uploads.state.value.busy ||
            current.hostKeyPrompt != null || pendingCore != null || selectionJob?.isActive == true) return false
        val epoch = if (current.connected) {
            if (terminalId != null && coreTarget == inventory.target(terminalId)) return true
            current.snapshotTarget?.epoch ?: return false
        } else if (current.choosingSession) 0L else return false
        val selection = inventory.selection(terminalId, epoch, creation) ?: return false
        beginCoreSelection(selection)
        return true
    }

    private fun beginCoreSelection(selection: HerdrCoreSelection) {
        val inventory = selection.inventory
        val saved = config ?: return
        val active = session ?: return
        val generation = connectionGeneration
        val previous = mutableState.value
        mutableState.value = previous.copy(coreInventory = inventory, busy = true, snapshotTarget = null,
            choosingSession = false, status = uiText(R.string.shell_opening))
        selectionJob = scope.launch {
            try {
                if (selection.epoch > 0L) {
                    visitId?.let { usage?.setActive(it, false) }
                } else admit(saved, executable, selection.terminalId, inventory.coreId, selection.machineCoreId)
                ensureActive()
                if (connectionGeneration != generation || session !== active) {
                    if (connectionGeneration == generation) failedVisit()
                    return@launch
                }
                val latest = selection.revalidate(mutableState.value.coreInventory)
                if (latest == null) {
                    val missing = uiText(R.string.herdr_core_target_missing)
                    if (selection.epoch > 0L && mutableState.value.connected) {
                        mutableState.value = mutableState.value.copy(busy = false, snapshotTarget = previous.snapshotTarget)
                        mutableNotices.tryEmit(missing)
                        syncUsage()
                    } else {
                        if (coreFailure == null) mutableState.value = mutableState.value.copy(
                            busy = false, choosingSession = true, status = missing)
                        failedVisit()
                    }
                    return@launch
                }
                pendingCore = latest
                if (inputDispatcher?.offerCore(latest) != true) {
                    failCore(active, uiText(R.string.terminal_status_failed))
                    return@launch
                }
                // Native deadlines cover the protocol. Bound the wait for its first usable frame too.
                val result = withTimeoutOrNull(20_000L) { state.first { !it.busy } }
                if (result == null && pendingCore === latest && connectionGeneration == generation) {
                    failCore(active, uiText(if (creatingCore) R.string.herdr_core_create_unknown else R.string.herdr_core_timeout))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (connectionGeneration == generation && session === active && coreFailure == null) {
                    val status = if (error is cc.galaxnet.novascale.billing.ProLimitReached) R.string.pro_herdr_limit
                        else R.string.pro_storage_error
                    mutableState.value = mutableState.value.copy(
                        choosingSession = !previous.connected, busy = false, status = uiText(status),
                        snapshotTarget = previous.snapshotTarget,
                    )
                    if (previous.connected) {
                        mutableNotices.tryEmit(uiText(status))
                        syncUsage()
                    }
                }
            }
        }
    }

    private suspend fun confirmCore(active: NativeSession, payload: JSONObject?, epoch: Long?): Boolean {
        val selection = pendingCore
        val target = selection?.confirm(payload)
        val latest = mutableState.value.coreInventory
        if (selection == null || target == null || epoch == null || epoch <= selection.epoch ||
            payload?.optLong("epoch", 0) != epoch || latest?.target(target.terminalId) != target) {
            failCore(active, uiText(if (creatingCore) R.string.herdr_core_create_unknown else R.string.herdr_core_invalid_inventory))
            return false
        }
        if ((selection.terminalId == null || selection.epoch > 0L) && usage != null) {
            val identity = herdrVisitIdentity(checkNotNull(config), hostIdentity, executable, target.terminalId,
                target.coreId, target.machineCoreId)
            val bound = try {
                visitId?.let {
                    if (selection.epoch > 0L) usage.retarget(it, checkNotNull(visitIdentity), identity)
                    else usage.bindIdentity(it, identity)
                } == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { false }
            if (session !== active || pendingCore !== selection || coreFailure != null) return false
            if (!bound) {
                failCore(active, uiText(R.string.pro_storage_error))
                return false
            }
            visitIdentity = identity
        }
        coreTarget = target
        confirmedCoreFrame = HerdrInputTarget(active.id, epoch)
        selectedName = latest?.byId?.get(target.terminalId)?.label ?: target.terminalId
        pendingCore = null
        return true
    }

    fun selectSession(name: String, existingOnly: Boolean = false) {
        if (core) return
        require(isValidHerdrSessionName(name))
        if (!mutableState.value.choosingSession) return
        session ?: return
        if (selectionJob?.isActive == true) return
        val generation = connectionGeneration
        val saved = config ?: return
        mutableState.value = mutableState.value.copy(busy = true)
        selectionJob = scope.launch {
            try {
                admit(saved, executable, name)
                ensureActive()
                if (connectionGeneration != generation || session == null) return@launch
                selectedName = name
                mutableState.value = mutableState.value.copy(choosingSession = false, busy = true, sessionName = name)
                inputDispatcher?.offerAttach(name, existingOnly)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: cc.galaxnet.novascale.billing.ProLimitReached) {
                mutableState.value = mutableState.value.copy(busy = false, status = uiText(R.string.pro_herdr_limit))
            } catch (_: Exception) {
                mutableState.value = mutableState.value.copy(busy = false, status = uiText(R.string.pro_storage_error))
            }
        }
    }

    fun performAction(action: HerdrAction, bootId: String) {
        val current = mutableState.value
        if (!current.connected || current.recovering || current.actionPending != null || current.navigation.bootId != bootId || !current.navigation.allows(action)) return
        val id = ++actionSerial
        mutableState.value = current.copy(actionPending = id, actionError = null, snapshotTarget = null)
        inputDispatcher?.offerAction(HerdrActionRequest(id, bootId, action))
    }

    fun dismissActionError() { mutableState.value = mutableState.value.copy(actionError = null) }

    fun acceptHostKey() {
        val saved = config ?: return
        val prompt = mutableState.value.hostKeyPrompt ?: return
        knownHosts.trust(saved, prompt.fingerprint)
        connect(saved, executable, selectedName)
    }

    fun rejectHostKey() {
        mutableState.value = mutableState.value.copy(hostKeyPrompt = null, busy = false, status = uiText(R.string.host_key_not_trusted))
        scope.launch { closeNative(); failedVisit() }
    }

    fun canPasteUpload(receipt: TerminalUploadState, displayed: HerdrInputTarget?): Boolean =
        presented && uploads.targetFor(receipt)?.matchesForPaste(uploadTarget(), displayed) == true

    fun send(bytes: ByteArray, displayedTarget: HerdrInputTarget?): Boolean {
        val active = session ?: return false
        val state = mutableState.value
        if (bytes.isEmpty() || state.busy || state.recovering || state.actionPending != null ||
            !herdrInputAllowed(state.connected, active.id, state.snapshotTarget, displayedTarget)) return false
        val target = checkNotNull(displayedTarget)
        // The dispatcher captures the session and epoch and bounds retained
        // input without spawning a coroutine per keystroke.
        return inputDispatcher?.offer(bytes, target) == true
    }

    fun resize(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int) {
        this.columns = columns.coerceIn(20, 500)
        this.rows = rows.coerceIn(5, 300)
        this.cellWidth = cellWidth.coerceIn(1, 512)
        this.cellHeight = cellHeight.coerceIn(1, 512)
        session ?: return
        // Input from the old geometry is no longer safe until the newly sized
        // frame is submitted to the view. Multiple layout events coalesce.
        mutableState.value = mutableState.value.copy(snapshotTarget = null)
        inputDispatcher?.offerResize(HerdrResize(this.columns, this.rows, this.cellWidth, this.cellHeight))
    }

    fun applyTheme(theme: NativeTerminalTheme) {
        if (this.theme == theme) return
        this.theme = theme
        session ?: return
        inputDispatcher?.offerTheme(theme)
    }

    fun setImproveTextContrast(enabled: Boolean) {
        if (improveTextContrast == enabled) return
        improveTextContrast = enabled
        inputDispatcher?.offerDisplay(HerdrDisplaySettings(improveTextContrast, presented))
    }

    private suspend fun poll(active: NativeSession, generation: Long) {
        try {
            while (kotlin.coroutines.coroutineContext.isActive) {
                val event = active.pollEvent() ?: continue
                // Native Herdr already discarded input for an outdated target. Late
                // scroll events are routine. Never replay them or interrupt the user.
                if (event.type == "herdr_input_stale") continue
                val navigation = if (event.type == "herdr_projection") event.payload?.let(HerdrNavigation::parse) else null
                val inventory = if (core && event.type == "herdr_core_inventory") HerdrCoreInventory.parse(event.payload) else null
                val snapshot = if (event.type in setOf("ready", "snapshot_changed", "herdr_action_result", "herdr_health")) {
                    runCatching { active.herdrTerminalSnapshot(fresh = core && event.type == "ready") }.getOrNull()
                } else null
                withContext(Dispatchers.Main.immediate) {
                    if (session !== active || connectionGeneration != generation || coreFailure != null) return@withContext
                    when (event.type) {
                        "authenticated", "ssh_security_changed" -> {
                            val current = mutableState.value
                            mutableState.value = current.copy(security = if (event.type == "authenticated")
                                SshSecurity.authenticated(active.id, event.payload)
                            else current.security?.rekey(active.id, event.payload))
                        }
                        "herdr_core_inventory" -> if (core) publishCoreInventory(active, inventory)
                        "herdr_core_upload_result" -> if (core) event.payload?.let(uploads::complete)
                        "herdr_core_status", "herdr_tui_status" -> {
                            val payload = event.payload ?: return@withContext
                            val notify = onAlert ?: return@withContext
                            val current = mutableState.value
                            if (!current.connected || current.busy || current.recovering) return@withContext
                            val emit: HerdrAlertCallback = { target, reason, title ->
                                if (canOpenAlert(target)) notify(target, reason, title)
                            }
                            if (core && event.type == "herdr_core_status") {
                                current.coreInventory?.let { alerts.core(active.id, it, payload, emit) }
                            } else if (!core && event.type == "herdr_tui_status") {
                                val nav = if (current.actionPending == null) current.navigation else current.navigation.copy(ready = false)
                                alerts.tui(active.id, nav, payload, presented, emit)
                            }
                        }
                        "herdr_health" -> if (event.payload?.optString("nonce") == healthProbe?.first) {
                            val healthy = event.payload?.optBoolean("healthy") == true
                            val epoch = snapshot?.second
                            // A pong may precede the IME/foreground resize frame.
                            // Wait for that frame within the same probe deadline.
                            if (healthy && epoch != null) mutableState.value = mutableState.value.copy(snapshot = snapshot.first,
                                snapshotTarget = HerdrInputTarget(active.id, epoch))
                            healthProbe?.second?.complete(healthy)
                        }
                        "herdr_sessions" -> {
                            val list = event.payload?.optJSONArray("sessions")
                            val sessions = buildList {
                                if (list != null) for (i in 0 until list.length()) {
                                    val item = list.optJSONObject(i) ?: continue
                                    val name = item.optString("name")
                                    if (isValidHerdrSessionName(name)) add(HerdrRemoteSession(name, item.optBoolean("running"), item.optBoolean("default")))
                                }
                            }.distinctBy { it.name }
                            val choosing = selectedName == null
                            mutableState.value = mutableState.value.copy(sessions = sessions, choosingSession = choosing, busy = !choosing)
                        }
                        "herdr_projection" -> {
                            val epoch = event.payload?.optLong("target_epoch", 0)?.takeIf { it > 0 }
                            val previous = mutableState.value.snapshotTarget
                            mutableState.value = mutableState.value.copy(
                                navigation = navigation ?: HerdrNavigation(),
                                snapshotTarget = previous?.takeIf { it.sessionId == active.id && it.epoch == epoch },
                            )
                            onTuiProjection(active)
                        }
                        "herdr_action_result" -> if (event.payload?.optLong("request_id") == mutableState.value.actionPending) {
                            val code = event.payload?.optString("code")
                            val error = when (code) {
                                "ok" -> null
                                "timeout", "invalid_response" -> uiText(R.string.herdr_action_unknown)
                                "stale", "busy" -> uiText(R.string.herdr_action_stale)
                                "unsupported" -> uiText(R.string.herdr_action_unsupported)
                                else -> event.payload?.optString("message")?.takeIf { it.isNotBlank() && it != "null" }?.take(512)?.asUiText()
                                    ?: uiText(R.string.herdr_action_refused)
                            }
                            // Unchanged-target actions can complete without painting. Re-read the
                            // authoritative frame/epoch instead of restoring a pre-action target.
                            mutableState.value = mutableState.value.copy(actionPending = null, actionError = error,
                                snapshot = snapshot?.first ?: mutableState.value.snapshot,
                                snapshotTarget = snapshot?.second?.let { HerdrInputTarget(active.id, it) })
                            onTuiProjection(active)
                        }
                        "ready" -> {
                            if (core && !confirmCore(active, event.payload, snapshot?.second)) return@withContext
                            if (returnTicket == null) returnTicket = lifecycle?.newTicket()
                            visitConnected = true
                            mutableState.value = mutableState.value.copy(
                                status = uiText(R.string.status_connected), busy = false, connected = true,
                                choosingSession = false, sessionName = selectedName, coreTarget = coreTarget,
                                snapshot = snapshot?.first,
                                snapshotTarget = snapshot?.second?.let { HerdrInputTarget(active.id, it) },
                            )
                            syncUsage()
                        }
                        "snapshot_changed" -> if (snapshot != null && (!core || mutableState.value.connected && !mutableState.value.busy)) mutableState.value = mutableState.value.copy(
                            snapshot = snapshot.first,
                            snapshotTarget = snapshot.second?.let { HerdrInputTarget(active.id, it) },
                        )
                        "clipboard_write" -> event.payload?.optString("text")?.takeIf { it.isNotEmpty() && it.length <= 1024 * 1024 }?.let { mutableClipboardWrites.tryEmit(it) }
                        "host_key_unknown", "host_key_changed" -> event.fingerprint?.let { fingerprint ->
                            mutableState.value = mutableState.value.copy(
                                status = uiText(if (event.type == "host_key_changed") R.string.host_key_changed_warning else R.string.host_key_confirmation),
                                busy = false, connected = false, security = null,
                                hostKeyPrompt = HostKeyPrompt(fingerprint, event.algorithm, event.expectedFingerprint),
                            )
                        }
                        "error", "closed", "event_stream_closed" -> { healthProbe?.second?.complete(false); mutableState.value = mutableState.value.copy(
                            status = when {
                                mutableState.value.hostKeyPrompt != null -> mutableState.value.status
                                creatingCore -> uiText(R.string.herdr_core_create_unknown)
                                core && event.category == "timeout" -> uiText(R.string.herdr_core_timeout)
                                else -> event.message?.asUiText() ?: uiText(R.string.terminal_status_closed)
                            },
                            busy = false, connected = false, security = null, choosingSession = false, coreInventory = null,
                            snapshotTarget = null, actionPending = null,
                        ) }
                    }
                }
                if (event.type in setOf("error", "closed", "event_stream_closed")) break
            }
        } finally {
            active.requestClose()
            val dispatcher = withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (session === active) {
                    session = null
                    invalidateAlerts()
                    uploads.disconnected()
                    pendingCore = null
                    if (mutableState.value.connected) mutableState.value = mutableState.value.copy(
                        connected = false, security = null, busy = false, snapshotTarget = null, actionPending = null,
                        status = uiText(R.string.terminal_status_failed))
                    healthProbe?.second?.complete(false)
                    inputDispatcher.also { inputDispatcher = null }
                } else null
            }
            withContext(NonCancellable) { dispatcher?.stop() }
            withContext(NonCancellable + Dispatchers.IO) { active.close() }
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (connectionGeneration == generation) failedVisit()
            }
        }
    }

    private suspend fun closeNative() {
        // Capture ownership before suspending. Another cleanup path must not
        // clear or close a replacement that appears while this one is waiting.
        val old = session
        session = null
        val poller = eventJob
        eventJob = null
        val dispatcher = inputDispatcher
        inputDispatcher = null
        old?.requestClose()
        withContext(NonCancellable) {
            poller?.cancelAndJoin()
            dispatcher?.stop()
            withContext(Dispatchers.IO) { old?.close() }
        }
    }

    fun stopFromService() {
        close()
        mutableState.value = mutableState.value.copy(stoppedByService = true)
    }

    override fun close() {
        returnTicket = null
        invalidateAlerts()
        uploads.disconnected()
        pendingCore = null
        cancelRecovery()
        connectionGeneration++
        selectionJob?.cancel()
        session?.requestClose()
        val previous = connectJob
        previous?.cancel()
        mutableState.value = HerdrState(status = uiText(R.string.terminal_status_disconnected), sessionName = selectedName)
        connectJob = scope.launch {
            previous?.join()
            closeNative()
            try { finishVisit() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableNotices.tryEmit(uiText(R.string.pro_storage_error)) }
        }
    }
}
