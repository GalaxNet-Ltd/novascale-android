// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.SshCompressionSetting
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.files.SftpViewModel
import cc.galaxnet.novascale.nativecore.NativeSession
import cc.galaxnet.novascale.remote.*
import cc.galaxnet.novascale.terminalfeature.*
import cc.galaxnet.novascale.ui.NovaScaleTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Two independent, local-only transports sharing a disposable managed key. */
internal object SshKeyLiveChecks {
    /** Matches the single-offer loopback server in tests/android_kex.rs. */
    fun exchanges(test: Instrumentation, port: Int, fingerprint: String): String = runBlocking(Dispatchers.IO) {
        require(port in 1..65535 && fingerprint.startsWith("SHA256:"))
        val app = test.targetContext.applicationContext as NovaScaleApplication
        val config = RemoteConnectionConfig(host = "127.0.0.1", port = port.toString(),
            transport = SshTransport.DIRECT, username = "fixture")
        val output = StringBuilder()
        for (name in listOf("curve25519-sha256", "mlkem1024nistp384-sha384", "mlkem768x25519-sha256",
            "mlkem768nistp256-sha256", "sntrup761x25519-sha512", "sntrup761x25519-sha512@openssh.com")) {
            val times = mutableListOf<Long>()
            repeat(4) {
                val before = SystemClock.elapsedRealtime()
                withTimeout(10_000) {
                    startSshSession(app, config, app.tailnetBackend, fingerprint) { NativeSession.prepareSftp(it) }.use { session ->
                        while (true) {
                            ensureActive()
                            val event = session.pollEvent(100) ?: continue
                            if (event.type == "connected") continue
                            check(event.type == "authenticated") { "Failed $name at ${event.type}" }
                            val info = SshSecurity.authenticated(session.id, event.payload)
                            check(info.kex == name && info.hostFingerprint == fingerprint)
                            check(info.exchange == if (name == "curve25519-sha256") SshExchange.CLASSICAL else SshExchange.HYBRID)
                            times += SystemClock.elapsedRealtime() - before
                            break
                        }
                    }
                }
            }
            output.appendLine("$name median dial to authentication = ${times.drop(1).sorted()[1]} ms")
        }
        output.toString()
    }

    fun run(test: Instrumentation, activity: ProxyTestActivity, port: Int, filesPort: Int, fingerprint: String) {
        require(port in 1..65535 && filesPort in 1..65535 && filesPort != port && fingerprint.startsWith("SHA256:"))
        val app = activity.applicationContext as NovaScaleApplication
        val keys = app.sshKeys
        val trust = KnownHostStore(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val registry = TerminalSessionRegistry(app, app.tailnetBackend, scope)
        val files = SftpViewModel(app, app.tailnetBackend)
        val peer = TailnetPeer("local-fixture", "SSH fixture", "127.0.0.1", emptyList(), true, true)
        val key = runBlocking { keys.generate("Disposable login", "ecdsa-sha2-nistp384") }
        val shell = RemoteConnectionConfig(host = "127.0.0.1", port = port.toString(), transport = SshTransport.DIRECT,
            username = key.fingerprint, authenticationKind = AuthenticationKind.PRIVATE_KEY, savedKey = key.ref)
        val sftp = shell.copy(port = filesPort.toString())
        val pinned = mutableListOf<RemoteConnectionConfig>()
        lateinit var runtime: TerminalRuntime
        val previouslyEnabled = runBlocking { app.preferences.sshCompression.first() }
        try {
            if (!previouslyEnabled) runBlocking { app.preferences.setSshCompression(true) }
            for (config in listOf(shell, sftp)) {
                check(trust.fingerprint(config) == null) { "Fixture endpoint already in use" }
                trust.trust(config, fingerprint)
                pinned.add(config)
            }
            test.runOnMainSync {
                val group = registry.getOrCreate("fixture", peer.stableNodeId, peer, shell)
                runtime = group.tabs.value.single().runtime
                group.ensureConnected()
                files.connect(sftp)
            }
            runBlocking {
                withTimeout(20_000) {
                    val connected = runtime.state.first { it.connected }
                    val info = checkNotNull(connected.security)
                    check(info.hostFingerprint == fingerprint && info.exchange == SshExchange.HYBRID)
                    check(info.kex == "mlkem768x25519-sha256")
                    check(info.clientCompression == "zlib@openssh.com" && info.serverCompression == "zlib@openssh.com")
                    test.runOnMainSync { runtime.send(byteArrayOf(33)) }
                    val shellRekey = checkNotNull(runtime.state.first { (it.security?.rekeyCount ?: 0) > 0 }.security)
                    val fileRekey = checkNotNull(files.state.first { it.connected && (it.security?.rekeyCount ?: 0) > 0 }.security)
                    check(shellRekey.sessionId == info.sessionId && fileRekey.sessionId != info.sessionId)
                    check(shellRekey.exchange == SshExchange.HYBRID && fileRekey.exchange == SshExchange.CLASSICAL)
                    check(shellRekey.strictKex == info.strictKex && fileRekey.hostFingerprint == fingerprint)
                    for (rekey in listOf(shellRekey, fileRekey)) {
                        check(rekey.clientCompression == "zlib@openssh.com" && rekey.serverCompression == "zlib@openssh.com")
                    }
                }
            }
            test.runOnMainSync {
                activity.setContent {
                    NovaScaleTheme(darkTheme = true) {
                        // Match the app's edge-to-edge layout. On API 36 the status bar
                        // otherwise covers the menu button in this standalone test activity.
                        Scaffold { padding ->
                            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                                TerminalScreen(registry, "fixture", peer.stableNodeId, peer, TailnetState.Stopped, shell,
                                    TerminalSettings(), TerminalThemeCatalog.default, {}, {}, {}, {})
                            }
                        }
                    }
                }
            }
            test.uiAutomation.withInteractiveWindows {
                fun node(label: String): AccessibilityNodeInfo {
                    fun find(item: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                        if (item == null) return null
                        if (item.isVisibleToUser && (item.text?.toString() == label ||
                            item.contentDescription?.toString() == label)) return item
                        for (i in 0 until item.childCount) find(item.getChild(i))?.let { return it }
                        return null
                    }
                    val deadline = SystemClock.elapsedRealtime() + 8_000
                    while (SystemClock.elapsedRealtime() < deadline) {
                        find(test.uiAutomation.focusedApplicationRoot())?.let { return it }
                        Thread.sleep(100)
                    }
                    error("Missing SSH security control $label")
                }
                fun click(label: Int) {
                    val button = generateSequence(node(activity.getString(label))) { it.parent }.first { it.isClickable }
                    check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    Thread.sleep(400)
                }
                click(R.string.cd_terminal_actions)
                click(R.string.ssh_security_title)
                node(activity.getString(R.string.ssh_security_hybrid))
                node("mlkem768x25519-sha256")
                test.runOnMainSync {
                    activity.setContent {
                        NovaScaleTheme(darkTheme = false) {
                            Box(Modifier.fillMaxSize().safeDrawingPadding()) { SshCompressionSetting(app.preferences) }
                        }
                    }
                }
                click(R.string.ssh_compression)
            }
            runBlocking {
                withTimeout(10_000) {
                    app.preferences.sshCompression.first { !it }
                    val previous = checkNotNull(files.state.value.security)
                    test.runOnMainSync { files.connect(sftp) }
                    val next = checkNotNull(files.state.first {
                        it.connected && it.security?.sessionId != previous.sessionId &&
                            (it.security?.rekeyCount ?: 0) > 0
                    }.security)
                    check(next.clientCompression == "none" && next.serverCompression == "none")
                    check(runtime.state.value.security?.clientCompression == "zlib@openssh.com")
                }
                keys.delete(key.id, keys.usage(key.id))
                check(runtime.state.value.connected && files.state.value.connected)
                test.runOnMainSync { files.connect(sftp) }
                withTimeout(5_000) {
                    files.state.first { !it.busy && !it.connected && it.security == null &&
                        it.status == cc.galaxnet.novascale.ui.uiText(R.string.ssh_saved_key_unavailable) }
                }
            }
        } finally {
            test.runOnMainSync {
                activity.setContent { }
                files.leaveScreen()
                registry.close()
            }
            scope.cancel()
            runBlocking { app.preferences.setSshCompression(previouslyEnabled) }
            for (config in pinned) trust.forget(config)
            if (keys.keys.value.any { it.id == key.id }) runBlocking { keys.delete(key.id, keys.usage(key.id)) }
        }
    }
}
