/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale

import android.app.Activity
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import cc.galaxnet.novascale.browser.BrowserAudioController
import cc.galaxnet.novascale.browser.BrowserProxyController
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.files.SftpPreviewCache
import cc.galaxnet.novascale.tailnet.GoTailnetBackend
import cc.galaxnet.novascale.terminalfeature.TerminalBackgroundService
import cc.galaxnet.novascale.terminalfeature.TerminalLifecycle
import cc.galaxnet.novascale.terminalfeature.TerminalSessionRegistry
import cc.galaxnet.novascale.terminalfeature.connectedCount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class NovaScaleApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val tailnetBackend: TailnetBackend by lazy { GoTailnetBackend(this) }
    internal val billing by lazy { cc.galaxnet.novascale.billing.createBilling(this, applicationScope) }
    internal val preferences: AppPreferences by lazy { AppPreferences(this) }
    internal val terminalAlerts by lazy { TerminalAlerts(this, applicationScope) }
    internal val sshKeys by lazy { cc.galaxnet.novascale.remote.SshKeyRepository(this, applicationScope) }
    internal val traditionalHosts: cc.galaxnet.novascale.remote.TraditionalHostRepository by lazy { cc.galaxnet.novascale.remote.TraditionalHostRepository(this, applicationScope, billing.manager) { tailnetProfiles.state.value.active?.id } }
    internal val terminalSessions: TerminalSessionRegistry by lazy {
        TerminalSessionRegistry(this, tailnetBackend, applicationScope)
    }
    internal val terminalLifecycle = TerminalLifecycle(
        elapsedMillis = SystemClock::elapsedRealtime,
        requestStart = { TerminalBackgroundService.start(this) },
        requestStop = { TerminalBackgroundService.stop(this) },
        scheduleStartCheck = { check -> applicationScope.launch {
            kotlinx.coroutines.delay(10_000)
            check()
        } },
    )

    /** Observe handovers once per process. A lost route alone cannot support a new dial. */
    private fun observeNetworkChanges() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var previous: Network? = null
            private var lost = false

            override fun onLost(network: Network) {
                if (network == previous) lost = true
            }

            override fun onAvailable(network: Network) {
                val changed = previous != null && (lost || previous != network)
                previous = network
                lost = false
                if (!changed) return
                terminalLifecycle.networkChanged()
                if (!terminalLifecycle.visible) return
                terminalSessions.checkNetworkChange()
                herdrControllers.values.toList().forEach { it.controller.checkNetworkChange() }
                desktopControllers.toList().forEach { it.checkNetworkChange() }
            }
        }
        // If callbacks are unavailable, ordinary transport errors and return checks still work.
        try {
            getSystemService(ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(callback, Handler(mainLooper))
        } catch (_: RuntimeException) { }
    }

    internal fun closeAllTerminalSessions() {
        terminalLifecycle.setSessionCount(0)
        terminalSessions.closeAll()
        val attachments = herdrControllers.values.toList()
        herdrControllers.clear()
        attachments.forEach { it.controller.stopFromService() }
    }

    internal val tailnetProfiles: cc.galaxnet.novascale.tailnet.TailnetProfileController by lazy {
        cc.galaxnet.novascale.tailnet.TailnetProfileController(
            cc.galaxnet.novascale.tailnet.TailnetProfileRepository(this,
                traditionalHosts::migrateLegacyTailnet, { id ->
                    traditionalHosts.removeTailnetMetadata(id)
                    browserLibrary.removeProfile(id)
                    sftpFavorites.removeProfile(id)
                }, paywall = billing.manager),
            tailnetBackend, applicationScope,
            configuration = { it.configuration(this, androidTailnetHostname()) },
            beforeSwitch = {
                browserProxy.beginProfileChange()
                localProxy.beginProfileChange()
                desktopControllers.toList().forEach { it.routeChanging() }
                terminalSessions.closeTailnetSessions()
                herdrControllers.toMap().filterValues { it.controller.configuredTransport == cc.galaxnet.novascale.remote.SshTransport.TAILNET }.forEach { (id, attachment) ->
                    herdrControllers.remove(id); attachment.controller.close()
                }
            },
            afterSwitch = {
                localProxy.endProfileChange()
                browserProxy.endProfileChange()
            },
        )
    }

    internal val herdrUsage by lazy { cc.galaxnet.novascale.billing.HerdrUsageManager(
        cc.galaxnet.novascale.billing.RoomHerdrUsageStore(this), billing.manager, applicationScope) }
    internal val desktopControllers = mutableSetOf<cc.galaxnet.novascale.desktop.DesktopController>()
    internal val desktopUsage by lazy { cc.galaxnet.novascale.billing.HerdrUsageManager(
        cc.galaxnet.novascale.billing.RoomHerdrUsageStore(this, "desktop-usage.db"), billing.manager,
        applicationScope, feature = cc.galaxnet.novascale.billing.ProFeature.DESKTOP_VISITS) }
    internal val herdrCorePins by lazy { cc.galaxnet.novascale.herdr.HerdrCorePins(this) }
    internal val herdrControllers = androidx.compose.runtime.mutableStateMapOf<String, HerdrAttachment>()
    private var herdrAppearance = cc.galaxnet.novascale.terminalfeature.TerminalThemeCatalog.default.toNativeTheme() to true
    internal fun createHerdrController(identity: String, core: Boolean = false) = cc.galaxnet.novascale.herdr.HerdrController(
        this, tailnetBackend, applicationScope, herdrUsage, identity, core).also {
        val controller = it
        controller.onAlert = { target, reason, title -> terminalAlerts.herdr(controller, target, reason, title) }
        controller.onAlertsInvalidated = { terminalAlerts.invalidate(controller) }
        it.applyTheme(herdrAppearance.first)
        it.setImproveTextContrast(herdrAppearance.second)
    }

    internal val sftpFavorites by lazy { cc.galaxnet.novascale.files.SftpFavorites(this) }
    internal val browserLibrary by lazy { cc.galaxnet.novascale.browser.BrowserLibrary(this) }
    internal val browserProxy by lazy { BrowserProxyController(tailnetBackend, applicationScope) }
    internal val browserAudio by lazy { BrowserAudioController(this, browserProxy, preferences.browserAudio, applicationScope) }

    internal val localProxy by lazy { cc.galaxnet.novascale.browser.LocalProxyController(this, tailnetBackend, preferences, applicationScope) }

    override fun onCreate() {
        super.onCreate()
        observeNetworkChanges()
        sshKeys
        terminalAlerts
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                terminalLifecycle.started(activity)
                if (++started == 1) browserProxy.setVisible(true)
                browserAudio.started(activity)
            }
            override fun onActivityStopped(activity: Activity) {
                terminalLifecycle.stopped(activity, activity.isChangingConfigurations)
                browserAudio.stopped(activity)
                if (--started == 0) browserProxy.setVisible(false)
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        localProxy
        SftpPreviewCache.clear(this)
        applicationScope.launch {
            combine(preferences.terminalSettings, preferences.importedTerminalThemes) { settings, imported ->
                cc.galaxnet.novascale.terminalfeature.TerminalThemeCatalog.resolve(settings.themeId, imported).toNativeTheme() to
                    settings.herdrImproveTextContrast
            }.distinctUntilChanged().collect { appearance ->
                herdrAppearance = appearance
                herdrControllers.values.toList().forEach {
                    it.controller.applyTheme(appearance.first)
                    it.controller.setImproveTextContrast(appearance.second)
                }
            }
        }
        applicationScope.launch {
            preferences.keepTerminalSessionsInBackground.distinctUntilChanged().collectLatest { enabled ->
                if (!enabled) {
                    terminalLifecycle.setSessionCount(0)
                    return@collectLatest
                }
                val herdrCount = snapshotFlow { herdrControllers.values.map { it.controller } }
                    .connectedCount { controller -> controller.state.map { it.connected } }
                combine(terminalSessions.connectedCount, herdrCount) { ssh, herdr -> ssh to herdr }
                    .collect { (ssh, herdr) -> terminalLifecycle.setSessionCount(ssh, herdr) }
            }
        }
    }
}
