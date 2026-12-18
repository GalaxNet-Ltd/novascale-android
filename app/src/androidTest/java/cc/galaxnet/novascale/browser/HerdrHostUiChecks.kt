/* NovaScale for Android. Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import cc.galaxnet.novascale.HostDetailScreen
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.billing.PaywallHost
import cc.galaxnet.novascale.billing.ProFeature
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.desktop.DesktopScreen
import cc.galaxnet.novascale.desktop.DesktopTarget
import cc.galaxnet.novascale.desktop.rememberDesktopController
import cc.galaxnet.novascale.remote.AuthenticationKind
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.remote.TraditionalHostDetailScreen
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Exercise real host cards and Desktop setup with synthetic hosts. Never dial either host. */
internal object HerdrHostUiChecks {
    fun run(test: Instrumentation, activity: ProxyTestActivity) = test.uiAutomation.withInteractiveWindows {
        fun find(label: String): AccessibilityNodeInfo? {
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || !node.refresh()) return null
                if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
                for (i in 0 until node.childCount) visit(node.getChild(i))?.let { return it }
                return null
            }
            return visit(test.uiAutomation.focusedApplicationRoot())
        }
        fun scroll(forward: Boolean): Boolean {
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            fun visit(node: AccessibilityNodeInfo?): Boolean {
                if (node == null || !node.refresh()) return false
                for (i in 0 until node.childCount) if (visit(node.getChild(i))) return true
                return node.isScrollable && node.performAction(action)
            }
            return visit(test.uiAutomation.focusedApplicationRoot())
        }
        fun click(label: String, towardHeader: Boolean = false) {
            repeat(80) { attempt ->
                var action = find(label)
                while (action != null && !action.isClickable) action = action.parent
                if (action?.isVisibleToUser == true && action.isEnabled &&
                    action.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    test.waitForIdleSync()
                    return
                }
                if (attempt % 10 == 9) scroll(forward = !towardHeader)
                Thread.sleep(100)
            }
            error("Host action could not be activated: $label")
        }
        val app = test.targetContext.applicationContext as NovaScaleApplication
        val before = runBlocking { withTimeout(10_000) { app.desktopUsage.state.first { it.loaded } } }
        val sessions = app.terminalSessions.sessions.value
        val current = mutableStateOf<DesktopTarget?>(null)
        fun install(content: @Composable () -> Unit) {
            test.runOnMainSync {
                activity.configureNovaWindow()
                activity.setContent {
                    NovaScaleTheme(darkTheme = false) {
                        PaywallHost(app.billing)
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            content()
                            current.value?.let { target ->
                                DesktopScreen(rememberDesktopController(target)) { current.value = null }
                            }
                        }
                    }
                }
            }
        }
        fun waitFor(label: String, condition: () -> Boolean) {
            repeat(80) { if (condition()) return else Thread.sleep(75) }
            error("Timed out waiting for $label")
        }
        fun checkDesktop(label: String, host: String, transport: SshTransport, profile: String?): DesktopTarget {
            val hostWindow = checkNotNull(test.uiAutomation.focusedApplicationRoot()).windowId
            click(activity.getString(R.string.desktop_title))
            val route = activity.getString(if (transport == SshTransport.TAILNET) R.string.desktop_tailnet else R.string.desktop_direct)
            waitFor("desktop host and route") {
                find(label)?.windowId?.let { it != hostWindow } == true &&
                    find("$host · $route") != null && find(activity.getString(R.string.desktop_guide)) != null
            }
            waitFor("default RustDesk port") { find("21118") != null }
            waitFor("sheet action") { find(activity.getString(R.string.desktop_connect))?.isVisibleToUser == true }
            check(find(activity.getString(R.string.label_ssh_username)) == null)
            check(find(activity.getString(R.string.desktop_save)) == null)
            click(activity.getString(R.string.ssh_show_password))
            click(activity.getString(R.string.ssh_hide_password))
            click(activity.getString(R.string.desktop_setup_help), towardHeader = true)
            waitFor("host setup guide") {
                if (find(activity.getString(R.string.desktop_setup)) != null) true
                else { scroll(forward = true); false }
            }
            test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            waitFor("dismiss guide") { find(activity.getString(R.string.desktop_close)) != null }
            if (transport == SshTransport.TAILNET) {
                test.runOnMainSync { app.billing.manager.show(ProFeature.DESKTOP_VISITS, 3) }
                val pro = app.billing.manager.state.value.hasPro
                click(activity.getString(if (pro) R.string.action_done else R.string.pro_later))
                waitFor("return from visit limit") { find("21118") != null }
            }
            val target = checkNotNull(current.value)
            check(target.route(21118) == RemoteConnectionConfig(host, transport, profile, port = "21118")) {
                "Desktop must reuse the route without inheriting SSH credentials or the SSH port"
            }
            check(app.terminalSessions.sessions.value == sessions && app.desktopUsage.state.value == before) {
                "Opening Desktop setup started a shell or reserved a desktop visit"
            }
            click(activity.getString(R.string.desktop_close), towardHeader = true)
            waitFor("return to original host") {
                current.value == null && test.uiAutomation.focusedApplicationRoot()?.windowId == hostWindow
            }
            return target
        }
        val title = activity.getString(R.string.herdr_title)
        val core = activity.getString(R.string.herdr_core_title)
        val peer = TailnetPeer("fixture-node", "Fixture peer", "peer.invalid", listOf("100.64.0.5"), true, true,
            nodeKeyDigest = "fixture-digest")
        val profile = "desktop-fixture-" + UUID.randomUUID()
        var tailnetOpened = false
        var coreOpened = false
        install {
            HostDetailScreen(peer, {}, {}, {}, {}, onHerdr = { tailnetOpened = true },
                onHerdrCore = { coreOpened = true },
                onDesktop = { current.value = DesktopTarget.discovered(peer, profile) })
        }
        click(title)
        check(tailnetOpened && !coreOpened) { "Tailnet host did not dispatch its Herdr action" }
        click(core)
        check(coreOpened) { "Tailnet host did not dispatch its Core action" }
        val discovered = checkDesktop(peer.displayName, peer.addresses.first(), SshTransport.TAILNET, profile)
        check(discovered.matches(listOf(peer)) && !discovered.matches(listOf(peer.copy(nodeKeyDigest = "replaced"))))

        val repository = app.traditionalHosts
        val config = RemoteConnectionConfig(host = "herdr-fixture.invalid", port = "2222", username = "fixture",
            authenticationKind = AuthenticationKind.PASSWORD, password = "fixture-only", transport = SshTransport.DIRECT)
        val host = runBlocking { repository.save(null, "Herdr UI fixture ${UUID.randomUUID()}", config) }
        val opened = AtomicReference<RemoteConnectionConfig?>()
        val openedCore = AtomicReference<RemoteConnectionConfig?>()
        try {
            install {
                TraditionalHostDetailScreen(host, repository, {}, {}, {}, {}, onHerdr = { opened.set(it) },
                    onHerdrCore = { openedCore.set(it) },
                    onDesktop = { current.value = DesktopTarget.saved(host, it) })
            }
            waitFor("traditional host details") { find(host.name) != null }
            click(title)
            check(opened.get() == config && openedCore.get() == null) { "Unexpected Herdr action for saved host" }
            click(core)
            check(openedCore.get() == config) { "Core did not receive the saved host and route" }
            val direct = checkDesktop(host.name, config.host, config.transport, config.tailnetProfileId)
            check(direct.hostId == host.id && direct.matches(config) && !direct.matches(config.copy(transport = SshTransport.TAILNET)))
            check(app.desktopUsage.state.value == before)
        } finally {
            runBlocking { repository.delete(host) }
        }
    }
}
