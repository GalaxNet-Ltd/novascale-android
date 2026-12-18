// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import cc.galaxnet.novascale.core.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserProxyControllerTest {
    private val node = BrowserNode()
    private fun TestScope.controller() =
        BrowserProxyController(node, backgroundScope, StandardTestDispatcher(testScheduler))

    @Test fun startsOnDemandSharesAcrossWindowsAndReleasesTheLastOwner() = runTest {
        val controller = controller()
        controller.setVisible(true)
        runCurrent()
        assertTrue(node.started.isEmpty())
        val first = controller.acquire()
        runCurrent()
        val original = requireNotNull(controller.state.value.session)
        val second = controller.acquire()
        first()
        first()
        runCurrent()
        assertSame(original, controller.state.value.session)
        assertEquals(1, node.started.size)
        second()
        assertNull(controller.state.value.session)
        runCurrent()
        assertEquals(listOf(original.endpoint.id), node.stopped)
    }

    @Test fun quickReturnKeepsSessionAndExpiryCreatesFreshCredentialsOnReturnOnly() = runTest {
        val controller = controller()
        controller.acquire()
        runCurrent()
        assertTrue(node.started.isEmpty())
        controller.setVisible(true)
        runCurrent()
        val original = requireNotNull(controller.state.value.session)
        controller.setVisible(false)
        advanceTimeBy(BrowserProxyController.RETURN_GRACE_MS - 1)
        controller.setVisible(true)
        advanceTimeBy(2)
        assertSame(original, controller.state.value.session)
        controller.setVisible(false)
        advanceTimeBy(BrowserProxyController.RETURN_GRACE_MS)
        runCurrent()
        assertNull(controller.state.value.session)
        assertEquals(listOf(original.endpoint.id), node.stopped)
        controller.setPlayback(original)
        controller.retry()
        runCurrent()
        assertEquals(1, node.started.size)
        controller.setVisible(true)
        runCurrent()
        val next = requireNotNull(controller.state.value.session)
        assertNotEquals(original.realm, next.realm)
        assertTrue(original.password != next.password)
        assertTrue(next.password.length >= 32)
        assertFalse(next.toString().contains(next.password))
    }

    @Test fun audioExtendsOnlyItsOwnSessionAndDoesNotSurviveProfileChange() = runTest {
        val controller = controller()
        controller.setVisible(true)
        controller.acquire()
        runCurrent()
        val original = requireNotNull(controller.state.value.session)
        controller.setPlayback(original)
        controller.setVisible(false)
        advanceTimeBy(120_000)
        assertSame(original, controller.state.value.session)
        controller.beginProfileChange()
        assertNull(controller.state.value.session)
        node.publish("next")
        runCurrent()
        controller.endProfileChange()
        runCurrent()
        assertNull(controller.state.value.session)
        controller.setVisible(true)
        runCurrent()
        assertEquals("next", controller.state.value.session?.profileId)
        controller.setPlayback(original)
        controller.setVisible(false)
        advanceTimeBy(31_000)
        assertNull(controller.state.value.session)
        assertEquals(node.started, node.stopped)
    }

    @Test fun stoppingPlaybackAfterGraceRevokesTheRouteImmediately() = runTest {
        val controller = controller()
        controller.setVisible(true)
        controller.acquire()
        runCurrent()
        controller.setPlayback(requireNotNull(controller.state.value.session))
        controller.setVisible(false)
        advanceTimeBy(31_000)
        controller.setPlayback(null)
        assertNull(controller.state.value.session)
        runCurrent()
        assertEquals(node.started, node.stopped)
    }

    @Test fun cancelledStartupAndFailureRemainClosedUntilValidRetry() = runTest {
        val controller = controller()
        node.block = true
        controller.setVisible(true)
        controller.acquire()
        runCurrent()
        assertEquals(ProxyStatus.STARTING, controller.state.value.status)
        node.publish(null)
        runCurrent()
        assertTrue(node.cancelled)
        assertEquals(ProxyStopReason.TAILNET_REQUIRED, controller.state.value.stopReason)
        node.block = false
        node.fail = true
        node.publish("work")
        runCurrent()
        assertEquals(ProxyStatus.FAILED, controller.state.value.status)
        node.fail = false
        controller.retry()
        runCurrent()
        val original = requireNotNull(controller.state.value.session)
        node.publish(null)
        node.publish("work")
        runCurrent()
        assertNotSame(original, controller.state.value.session)
        assertEquals(listOf(original.endpoint.id), node.stopped)
    }
}

private class BrowserNode : TailnetBackend {
    override var currentProfileId: String? = "work"
    override val currentState: TailnetState get() = currentProfileId?.let {
        TailnetState.Running(TailnetIdentity("device", "example.invalid", emptyList()), 0)
    } ?: TailnetState.Stopped
    private lateinit var listener: (TailnetState) -> Unit
    val started = mutableListOf<String>()
    val stopped = mutableListOf<String>()
    var block = false
    var cancelled = false
    var fail = false

    override fun addStateListener(listener: (TailnetState) -> Unit): AutoCloseable {
        this.listener = listener
        listener(currentState)
        return AutoCloseable {}
    }
    fun publish(profile: String?) {
        currentProfileId = profile
        listener(currentState)
    }
    override suspend fun startWebViewProxy(username: String, password: String, realm: String): LocalProxyEndpoint {
        if (block) try { awaitCancellation() } finally { cancelled = true }
        check(!fail)
        val id = "browser-${started.size}"
        started.add(id)
        return LocalProxyEndpoint(id, "127.0.0.1:8080", false)
    }
    override fun stopWebViewProxy(id: String) { stopped.add(id) }
    override val currentPeers = emptyList<TailnetPeer>()
    override fun addPeerListener(listener: (List<TailnetPeer>) -> Unit) = AutoCloseable {}
    override suspend fun start(configuration: TailnetConfiguration) = error("Unexpected node startup")
    override suspend fun beginInteractiveLogin() = error("Unused")
    override suspend fun peers() = currentPeers
    override suspend fun ping(address: String) = error("Unused")
    override suspend fun dial(destination: TailnetDestination) = error("Unused")
    override fun cancelDial(connectionId: String) {}
    override suspend fun startBrowserProxy(origins: List<TailnetOrigin>) = error("Unexpected unauthenticated proxy")
    override fun stopBrowserProxy(proxyId: String) = error("Unused")
    override suspend fun logout() {}
    override fun close() {}
}
