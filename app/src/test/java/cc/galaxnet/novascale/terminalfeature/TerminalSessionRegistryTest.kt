/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature

import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.AuthenticationKind
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.nativecore.NativeTerminalTheme
import cc.galaxnet.novascale.ui.asUiText
import org.junit.Assert.assertNotEquals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TerminalSessionRegistryTest {
    @Test
    fun sharePickerReusesOnlyTheChosenLiveShellAndOriginalLogin() = runTest {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) }, testing = Unit)
        val original = RemoteConnectionConfig(host = "host", username = "developer")
        val group = registry.getOrCreate("group", "host", testPeer("host", "Host"), original)
        group.addTab(connectImmediately = false)
        group.ensureConnected()
        var targets = emptyList<ShellShareTarget>()
        registry.shareTargets.onEach { targets = it }.launchIn(backgroundScope)
        runCurrent()
        assertTrue(targets.isEmpty())

        val live = runtimes.first()
        live.markConnected(ShellInputTarget(4, 7))
        group.renameTab(1, "Agent")
        group.attachView().close()
        group.updateConnectionConfig(original.copy(host = "edited", username = "other"))
        runCurrent()
        val agent = targets.single()
        assertSame(group, agent.group)
        assertEquals("Agent".asUiText(), agent.title)
        assertEquals("developer@host:22", agent.endpoint)
        assertFalse(agent.selected())
        assertTrue(registry.activate(agent))
        assertTrue(agent.selected())
        assertTrue(runtimes.all { it.connectionRequests == listOf(original) })

        group.selectTab(2)
        assertFalse(agent.selected())
        live.markConnected(ShellInputTarget(4, 8))
        assertFalse(registry.activate(agent))
        runCurrent()
        val replacement = targets.single()
        live.markConnected(ShellInputTarget(5, 8))
        assertFalse(registry.activate(replacement))
        assertEquals(2, group.selectedTabId.value)
        runCurrent()
        val latest = targets.single()
        live.trusted = false
        assertFalse(registry.activate(latest))
        live.trusted = true
        group.closeTab(1)
        assertFalse(registry.activate(latest))
        runCurrent()
        assertTrue(targets.isEmpty())
    }

    @Test
    fun handoverNotifiesEachRegisteredRuntimeOnceWithoutDialingOrRevivingClosedTabs() {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) }, testing = Unit)
        val config = RemoteConnectionConfig(host = "host")
        val peer = testPeer("host", "Host")
        val group = registry.getOrCreate("one", "host", peer, config)
        group.addTab(false)
        registry.getOrCreate("two", "host", peer, config)
        group.closeTab(1)
        registry.checkNetworkChange()
        assertEquals(listOf(0, 1, 1), runtimes.map { it.networkChanges })
        assertTrue(runtimes.all { it.connectionRequests.isEmpty() })
        registry.closeAll()
        registry.checkNetworkChange()
        assertEquals(listOf(0, 1, 1), runtimes.map { it.networkChanges })
    }

    @Test
    fun shellExitRemovesSelectedTabAndSelectsItsNeighbor() {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) }, testing = Unit)
        val group = registry.getOrCreate("exit", "host", testPeer("host", "Host"), RemoteConnectionConfig(host = "host"))
        group.addTab(false)
        group.addTab(false)
        group.selectTab(2)
        runtimes[1].onExited!!.invoke()
        assertEquals(listOf(1, 3), group.tabs.value.map { it.id })
        assertEquals(3, group.selectedTabId.value)
        assertTrue(runtimes[1].closed)
        assertEquals(null, runtimes[1].onExited)
        assertFalse(runtimes[0].closed)
        assertEquals(2, registry.sessions.value.single().tabCount)
    }

    @Test
    fun backgroundAndLastShellExitUpdateDetachedGroupAndService() = runTest {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val counts = mutableListOf<Int>()
        val registry = TerminalSessionRegistry(runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) }, testing = Unit)
        registry.connectedCount.onEach { counts += it }.launchIn(backgroundScope)
        val peer = testPeer("host", "Host")
        val config = RemoteConnectionConfig(host = "host")
        val group = registry.getOrCreate("exit", "host", peer, config)
        group.addTab(false)
        group.ensureConnected()
        runCurrent()
        assertEquals(listOf(0), counts)
        runtimes.forEach { it.markConnected() }
        runCurrent()
        assertEquals(2, counts.last())
        group.attachView().close()
        runtimes[0].onExited!!.invoke()
        runCurrent()
        assertEquals(1, counts.last())
        assertEquals(2, group.selectedTabId.value)
        assertTrue(registry.sessions.value.single().detached)
        val lateExit = runtimes[1].onExited!!
        lateExit()
        assertTrue(group.isClosed.value)
        assertTrue(registry.sessions.value.isEmpty())
        runCurrent()
        assertEquals(0, counts.last())
        assertTrue(runtimes.all { it.closed && it.onExited == null })
        val replacement = registry.getOrCreate("exit", "host", peer, config)
        lateExit()
        assertFalse(replacement.isClosed.value)
        assertEquals(1, registry.sessions.value.single().tabCount)
    }

    @Test
    fun logoutClosesActualTailnetTabsAndPreservesDirectTabsAfterRouteEdits() {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) }, testing = Unit)
        val peer = testPeer("mixed", "Mixed")
        val direct = RemoteConnectionConfig(host = "host", username = "fixture", transport = SshTransport.DIRECT)
        val tailnet = direct.copy(transport = SshTransport.TAILNET)
        val first = registry.getOrCreate("mixed-1", "mixed", peer, direct)
        first.ensureConnected()
        runtimes[0].markConnected()
        first.updateConnectionConfig(tailnet)
        first.addTab(connectImmediately = true)
        runtimes[1].markConnected()
        val second = registry.getOrCreate("mixed-2", "mixed", peer, tailnet)
        second.ensureConnected()
        runtimes[2].markConnected()
        second.updateConnectionConfig(direct)
        second.addTab(connectImmediately = true)
        runtimes[3].markConnected()
        registry.closeTailnetSessions()
        assertFalse(runtimes[0].closed)
        assertTrue(runtimes[1].closed)
        assertTrue(runtimes[2].closed)
        assertFalse(runtimes[3].closed)
        assertEquals(listOf(1, 1), registry.sessions.value.map { it.tabCount })
        assertEquals(1, first.selectedTabId.value)
        assertEquals(2, second.selectedTabId.value)
    }
    @Test
    fun editingPasswordRetriesTheExistingGroupWithTheSavedCredentials() {
        val runtime = FakeTerminalRuntime()
        val registry = TerminalSessionRegistry(runtimeFactory = { runtime }, testing = Unit)
        val peer = testPeer("retry-host", "Retry host")
        val wrong = RemoteConnectionConfig(host = "retry-host", username = "tester",
            authenticationKind = AuthenticationKind.PASSWORD, password = "wrong-fixture-password")
        val group = registry.getOrCreate("same-session", "retry-host", peer, wrong)
        group.ensureConnected()
        runtime.failAuthentication()
        val corrected = wrong.copy(password = "correct-fixture-password")

        val returned = registry.getOrCreate("same-session", "retry-host", peer, corrected)
        assertSame(group, returned)
        assertSame(runtime, returned.tabs.value.single().runtime)
        returned.ensureConnected()
        assertEquals(listOf(wrong, corrected), runtime.connectionRequests)
        assertEquals(corrected, returned.tabs.value.single().config)
        assertFalse(runtime.closed)
        assertEquals(1, registry.sessions.value.size)
    }

    @Test
    fun profileEditsDoNotReconnectHealthyTabsAndNewTabsUseTheEdit() {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) }, testing = Unit)
        val peer = testPeer("live-host", "Live host")
        val original = RemoteConnectionConfig(host = "live-host", username = "before")
        val group = registry.getOrCreate("live-session", "live-host", peer, original)
        group.addTab(connectImmediately = true)
        group.ensureConnected()
        runtimes.forEach { it.markConnected() }
        val updated = original.copy(username = "after", port = "2222")

        registry.getOrCreate("live-session", "live-host", peer, updated).ensureConnected()
        assertTrue(group.tabs.value.all { it.config == updated })
        assertTrue(runtimes.all { it.connectionRequests == listOf(original) && !it.closed })
        group.addTab(connectImmediately = true)
        assertEquals(listOf(updated), runtimes.last().connectionRequests)
        assertEquals(3, group.tabs.value.size)
    }

    @Test
    fun detachingViewPreservesRuntimeAndReusesGroup() {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(
            runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) },
            testing = Unit,
        )
        val config = RemoteConnectionConfig(host = "server.tailnet.ts.net")
        val peer = testPeer("node-1", "Server")
        val group = registry.getOrCreate("session-1", "node-1", peer, config)

        val attachment = group.attachView()
        assertFalse(registry.sessions.value.single().detached)
        attachment.close()

        assertTrue(registry.sessions.value.single().detached)
        assertFalse(runtimes.single().closed)
        assertSame(group, registry.getOrCreate("session-1", "node-1", peer, config))
    }

    @Test
    fun multipleViewsAndTabsShareOneApplicationOwnedGroup() {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(
            runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) },
            testing = Unit,
        )
        val group = registry.getOrCreate(
            key = "session-2",
            hostId = "node-2",
            peer = testPeer("node-2", "Build host"),
            config = RemoteConnectionConfig(host = "100.64.0.8"),
        )
        val firstView = group.attachView("window-1")
        val secondView = group.attachView("window-2")
        group.addTab(connectImmediately = false)

        assertEquals(2, registry.sessions.value.single().attachedViewCount)
        assertEquals(2, registry.sessions.value.single().tabCount)
        group.resizeFromView(tabId = 1, attachmentId = "window-1", columns = 80, rows = 24)
        group.resizeFromView(tabId = 1, attachmentId = "window-2", columns = 120, rows = 40)
        assertEquals(listOf(120 to 40), runtimes.first().resizeEvents)

        group.activateView("window-1")
        group.resizeFromView(tabId = 1, attachmentId = "window-1", columns = 90, rows = 30)
        assertEquals(listOf(120 to 40, 90 to 30), runtimes.first().resizeEvents)

        firstView.close()
        assertFalse(registry.sessions.value.single().detached)
        secondView.close()
        assertTrue(registry.sessions.value.single().detached)
    }

    @Test
    fun explicitCloseOwnsRuntimeShutdown() = runTest {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val counts = mutableListOf<Int>()
        val registry = TerminalSessionRegistry(
            runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) },
            testing = Unit,
        )
        registry.connectedCount.onEach { counts += it }.launchIn(backgroundScope)
        val group = registry.getOrCreate(
            key = "session-3",
            hostId = "node-3",
            peer = testPeer("node-3", "Database"),
            config = RemoteConnectionConfig(host = "database.tailnet.ts.net"),
        )
        runtimes.single().markConnected()
        runCurrent()
        runtimes.single().failAuthentication()
        runCurrent()
        runtimes.single().markConnected()
        runCurrent()
        group.closeSession()
        runCurrent()

        assertTrue(runtimes.single().closed)
        assertTrue(registry.sessions.value.isEmpty())
        assertEquals(listOf(1, 0, 1, 0), counts)
    }

    @Test
    fun oneHostCanOwnSeveralIndependentSessionGroups() {
        val runtimes = mutableListOf<FakeTerminalRuntime>()
        val registry = TerminalSessionRegistry(
            runtimeFactory = { FakeTerminalRuntime().also(runtimes::add) },
            testing = Unit,
        )
        val hostId = "node-4"
        val peer = testPeer(hostId, "Compiler")
        val config = RemoteConnectionConfig(host = "compiler.tailnet.ts.net")
        val firstKey = registry.newSessionKey(hostId)
        val secondKey = registry.newSessionKey(hostId)

        registry.getOrCreate(firstKey, hostId, peer, config)
        registry.getOrCreate(secondKey, hostId, peer, config)

        assertNotEquals(firstKey, secondKey)
        assertEquals(2, registry.sessions.value.size)
        assertEquals(listOf(hostId, hostId), registry.sessions.value.map { it.hostId })
        assertEquals(2, runtimes.size)
    }

    @Test
    fun tabsHaveStableTitlesAndCanBeRenamed() {
        val registry = TerminalSessionRegistry(
            runtimeFactory = { FakeTerminalRuntime() },
            testing = Unit,
        )
        val group = registry.getOrCreate(
            key = "session-tabs",
            hostId = "node-tabs",
            peer = testPeer("node-tabs", "Build host"),
            config = RemoteConnectionConfig(host = "build.tailnet.ts.net"),
        )

        group.addTab(connectImmediately = false)
        assertEquals(
            listOf("Terminal 1".asUiText(), "Terminal 2".asUiText()),
            group.tabs.value.map { it.title },
        )
        assertTrue(group.tabs.value.none { it.hasCustomTitle })

        assertTrue(group.renameTab(group.tabs.value.last().id, " logs "))
        assertEquals(listOf(false, true), group.tabs.value.map { it.hasCustomTitle })
        assertEquals("logs".asUiText(), group.tabs.value.last().title)
        assertFalse(group.renameTab(group.tabs.value.last().id, "   "))
        assertEquals("logs".asUiText(), group.tabs.value.last().title)
    }
}

private fun testPeer(hostId: String, displayName: String) = TailnetPeer(
    stableNodeId = hostId,
    displayName = displayName,
    dnsName = "$hostId.tailnet.ts.net",
    addresses = listOf("100.64.0.8"),
    online = true,
    sshAvailable = true,
    os = "linux",
)

private class FakeTerminalRuntime : TerminalRuntime {
    private val mutableState = MutableStateFlow(TerminalConnectionState())
    override val state: StateFlow<TerminalConnectionState> = mutableState
    override var onExited: (() -> Unit)? = null
    var closed = false
    var networkChanges = 0
    override fun checkNetworkChange() { networkChanges++ }
    val resizeEvents = mutableListOf<Pair<Int, Int>>()
    val connectionRequests = mutableListOf<RemoteConnectionConfig>()
    override val activeTransport: SshTransport?
        get() = if (mutableState.value.busy || mutableState.value.connected) connectionRequests.lastOrNull()?.transport else null

    override fun connect(config: RemoteConnectionConfig) {
        connectionRequests += config
        mutableState.value = TerminalConnectionState(busy = true)
    }
    override fun connectIfNeeded(config: RemoteConnectionConfig) {
        if (!mutableState.value.connected && !mutableState.value.busy) connect(config)
    }
    fun failAuthentication() { mutableState.value = TerminalConnectionState() }
    fun markConnected(input: ShellInputTarget? = null) {
        mutableState.value = TerminalConnectionState(connected = true, inputTarget = input)
    }
    var trusted = true
    override fun shareEndpoint(target: ShellInputTarget): String? = connectionRequests.lastOrNull()
        ?.takeIf { trusted && state.value.inputTarget == target }?.let { "${it.username}@${it.endpoint}" }
    override fun acceptHostKey() = Unit
    override fun rejectHostKey() = Unit
    override fun send(bytes: ByteArray) = Unit
    override fun resize(newColumns: Int, newRows: Int) {
        resizeEvents += newColumns to newRows
    }
    override fun scroll(rows: Int) = Unit
    override fun applyTheme(theme: NativeTerminalTheme) = Unit
    override fun disconnect() = Unit

    override fun close() {
        closed = true
    }
}
