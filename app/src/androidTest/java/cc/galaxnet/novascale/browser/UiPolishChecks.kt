// Copyright (C) 2026 NovaScale contributors; SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.NovaScaleTopBar
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.nativecore.NativeTerminalTheme
import cc.galaxnet.novascale.nativecore.ShellChoices
import cc.galaxnet.novascale.nativecore.ShellTool
import cc.galaxnet.novascale.remote.*
import cc.galaxnet.novascale.terminalfeature.*
import cc.galaxnet.novascale.ui.NovaScaleTheme
import cc.galaxnet.novascale.ui.configureNovaWindow
import cc.galaxnet.novascale.ui.uiText
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow

/** Actual composables at phone sizes; fixtures contain no owner network data. */
internal object UiPolishChecks {
    @OptIn(ExperimentalMaterial3Api::class)
    fun run(test: Instrumentation, activity: ProxyTestActivity) {
        val dark = mutableStateOf(false)
        val scale = mutableStateOf(1f)
        val page = mutableStateOf(0)
        val selected = mutableStateOf(GROUP_FILTER_ALL)
        val groups = HostGroupsState(groups = listOf(HostGroup("dev", "Development"), HostGroup("home", "Home lab")), loaded = true)
        val sites = listOf(BrowserSite("1", "http://grafana:3000", "Grafana", 1, true), BrowserSite("2", "https://dashboard.example/", "Development dashboard", 2, false))
        test.runOnMainSync {
            activity.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, scale.value)) {
                    NovaScaleTheme(dark.value) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Column(Modifier.safeDrawingPadding()) {
                                if (page.value == 0) BrowserStartPage(BrowserUiState(address = "http://grafana"), sites, true, 2, {}, {}, {}, {}, {})
                                else {
                                    NovaScaleTopBar(if (selected.value == GROUP_FILTER_ALL) "Hosts" else "Development", false, {},
                                        subtitle = if (selected.value == GROUP_FILTER_ALL) "Development tailnet" else null,
                                        compact = selected.value != GROUP_FILTER_ALL)
                                    if (page.value == 1) HostFilterSheetContent(groups, false, selected.value, emptyList(),
                                        { selected.value = it }, {}, {}, {}, {}, { _, _ -> }, {})
                                    else ModalBottomSheet(onDismissRequest = { page.value = 0 }) {
                                        HostFilterSheetContent(groups, false, selected.value, emptyList(),
                                            { selected.value = it }, {}, {}, {}, {}, { _, _ -> }, {})
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun screenshot(name: String) {
            test.waitForIdleSync(); Thread.sleep(500)
            test.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(test.targetContext.cacheDir, "ui-polish-$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            } ?: error("Screenshot unavailable")
        }
        screenshot("browser-light")
        test.runOnMainSync { dark.value = true }; screenshot("browser-dark")
        test.runOnMainSync { scale.value = 2f }; screenshot("browser-large")
        test.runOnMainSync { scale.value = 1f; page.value = 1; dark.value = false }; screenshot("groups-light")
        test.runOnMainSync { selected.value = GROUP_FILTER_PREFIX + "dev"; dark.value = true }; screenshot("groups-dark")
        test.runOnMainSync { page.value = 2 }; screenshot("half-sheet")
        test.runOnMainSync { page.value = 1; scale.value = 2f }; screenshot("groups-large")
        // Capture the terminal and the modal together. A sheet rendered alone
        // misses the underlying connection prompt and system-bar contrast.
        val host = TailnetPeer("demo", "build-server", "build.invalid", emptyList(), true, true)
        val config = RemoteConnectionConfig("build.invalid", username = "demo", transport = SshTransport.DIRECT)
        val runtime = PickerRuntime()
        val registry = TerminalSessionRegistry(runtimeFactory = { runtime }, testing = Unit)
        val theme = TerminalThemeCatalog.default
        try {
            test.runOnMainSync {
                activity.configureNovaWindow()
                dark.value = false
                activity.setContent {
                    NovaScaleTheme(dark.value) {
                        Scaffold(containerColor = theme.chromeColors().background) { padding ->
                            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                                TerminalScreen(registry, "preview", host.stableNodeId, host, TailnetState.Stopped,
                                    config, TerminalSettings(), theme, {}, {}, {}, {})
                            }
                        }
                    }
                }
            }
            // Use the system font setting so the terminal and dialog windows match.
            fun capture(name: String, sessions: Map<ShellTool, List<String>>, night: Boolean = false) {
                test.runOnMainSync {
                    dark.value = night
                    runtime.state.value = TerminalConnectionState(status = uiText(R.string.shell_choose),
                        busy = true, shellChoices = ShellChoices(sessions))
                }
                Thread.sleep(400)
                screenshot("ssh-$name")
            }
            val single = mapOf(ShellTool.HERDR to listOf("default"))
            val pair = single + (ShellTool.TMUX to listOf("default"))
            val both = single + (ShellTool.TMUX to listOf("backend", "mobile", "staging"))
            capture("single", single)
            capture("pair", pair)
            capture("dark", pair, night = true)
            capture("herdr", single + (ShellTool.TMUX to emptyList()))
            capture("tabs", both)
            capture("long", both + (ShellTool.TMUX to List(30) { "build-${it + 1}" }), night = true)
            capture("empty", mapOf(ShellTool.TMUX to emptyList()))
            capture("plain", emptyMap())
        } finally {
            test.runOnMainSync { activity.setContent {}; registry.close() }
        }
    }

    private class PickerRuntime : TerminalRuntime {
        override val state = MutableStateFlow(TerminalConnectionState())
        override var onExited: (() -> Unit)? = null
        override fun connect(config: RemoteConnectionConfig) = Unit
        override fun connectIfNeeded(config: RemoteConnectionConfig) = Unit
        override fun acceptHostKey() = Unit
        override fun rejectHostKey() = Unit
        override fun send(bytes: ByteArray) = Unit
        override fun resize(newColumns: Int, newRows: Int) = Unit
        override fun scroll(rows: Int) = Unit
        override fun applyTheme(theme: NativeTerminalTheme) = Unit
        override fun disconnect() = Unit
        override fun close() = Unit
    }
}
