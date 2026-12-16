/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/** Observe membership separately from connection changes. Frames must never refresh the service. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> Flow<List<T>>.connectedCount(connected: (T) -> Flow<Boolean>): Flow<Int> =
    distinctUntilChanged().flatMapLatest { sessions ->
        if (sessions.isEmpty()) flowOf(0)
        else combine(sessions.map { connected(it).distinctUntilChanged() }) { flags -> flags.count { it } }
    }.distinctUntilChanged()

/** A service affects process priority. It says nothing about the health of a socket. */
internal class TerminalReturnTicket(private val lifecycle: TerminalLifecycle) {
    private var lastAbsence = lifecycle.absence
    private var lastNetwork = lifecycle.networkRevision

    fun claim(): Boolean {
        if (!lifecycle.visible) return false
        val changed = lastNetwork != lifecycle.networkRevision || lastAbsence < lifecycle.lastLongAbsence
        lastAbsence = lifecycle.absence
        lastNetwork = lifecycle.networkRevision
        return changed
    }
}

internal fun interface TerminalForeground {
    fun promote(sessionCount: Int): Boolean
}

internal enum class ServicePhase { Idle, Starting, Active, Unavailable }

internal data class TerminalServiceStatus(
    val phase: ServicePhase = ServicePhase.Idle,
    val ssh: Int = 0,
    val herdr: Int = 0,
)

/** Main thread only. An unfocused window can still be visible in split screen. */
internal class TerminalLifecycle(
    private val elapsedMillis: () -> Long,
    private val requestStart: () -> Boolean,
    private val requestStop: () -> Unit,
    private val scheduleStartCheck: ((() -> Unit) -> Unit)? = null,
) {
    private val windows = mutableSetOf<Any>()
    val visible: Boolean get() = windows.isNotEmpty()
    private var backgroundAt: Long? = null
    var absence = 0L
        private set
    var networkRevision = 0L
        private set
    var lastLongAbsence = 0L
        private set
    private var ssh = 0
    private var herdr = 0
    private val desiredCount get() = ssh + herdr
    private var pending: Any? = null
    private var running: TerminalForeground? = null
    private val mutableStatus = MutableStateFlow(TerminalServiceStatus())
    val status = mutableStatus.asStateFlow()

    fun newTicket() = TerminalReturnTicket(this)

    fun networkChanged() { networkRevision++ }

    fun started(window: Any) {
        if (!windows.add(window) || windows.size != 1) return
        // A short return on another screen must not erase an outstanding check for a hidden tab.
        backgroundAt?.let { if (elapsedMillis() - it > 30_000L) lastLongAbsence = absence }
        backgroundAt = null
        if (running == null) reconcile()
    }

    fun stopped(window: Any, changingConfiguration: Boolean) {
        if (!windows.remove(window) || windows.isNotEmpty() || changingConfiguration) return
        absence++
        backgroundAt = elapsedMillis()
    }

    fun setSessionCount(count: Int, herdrCount: Int = 0) {
        if (ssh == count && herdr == herdrCount) return
        ssh = count
        herdr = herdrCount
        reconcile()
    }

    fun retry() {
        if (visible && status.value.phase == ServicePhase.Unavailable) reconcile()
    }

    private fun publish() {
        val phase = when {
            desiredCount == 0 -> ServicePhase.Idle
            running != null -> ServicePhase.Active
            pending != null -> ServicePhase.Starting
            else -> ServicePhase.Unavailable
        }
        mutableStatus.value = TerminalServiceStatus(phase, ssh, herdr)
    }

    private fun reconcile() {
        val service = running
        if (desiredCount == 0) {
            if (pending != null || service != null) {
                pending = null
                running = null
                requestStop()
            }
        } else if (service != null) {
            if (!service.promote(desiredCount)) {
                running = null
                requestStop()
            }
        } else if (pending == null && visible && requestStart()) {
            // The OS can accept the request without ever delivering onStartCommand.
            // Expire only this request. A newer start may already have succeeded.
            val token = Any()
            pending = token
            scheduleStartCheck?.invoke {
                if (pending === token) {
                    pending = null
                    requestStop()
                    publish()
                }
            }
        }
        publish()
    }

    /** Ignore queued starts after opt-out or after the last session exited. */
    fun serviceStarted(service: TerminalForeground): Boolean {
        if (pending == null && running !== service) return false
        pending = null
        running = service.takeIf { desiredCount > 0 && it.promote(desiredCount) }
        publish()
        return running != null
    }

    fun serviceDestroyed(service: TerminalForeground) {
        if (service !== running) return
        running = null
        publish()
    }
}
