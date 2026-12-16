/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLifecycleTest {
    private var now = 0L
    private var requests = 0
    private var stops = 0
    private var allowStart = true
    private val startChecks = mutableListOf<() -> Unit>()
    private val lifecycle = TerminalLifecycle(
        elapsedMillis = { now },
        requestStart = { requests++; allowStart },
        requestStop = { stops++ },
        scheduleStartCheck = { startChecks.add(it) },
    )
    private val window = Any()
    private val notifications = mutableListOf<Int>()
    private val service = TerminalForeground { count -> notifications.add(count) }

    private fun background(duration: Long) {
        lifecycle.stopped(window, changingConfiguration = false)
        now += duration
        lifecycle.started(window)
    }

    @Test
    fun onlyEstablishedTransportsClaimOnceOnLongReturn() {
        lifecycle.started(window)
        val first = lifecycle.newTicket()
        val detached = lifecycle.newTicket()
        assertFalse(first.claim())
        background(30_000)
        assertFalse(first.claim())
        lifecycle.stopped(window, changingConfiguration = false)
        now += 30_001
        assertFalse(first.claim())
        val openedDuringAbsence = lifecycle.newTicket()
        lifecycle.started(window)
        assertTrue(first.claim())
        assertFalse(first.claim())
        assertFalse(openedDuringAbsence.claim())
        assertFalse(lifecycle.newTicket().claim())
        lifecycle.started(window)
        assertTrue(detached.claim())
        assertFalse(detached.claim())
        background(31_000)
        assertTrue(first.claim())
        background(1)
        assertFalse(first.claim())
        assertTrue(detached.claim())
        assertFalse(detached.claim())
    }

    @Test
    fun documentWindowAndRotationKeepAppVisible() {
        val document = Any()
        lifecycle.started(window)
        val ticket = lifecycle.newTicket()
        lifecycle.started(document)
        lifecycle.stopped(window, changingConfiguration = false)
        lifecycle.stopped(window, changingConfiguration = false)
        now += 60_000
        lifecycle.started(window)
        assertFalse(ticket.claim())
        lifecycle.stopped(document, changingConfiguration = false)
        lifecycle.stopped(window, changingConfiguration = true)
        now += 60_000
        lifecycle.started(window)
        assertFalse(ticket.claim())
        background(31_000)
        assertTrue(ticket.claim())
    }

    @Test
    fun aRunningServiceDoesNotProveThatTheSocketIsHealthy() {
        lifecycle.started(window)
        lifecycle.setSessionCount(1)
        val ticket = lifecycle.newTicket()
        lifecycle.stopped(window, changingConfiguration = false)
        assertTrue(lifecycle.serviceStarted(service))
        now += 31_000
        lifecycle.started(window)
        assertTrue(ticket.claim())
        val tui = lifecycle.newTicket()
        background(31_000)
        assertTrue(ticket.claim())
        assertTrue(tui.claim())
        assertFalse(tui.claim())
        lifecycle.stopped(window, changingConfiguration = false)
        lifecycle.serviceDestroyed(service)
        now += 31_000
        assertEquals(1, requests)
        lifecycle.started(window)
        assertEquals(2, requests)
        assertTrue(ticket.claim())
    }

    @Test
    fun handoverTriggersOneCheckWithoutWaitingForALongAbsence() {
        lifecycle.started(window)
        val ticket = lifecycle.newTicket()
        lifecycle.networkChanged()
        assertTrue(ticket.claim())
        assertFalse(ticket.claim())
        lifecycle.stopped(window, false)
        lifecycle.networkChanged()
        lifecycle.networkChanged()
        assertFalse(ticket.claim())
        val fresh = lifecycle.newTicket()
        now += 900
        lifecycle.started(window)
        assertTrue(ticket.claim())
        assertFalse(ticket.claim())
        assertFalse(fresh.claim())
    }

    @Test
    fun expiredStartIsRetryableAndCannotCancelTheNextService() {
        lifecycle.started(window)
        lifecycle.setSessionCount(2, 1)
        assertEquals(TerminalServiceStatus(ServicePhase.Starting, 2, 1), lifecycle.status.value)
        startChecks.single().invoke()
        assertEquals(ServicePhase.Unavailable, lifecycle.status.value.phase)
        assertFalse(lifecycle.serviceStarted(service))
        lifecycle.stopped(window, false)
        lifecycle.retry()
        assertEquals(1, requests)
        lifecycle.started(window)
        assertTrue(lifecycle.serviceStarted(service))
        startChecks.forEach { it.invoke() }
        assertEquals(TerminalServiceStatus(ServicePhase.Active, 2, 1), lifecycle.status.value)
        assertEquals(1, stops)
        lifecycle.setSessionCount(1, 2)
        assertEquals(TerminalServiceStatus(ServicePhase.Active, 1, 2), lifecycle.status.value)
        lifecycle.serviceDestroyed(service)
        assertEquals(ServicePhase.Unavailable, lifecycle.status.value.phase)
        lifecycle.retry()
        assertFalse(lifecycle.serviceStarted(TerminalForeground { false }))
        assertEquals(ServicePhase.Unavailable, lifecycle.status.value.phase)
        lifecycle.retry()
        assertTrue(lifecycle.serviceStarted(service))
        lifecycle.setSessionCount(0)
        assertEquals(TerminalServiceStatus(), lifecycle.status.value)
    }

    @Test
    fun deniedRequestAndFailedPromotionRetryFromVisibleWindowOnly() {
        allowStart = false
        lifecycle.setSessionCount(1)
        assertEquals(0, requests)
        lifecycle.started(window)
        assertEquals(1, requests)
        val ticket = lifecycle.newTicket()
        lifecycle.stopped(window, changingConfiguration = false)
        lifecycle.setSessionCount(2)
        assertEquals(1, requests)
        now += 31_000
        allowStart = true
        lifecycle.started(window)
        assertTrue(ticket.claim())
        assertEquals(2, requests)
        assertFalse(lifecycle.serviceStarted(TerminalForeground { false }))
        background(31_000)
        assertTrue(ticket.claim())
        assertEquals(3, requests)
        assertTrue(lifecycle.serviceStarted(service))
        assertEquals(listOf(2), notifications)
    }

    @Test
    fun oneServiceTracksMixedSessionCountsWithoutBackgroundStarts() {
        lifecycle.started(window)
        lifecycle.setSessionCount(1)
        lifecycle.setSessionCount(2)
        assertEquals(1, requests)
        assertTrue(lifecycle.serviceStarted(service))
        lifecycle.stopped(window, changingConfiguration = false)
        lifecycle.setSessionCount(2)
        lifecycle.setSessionCount(1)
        assertEquals(listOf(2, 1), notifications)
        assertEquals(1, requests)
        lifecycle.setSessionCount(0)
        lifecycle.setSessionCount(0)
        assertEquals(1, stops)
        lifecycle.setSessionCount(1)
        assertEquals(1, requests)
        assertFalse(lifecycle.serviceStarted(service))
        lifecycle.started(window)
        assertEquals(2, requests)
        lifecycle.setSessionCount(0)
        assertFalse(lifecycle.serviceStarted(service))
        assertEquals(listOf(2, 1), notifications)
    }
}
