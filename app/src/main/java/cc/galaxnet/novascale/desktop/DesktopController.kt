// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import android.app.Application
import android.os.SystemClock
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.billing.ProLimitReached
import cc.galaxnet.novascale.nativecore.DesktopEvent
import cc.galaxnet.novascale.nativecore.DesktopNative
import cc.galaxnet.novascale.remote.startRemoteSession
import cc.galaxnet.novascale.terminalfeature.TerminalReturnTicket
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class DesktopViewModel(application: Application) : AndroidViewModel(application) {
    private var current: DesktopController? = null
    fun acquire(target: DesktopTarget): DesktopController {
        current?.let { if (it.target == target) return it else it.close() }
        return DesktopController(getApplication(), target).also { current = it }
    }
    fun release(value: DesktopController) {
        if (current === value) {
            current = null
            value.close()
        }
    }
    override fun onCleared() { current?.close() }
}

private class DesktopFailure(val messageRes: Int) : Exception()
private class Output(val surface: Surface) {
    @Volatile var awaitingFrame: DesktopVideo? = null
}
private class Login(var password: String?, val saved: Boolean, val remember: Boolean)
private val DesktopEvent.Failure.messageRes get() = when (reason) {
    "password" -> R.string.desktop_wrong
    "denied" -> R.string.desktop_declined
    "timeout" -> R.string.desktop_timeout
    "unsupported", "protocol" -> R.string.desktop_unsupported
    else -> R.string.desktop_failed
}

/** Main thread owns navigation, lifecycle and admission. Each attempt owns one IO pump. */
internal class DesktopController(val app: NovaScaleApplication, val target: DesktopTarget,
    private val lifecycle: cc.galaxnet.novascale.terminalfeature.TerminalLifecycle = app.terminalLifecycle,
) {
    val secrets = DesktopSecrets(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val accounting = Mutex()
    private var visit: String? = null
    private var port = DESKTOP_PORT
    private var hadPicture = false
    private var interruptedInBackground = false
    @Volatile private var awaitingResumeFrame = false
    private var ticket: TerminalReturnTicket? = null
    private var reusable = false
    private var approval = false
    private var resumed = false
    private var help = false
    private var surface: Surface? = null
    @Volatile private var output: Output? = null
    private var attempt: Job? = null
    private var native: DesktopNative? = null
    private var revision = 0L
    @Volatile private var playing: DesktopVideo? = null
    private var rendered = 0L
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var status by mutableIntStateOf(R.string.desktop_connecting)
        private set
    var display by mutableStateOf<DesktopEvent.State?>(null)
        private set
    var switchingTo by mutableStateOf<Int?>(null)
        private set
    // Native epochs are scoped to one stream. A replacement can also start at 1.
    var presentationId by mutableLongStateOf(0L)
        private set
    var picture by mutableStateOf(false)
        private set
    var stats by mutableStateOf("")
        private set
    var showStats by mutableStateOf(false)
    val resumedAndVisible get() = foreground
    private var foreground by mutableStateOf(false)
    val control get() = picture && display?.controllable == true

    init { app.desktopControllers.add(this) }

    fun routeChanging() {
        if (target.transport == cc.galaxnet.novascale.remote.SshTransport.TAILNET) {
            cancel()
            error = R.string.desktop_route_error
        }
    }

    fun connect(number: Int, password: String, saved: Boolean, remember: Boolean) {
        if (busy || !resumed || number !in 1..65535) return
        approval = !saved && password.isEmpty()
        reusable = saved
        start(number, Login(if (saved) null else password, saved, remember && !saved))
    }

    private fun start(number: Int, login: Login) {
        val myRevision = ++revision
        val preceding = attempt
        preceding?.cancel()
        clearPicture()
        display = null
        switchingTo = null
        native = null
        stats = ""
        interruptedInBackground = false
        awaitingResumeFrame = false
        error = null
        ticket = lifecycle.newTicket()
        status = R.string.desktop_connecting
        busy = true
        attempt = scope.launch {
            try {
                preceding?.join()
                if (visit != null && port != number && !releaseVisit()) throw DesktopFailure(R.string.desktop_storage)
                port = number
                if (visit == null) {
                    val id = app.desktopUsage.reserve(target.identity(port))
                    visit = id
                }
                val version = secrets.generation()
                withContext(Dispatchers.IO) {
                    target.verify(app)
                    val codecs = desktopCodecs()
                    if (codecs.isEmpty()) throw DesktopFailure(R.string.desktop_unsupported)
                    val open = DesktopNative.prepare(target.address, codecs)
                    startRemoteSession(target.route(number), app.tailnetBackend, open).use { session ->
                        withContext(Dispatchers.Main.immediate) {
                            ensureActive()
                            native = session
                        }
                        pump(session, login, version, number)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val transportFailure = e is DesktopFailure &&
                    (e.messageRes == R.string.desktop_timeout || e.messageRes == R.string.desktop_failed)
                if (revision == myRevision && hadPicture && transportFailure) {
                    if (!resumed) interruptedInBackground = true
                    else if (awaitingResumeFrame) {
                        recoverInterrupted()
                        return@launch
                    }
                }
                if (revision == myRevision) error = when (e) {
                    is ProLimitReached -> null
                    is RouteChanged -> R.string.desktop_route_error
                    is DesktopFailure -> e.messageRes
                    else -> if (app.desktopUsage.state.value.storageError) R.string.desktop_storage else R.string.desktop_failed
                }
            } finally {
                login.password = null
                if (revision == myRevision) {
                    clearPicture()
                    native = null
                    display = null
                    switchingTo = null
                    busy = false
                    if (!hadPicture) withContext(NonCancellable) { releaseVisit() }
                }
            }
        }
    }

    fun cancel() {
        revision++
        native = null
        clearPicture()
        display = null
        switchingTo = null
        ticket = null
        awaitingResumeFrame = false
        busy = false
        interruptedInBackground = false
        val old = attempt
        old?.cancel()
        attempt = scope.launch {
            old?.join()
            if (!hadPicture) releaseVisit()
        }
    }

    private suspend fun releaseVisit(): Boolean {
        val id = visit ?: return true
        return try {
            accounting.withLock {
                if (id == visit) {
                    app.desktopUsage.end(id)
                    visit = null
                    hadPicture = false
                }
            }
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = R.string.desktop_storage; false }
    }

    private fun clearPicture() {
        playing = null
        if (picture) {
            picture = false
            val id = visit ?: return
            scope.launch {
                try { accounting.withLock { app.desktopUsage.setActive(id, false) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = R.string.desktop_storage }
            }
        }
    }

    fun close() {
        app.desktopControllers.remove(this)
        revision++
        output = null
        native = null
        surface = null
        val job = scope.coroutineContext.job
        job.cancel()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            job.join()
            runCatching { releaseVisit() }
        }
    }

    fun setResumed(value: Boolean) {
        if (resumed == value) return
        resumed = value
        // Restoring the surface requests a fresh keyframe on the existing connection.
        // Give that frame a chance to arrive before attempting a second login.
        if (value && ticket?.claim() == true && busy && hadPicture) awaitingResumeFrame = true
        updateOutput()
        if (value && interruptedInBackground) recoverInterrupted()
    }

    internal fun checkNetworkChange() {
        if (!resumed || !busy || !hadPicture || ticket?.claim() != true) return
        awaitingResumeFrame = true
        // Invalidate input from the prior frame until a new one is presented.
        output = null
        clearPicture()
        updateOutput()
    }

    private fun recoverInterrupted() {
        if (reusable || approval) start(port, Login(if (approval) "" else null, reusable, false))
        else {
            cancel()
            error = R.string.desktop_return
        }
    }

    fun setHelp(value: Boolean) { help = value; updateOutput() }
    fun textureUpdated(surface: Surface, timeNs: Long) {
        val sink = output ?: return
        if (sink.surface === surface) sink.awaitingFrame?.textureUpdated(timeNs)
    }

    fun setSurface(value: Surface?) { surface = value; updateOutput() }
    fun detachSurface(value: Surface) { if (surface === value) setSurface(null) }
    private fun updateOutput() {
        foreground = resumed && !help
        val next = surface?.takeIf { it.isValid && resumed && !help }
        if (output?.surface === next) return
        output = next?.let(::Output)
        clearPicture()
    }

    private fun present(session: DesktopNative, sink: Output, video: DesktopVideo) {
        if (session !== native || sink !== output || display?.epoch != video.epoch || !target.live(app)) return
        if (playing !== video) {
            if (!session.presented(video.epoch)) return
            switchingTo?.let { requested ->
                if (display?.display != requested && error == null) error = R.string.desktop_switch_failed
                switchingTo = null
            }
            playing = video
            sink.awaitingFrame = null
            awaitingResumeFrame = false
            presentationId++
            picture = true
            hadPicture = true
            val id = visit ?: return
            scope.launch {
                try { accounting.withLock { app.desktopUsage.setActive(id, true) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { this@DesktopController.cancel(); error = R.string.desktop_storage }
            }
        }
        rendered++
    }

    private suspend fun pump(session: DesktopNative, login: Login, version: Long, number: Int) {
        var state: DesktopEvent.State? = null
        var decoder: DesktopVideo? = null
        var sink: Output? = null
        var lastSample = SystemClock.elapsedRealtime()
        // Keep the wait deadline across new epochs triggered by refresh or codec fallback.
        var waitingSince: Long? = null
        var decoderSince = lastSample
        var frames = 0L
        var bytes = 0L
        var confirmed = false
        var haveLogin = false
        var refreshAt = lastSample
        var rejecting: Long? = null
        var lastCheck = lastSample
        suspend fun onMain(block: () -> Unit) = withContext(Dispatchers.Main.immediate) {
            ensureActive()
            if (session !== native) throw CancellationException()
            block()
        }
        suspend fun reset() {
            sink?.awaitingFrame = null
            decoder?.close()
            decoder = null
            onMain { clearPicture(); status = R.string.desktop_video }
        }
        suspend fun reject(epoch: Long, codec: String) {
            reset()
            rejecting = epoch
            // A switch, refresh or permission change can invalidate this
            // decoder before the codec reports its failure. Drain the new
            // state instead of failing a live session for the old decoder.
            session.rejectCodec(epoch, codec)
        }
        try {
            while (currentCoroutineContext().isActive) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastCheck >= 1_000) {
                    if (!target.live(app)) throw RouteChanged()
                    lastCheck = now
                    onMain {
                        if (showStats && now > lastSample) {
                            val elapsed = now - lastSample
                            val latency = session.latencyMs?.let { " · $it ms" }.orEmpty()
                            stats = "${decoder?.codecName?.uppercase().orEmpty()}  ${(rendered - frames) * 1000 / elapsed} fps · ${8 * bytes / elapsed} kb/s$latency"
                        }
                        frames = rendered
                    }
                    bytes = 0
                    lastSample = now
                }
                if (sink !== output) {
                    sink = output
                    waitingSince = null
                    if (state != null) {
                        reset()
                        if (sink != null) session.refresh(state.epoch)
                    }
                }
                when (val event = session.poll(if (decoder == null) 80 else 12)) {
                    DesktopEvent.Challenge -> {
                        check(!haveLogin)
                        if (login.saved) {
                            login.password = try { secrets.read(target, number) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { throw DesktopFailure(R.string.desktop_storage) }
                        }
                        target.verify(app)
                        currentCoroutineContext().ensureActive()
                        if (version != secrets.generation() || !target.live(app)) throw RouteChanged()
                        check(session.login(checkNotNull(login.password)))
                        haveLogin = true
                        if (!login.remember) login.password = null
                    }
                    DesktopEvent.Waiting -> onMain { status = R.string.desktop_wait }
                    DesktopEvent.Ready -> onMain { status = R.string.desktop_video }
                    is DesktopEvent.Failure -> throw DesktopFailure(event.messageRes)
                    is DesktopEvent.State -> {
                        if (event.epoch != state?.epoch) {
                            reset()
                            rejecting = null
                            // Measure retry time from this generation. An old
                            // timer can otherwise discard the new monitor's
                            // first (and on a static desktop only) keyframe.
                            refreshAt = SystemClock.elapsedRealtime()
                        }
                        state = event
                        onMain { display = event }
                    }
                    is DesktopEvent.Video -> {
                        val destination = sink ?: continue
                        val layout = state ?: continue
                        if (event.epoch != layout.epoch || destination !== output || !destination.surface.isValid) continue
                        if (rejecting != event.epoch) {
                            bytes += event.size
                            try {
                                if (decoder == null && event.key) {
                                    val monitor = layout.displays.first { it.index == layout.display }
                                    decoderSince = SystemClock.elapsedRealtime()
                                    decoder = DesktopVideo(destination.surface, event.epoch, event.codec, monitor) {
                                        present(session, destination, it)
                                    }
                                    destination.awaitingFrame = decoder
                                }
                                if (decoder?.queue(event) == false) {
                                    reset()
                                    session.refresh(layout.epoch)
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) {
                                if (destination === output && destination.surface.isValid) reject(event.epoch, event.codec)
                            }
                        }
                    }
                    null -> Unit
                }
                val active = decoder
                if (active != null && sink === output) {
                    try { active.drain() } catch (_: Exception) { reject(active.epoch, active.codecName) }
                    if (playing === active && !confirmed) {
                        target.verify(app)
                        confirmed = true
                        val save = login.password?.takeIf { login.remember && it.isNotEmpty() }
                        login.password = null
                        try {
                            secrets.confirmed(target, number, save, version)
                            if (save != null) onMain { reusable = true }
                        } catch (e: CancellationException) { throw e }
                        catch (e: RouteChanged) { throw e }
                        catch (_: Exception) { onMain { error = R.string.desktop_storage } }
                    }
                }
                if (state != null && sink != null && sink === output && playing == null) {
                    val start = waitingSince ?: now.also { waitingSince = it }
                    val limit = if (awaitingResumeFrame) 5_000 else 14_000
                    if (now - start > limit) throw DesktopFailure(R.string.desktop_timeout)
                    // select() clears playing synchronously. A poll can still
                    // complete on the previous, already-presented decoder.
                    if (active != null && now - maxOf(start, decoderSince) > 6_000) reject(active.epoch, active.codecName)
                    else if (active == null && now - refreshAt >= 2_000 && rejecting == null) {
                        session.refresh(state.epoch)
                        refreshAt = now
                    }
                } else waitingSince = null
            }
        } finally {
            if (sink?.awaitingFrame === decoder) sink?.awaitingFrame = null
            decoder?.close()
        }
    }

    fun select(index: Int) {
        val layout = display ?: return
        if (picture && layout.display != index && layout.displays.any { it.index == index } &&
            target.live(app) && native?.selectDisplay(layout.epoch, index) == true) {
            dismissSwitchFailure()
            switchingTo = index
            clearPicture()
        }
    }

    fun dismissSwitchFailure() {
        if (error == R.string.desktop_switch_failed) error = null
    }

    private inline fun input(epoch: Long, action: (DesktopNative) -> Boolean): Boolean {
        val session = native ?: return false
        return output != null && control && epoch == display?.epoch && target.live(app) && action(session)
    }
    fun pointer(epoch: Long, x: Float, y: Float, action: String, button: Int = 1, dx: Int = 0, dy: Int = 0) =
        input(epoch) { it.pointer(epoch, x, y, action, button, dx, dy) }
    fun key(epoch: Long, value: String, modifiers: Int = 0) = input(epoch) { it.key(epoch, value, modifiers) }
    fun text(epoch: Long, value: String) = input(epoch) { it.text(epoch, value) }
}
