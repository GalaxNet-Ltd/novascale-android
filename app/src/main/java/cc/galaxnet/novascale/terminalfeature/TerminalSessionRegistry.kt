/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature

import android.content.Context
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.ui.UiText
import cc.galaxnet.novascale.ui.asUiText
import cc.galaxnet.novascale.ui.uiText
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal data class TerminalSessionSummary(
    val key: String,
    val hostId: String,
    val peer: TailnetPeer,
    val hostDisplayName: String,
    val startedAtEpochMillis: Long,
    val tabCount: Int,
    val attachedViewCount: Int,
) {
    val detached: Boolean
        get() = attachedViewCount == 0
}

internal data class TerminalSessionTab(
    val id: Int,
    val title: UiText,
    val runtime: TerminalRuntime,
    val config: RemoteConnectionConfig,
    val hasCustomTitle: Boolean = false,
)

/** Only usable in this process. Neither a tab number nor the displayed title identifies a shell. */
internal class ShellShareTarget(
    val group: TerminalSessionGroup,
    val tabId: Int,
    val title: UiText,
    val endpoint: String,
    val input: ShellInputTarget,
    private val runtime: TerminalRuntime,
) {
    internal val uploads get() = runtime.uploads
    internal fun current(): Boolean =
        !group.isClosed.value && group.tabs.value.any { it.id == tabId && it.runtime === runtime } &&
            runtime.state.value.eligibleInput == input && runtime.shareEndpoint(input) == endpoint

    internal fun selected(): Boolean = group.selectedTabId.value == tabId && current()
}

private val TerminalConnectionState.eligibleInput: ShellInputTarget?
    get() = inputTarget?.takeIf { connected && !busy && shellChoices == null && hostKeyPrompt == null }

/**
 * Application-owned terminal runtimes. Compose screens attach and detach views;
 * a confirmed shell exit, explicit close, logout/tailnet replacement, or process
 * death ends a runtime. Transport/authentication failures remain retryable.
 */
internal class TerminalSessionRegistry private constructor(
    private val runtimeFactory: () -> TerminalRuntime,
    private val tabTitleFactory: (Int) -> UiText,
) : AutoCloseable {
    constructor(
        context: Context,
        tailnet: TailnetBackend,
        applicationScope: CoroutineScope,
    ) : this(
        runtimeFactory = {
            TerminalConnectionController(
                context = context.applicationContext,
                tailnet = tailnet,
                scope = applicationScope,
            )
        },
        tabTitleFactory = { id -> uiText(R.string.terminal_default_tab, id) },
    )

    internal constructor(
        runtimeFactory: () -> TerminalRuntime,
        @Suppress("UNUSED_PARAMETER") testing: Unit = Unit,
    ) : this(
        runtimeFactory,
        { defaultTerminalTabTitle(it).asUiText() },
    )

    private val groups = linkedMapOf<String, TerminalSessionGroup>()
    internal fun findTab(runtime: TerminalRuntime): Pair<TerminalSessionGroup, Int>? {
        for (group in groups.values) {
            group.tabs.value.firstOrNull { it.runtime === runtime }?.let { return group to it.id }
        }
        return null
    }
    private val mutableSessions = MutableStateFlow<List<TerminalSessionSummary>>(emptyList())
    val sessions: StateFlow<List<TerminalSessionSummary>> = mutableSessions.asStateFlow()

    private val runtimes = MutableStateFlow<List<TerminalRuntime>>(emptyList())
    val connectedCount = runtimes.connectedCount { runtime -> runtime.state.map { it.connected } }

    /** Observe eligibility only while the picker is open. Output frames never refresh the list. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val shareTargets: Flow<List<ShellShareTarget>> = runtimes.flatMapLatest { live ->
        if (live.isEmpty()) flowOf(emptyList())
        else combine(live.map(::shareTarget)) { it.filterNotNull() }
    }

    private fun shareTarget(runtime: TerminalRuntime): Flow<ShellShareTarget?> {
        val (group, id) = findTab(runtime) ?: return flowOf(null)
        val title = group.tabs.map { tabs -> tabs.firstOrNull { it.runtime === runtime }?.title }.distinctUntilChanged()
        val input = runtime.state.map { it.eligibleInput }.distinctUntilChanged()
        val available = runtime.uploads?.state?.map { it.idle } ?: flowOf(true)
        return combine(input, title, available) { target, label, ready ->
            if (target == null || label == null || !ready) null else runtime.shareEndpoint(target)?.let { endpoint ->
                ShellShareTarget(group, id, label, endpoint, target, runtime)
            }
        }
    }

    fun activate(target: ShellShareTarget): Boolean {
        if (groups[target.group.key] !== target.group || !target.current() ||
            target.uploads?.availableForShare() == false) return false
        target.group.selectTab(target.tabId)
        return true
    }

    fun getOrCreate(
        key: String,
        hostId: String,
        peer: TailnetPeer,
        config: RemoteConnectionConfig,
    ): TerminalSessionGroup {
        require(key.isNotBlank())
        require(hostId.isNotBlank())
        groups[key]?.let { group ->
            group.updateConnectionConfig(config)
            return group
        }
        return TerminalSessionGroup(
            key = key,
            hostId = hostId,
            peer = peer,
            initialConfig = config,
            runtimeFactory = runtimeFactory,
            tabTitleFactory = tabTitleFactory,
            onChanged = ::publish,
            onCloseRequested = ::closeGroup,
        ).also {
            groups[key] = it
            publish()
        }
    }

    fun newSessionKey(hostId: String): String {
        require(hostId.isNotBlank())
        return "$hostId:${UUID.randomUUID()}"
    }

    fun closeGroup(key: String) {
        val group = groups.remove(key) ?: return
        group.closeRuntimes()
        publish()
    }

    /** The controller decides whether its exact tab is presented and eligible. */
    internal fun checkNetworkChange() {
        runtimes.value.forEach { it.checkNetworkChange() }
    }

    fun closeAll() {
        val snapshot = groups.values.toList()
        groups.clear()
        snapshot.forEach(TerminalSessionGroup::closeRuntimes)
        publish()
    }

    /** Logout only closes tabs actually using the node, even in mixed-route groups. */
    fun closeTailnetSessions() {
        groups.values.toList().forEach(TerminalSessionGroup::closeTailnetTabs)
    }

    private fun publish() {
        mutableSessions.value = groups.values.map(TerminalSessionGroup::summary)
        runtimes.value = groups.values.flatMap { group -> group.tabs.value.map { it.runtime } }
    }

    override fun close() = closeAll()
}

internal class TerminalSessionGroup(
    val key: String,
    val hostId: String,
    val peer: TailnetPeer,
    initialConfig: RemoteConnectionConfig,
    private val runtimeFactory: () -> TerminalRuntime,
    private val tabTitleFactory: (Int) -> UiText,
    private val onChanged: () -> Unit,
    private val onCloseRequested: (String) -> Unit,
) {
    private val startedAtEpochMillis = System.currentTimeMillis()
    private val mutableClosed = MutableStateFlow(false)
    val isClosed: StateFlow<Boolean> = mutableClosed.asStateFlow()
    private val closed get() = mutableClosed.value
    private val mutableTabs = MutableStateFlow(
        listOf(
            TerminalSessionTab(
                id = 1,
                title = tabTitleFactory(1),
                runtime = createRuntime(1),
                config = initialConfig,
            ),
        ),
    )
    val tabs: StateFlow<List<TerminalSessionTab>> = mutableTabs.asStateFlow()

    private val mutableSelectedTabId = MutableStateFlow(1)
    val selectedTabId: StateFlow<Int> = mutableSelectedTabId.asStateFlow()

    private val attachedViews = linkedSetOf<String>()
    private var activeViewId: String? = null
    private var nextTabId = 2

    private fun createRuntime(id: Int): TerminalRuntime = runtimeFactory().also { runtime ->
        runtime.onExited = {
            if (!closed && mutableTabs.value.any { it.id == id && it.runtime === runtime }) closeTab(id)
        }
    }

    private fun closeRuntime(runtime: TerminalRuntime) {
        runtime.onExited = null
        runtime.close()
    }

    fun attachView(attachmentId: String = UUID.randomUUID().toString()): AutoCloseable {
        check(!closed) { "Terminal session is closed" }
        attachedViews += attachmentId
        activeViewId = attachmentId
        onChanged()
        return AutoCloseable {
            if (attachedViews.remove(attachmentId)) {
                if (activeViewId == attachmentId) activeViewId = attachedViews.lastOrNull()
                onChanged()
            }
        }
    }

    fun activateView(attachmentId: String) {
        if (attachmentId in attachedViews) activeViewId = attachmentId
    }

    fun resizeFromView(
        tabId: Int,
        attachmentId: String,
        columns: Int,
        rows: Int,
        cellWidth: Int = 8,
        cellHeight: Int = 16,
    ) {
        if (activeViewId != attachmentId) return
        mutableTabs.value.firstOrNull { it.id == tabId }?.runtime?.resizeWithMetrics(columns, rows, cellWidth, cellHeight)
    }

    fun selectTab(tabId: Int) {
        if (mutableTabs.value.any { it.id == tabId }) mutableSelectedTabId.value = tabId
    }

    fun ensureConnected() {
        if (closed) return
        mutableTabs.value.forEach { tab -> tab.runtime.connectIfNeeded(tab.config) }
    }

    /** Saved-profile edits affect future connections, while live SSH sessions stay attached. */
    fun updateConnectionConfig(config: RemoteConnectionConfig) {
        if (closed || mutableTabs.value.all { it.config == config }) return
        mutableTabs.value = mutableTabs.value.map { it.copy(config = config) }
    }

    fun addTab(connectImmediately: Boolean) {
        if (closed || mutableTabs.value.size >= MAX_TABS) return
        val id = nextTabId++
        val tab = TerminalSessionTab(
            id = id,
            title = tabTitleFactory(id),
            runtime = createRuntime(id),
            config = mutableTabs.value.first().config,
        )
        mutableTabs.value = mutableTabs.value + tab
        mutableSelectedTabId.value = tab.id
        if (connectImmediately) tab.runtime.connectIfNeeded(tab.config)
        onChanged()
    }

    fun renameTab(tabId: Int, title: String): Boolean {
        val normalized = title.trim().take(MAX_TAB_TITLE_LENGTH)
        if (normalized.isEmpty()) return false
        var renamed = false
        mutableTabs.value = mutableTabs.value.map { tab ->
            if (tab.id == tabId) {
                renamed = true
                tab.copy(title = normalized.asUiText(), hasCustomTitle = true)
            } else {
                tab
            }
        }
        if (renamed) onChanged()
        return renamed
    }

    fun closeTab(tabId: Int): Boolean {
        if (closed) return false
        val tab = mutableTabs.value.firstOrNull { it.id == tabId } ?: return false
        if (mutableTabs.value.size == 1) {
            onCloseRequested(key)
            return true
        }
        val index = mutableTabs.value.indexOf(tab)
        closeRuntime(tab.runtime)
        mutableTabs.value = mutableTabs.value - tab
        if (mutableSelectedTabId.value == tabId) {
            mutableSelectedTabId.value = mutableTabs.value[index.coerceAtMost(mutableTabs.value.lastIndex)].id
        }
        onChanged()
        return false
    }

    fun closeSession() {
        onCloseRequested(key)
    }

    internal fun closeTailnetTabs() {
        if (closed) return
        val (tailnet, retained) = mutableTabs.value.partition {
            (it.runtime.activeTransport ?: it.config.transport) == SshTransport.TAILNET
        }
        if (tailnet.isEmpty()) return
        if (retained.isEmpty()) {
            onCloseRequested(key)
            return
        }
        tailnet.forEach { closeRuntime(it.runtime) }
        mutableTabs.value = retained
        if (retained.none { it.id == mutableSelectedTabId.value }) mutableSelectedTabId.value = retained.first().id
        onChanged()
    }

    internal fun summary(): TerminalSessionSummary = TerminalSessionSummary(
        key = key,
        hostId = hostId,
        peer = peer,
        hostDisplayName = peer.displayName,
        startedAtEpochMillis = startedAtEpochMillis,
        tabCount = mutableTabs.value.size,
        attachedViewCount = attachedViews.size,
    )

    internal fun closeRuntimes() {
        if (closed) return
        mutableClosed.value = true
        mutableTabs.value.forEach { closeRuntime(it.runtime) }
        attachedViews.clear()
        activeViewId = null
    }

    companion object {
        const val MAX_TABS = 6
        const val MAX_TAB_TITLE_LENGTH = 40
    }
}

internal fun defaultTerminalTabTitle(id: Int): String = "Terminal $id"
