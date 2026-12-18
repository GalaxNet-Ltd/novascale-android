// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.sharing

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.CancellationSignal
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cc.galaxnet.novascale.*
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.files.SftpFavorite
import cc.galaxnet.novascale.herdr.HerdrUploadTarget
import cc.galaxnet.novascale.remote.*
import cc.galaxnet.novascale.terminalfeature.ShellShareTarget
import kotlinx.coroutines.*

internal enum class SharePage(val label: Int) {
    Start(R.string.share_title), Terminal(R.string.feature_terminal), Herdr(R.string.share_herdr),
    TuiHosts(R.string.herdr_title), CoreHosts(R.string.herdr_core_title), Files(R.string.share_folder)
}

internal data class ShareHost(val saved: TraditionalHost?, val peer: TailnetPeer?, val profile: String?) {
    val id = saved?.id ?: requireNotNull(peer).stableNodeId
    val name = saved?.name ?: requireNotNull(peer).displayName
    val address = saved?.endpoint ?: requireNotNull(peer).sshHost()

    suspend fun resolve(app: NovaScaleApplication): RemoteConnectionConfig? {
        val config = if (saved != null) {
            app.traditionalHosts.load(saved)?.takeIf {
                it.host == saved.address && it.port == saved.port && it.transport == saved.transport
            }
        } else {
            withContext(Dispatchers.IO) {
                val stored = SshProfileStore(app, profile).load(id) ?: return@withContext null
                stored.copy(host = stored.host.ifBlank { address }, tailnetProfileId = profile)
            }
        } ?: return null
        if (config.validate() != null) return null
        if (config.transport == SshTransport.DIRECT) return config.takeIf { saved != null && profile == null }
        val backend = app.tailnetBackend
        if (profile == null || profile != config.tailnetProfileId || profile != backend.currentProfileId ||
            backend.currentState !is TailnetState.Running || app.tailnetProfiles.state.value.busy ||
            app.tailnetProfiles.state.value.active?.id != profile) return null
        if (peer != null && backend.currentPeers.none { it.stableNodeId == id && it.sshHost() == address }) return null
        return config
    }
}

internal sealed interface ShareDestination {
    class Shell(val target: ShellShareTarget, val config: RemoteConnectionConfig) : ShareDestination
    class Folder(val host: ShareHost, val config: RemoteConnectionConfig, val favorite: SftpFavorite?) : ShareDestination
    class Herdr(
        val key: String, val attachment: HerdrAttachment, val config: RemoteConnectionConfig,
        val retained: HerdrUploadTarget?, val created: Boolean,
    ) : ShareDestination
}

// The live permission check is a blocking call without a CancellationSignal.
// A timeout or Back while it is running must prevent the subsequent metadata query.
internal suspend fun <T> readGrantedShare(checkRead: () -> Boolean, read: () -> T): T? =
    withContext(Dispatchers.IO) {
        if (!checkRead()) return@withContext null
        ensureActive()
        read()
    }

/** Only an Activity's retained model can own an incoming grant. Nothing here enters saved state. */
internal class ShareModel(application: Application) : AndroidViewModel(application) {
    private val app = application as NovaScaleApplication
    private val ticket = Any()
    private var sourceSignal: CancellationSignal? = null
    private var sourceJob: Job? = null
    private var resolving: Job? = null
    private var invalidation: AutoCloseable? = null
    private var closeFolder: (() -> Unit)? = null
    var started = false
        private set
    var finished by mutableStateOf(false)
        private set
    var share by mutableStateOf<IncomingShare?>(null)
        private set
    var error by mutableIntStateOf(0)
        private set
    var page by mutableStateOf(SharePage.Start)
        private set
    var opening by mutableStateOf(false)
        private set
    var destination by mutableStateOf<ShareDestination?>(null)
        private set

    // Acquired and released on Main. A concurrent intent cannot replace a pending source.
    private companion object { var owner: Any? = null }

    fun start(source: ShareSource?) {
        started = true
        if (source == null || owner != null) {
            error = if (owner != null) R.string.share_in_progress else R.string.share_invalid
            return
        }
        owner = ticket
        val uri = source.uri
        val uid = source.mediaCallerUid
        val signal = CancellationSignal()
        sourceSignal = signal
        val deadline = viewModelScope.launch {
            delay(15_000)
            if (sourceSignal === signal) {
                cancelSource()
                releaseTicket()
                error = R.string.share_invalid
            }
        }
        sourceJob = viewModelScope.launch {
            val metadata = try {
                readGrantedShare(checkRead = {
                    uid == null || (Build.VERSION.SDK_INT >= 35 &&
                        app.checkContentUriPermissionFull(uri, -1, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                        PackageManager.PERMISSION_GRANTED)
                }) { app.contentResolver.describeShare(uri, signal) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            deadline.cancel()
            if (finished || sourceSignal !== signal) return@launch
            sourceSignal = null
            sourceJob = null
            if (metadata == null) {
                releaseTicket()
                error = R.string.share_invalid
                return@launch
            }
            share = IncomingShare(uri, metadata.first, metadata.second, ::back, ::finish, ::releaseTicket)
            invalidation = app.tailnetProfiles.addInvalidationListener { finish() }
        }
    }

    fun navigate(next: SharePage) {
        if (opening || destination != null) return
        error = 0
        page = next
    }

    fun selectShell(target: ShellShareTarget) {
        if (destination != null || opening || share?.pending != true) return
        val config = target.group.tabs.value.find { it.id == target.tabId }?.config
        if (config == null || !app.terminalSessions.activate(target)) error = R.string.share_stale
        else destination = ShareDestination.Shell(target, config)
    }

    fun selectHost(
        host: ShareHost, favorite: SftpFavorite? = null,
        retained: HerdrAttachment? = null, target: HerdrUploadTarget? = null,
    ) {
        if (opening || destination != null || share?.pending != true || finished) return
        error = 0
        opening = true
        resolving = viewModelScope.launch {
            try {
                val config = host.resolve(app)
                ensureActive()
                when {
                    config == null -> error = R.string.share_stale
                    page == SharePage.Files -> {
                        if (favorite != null && !favorite.matches(host.id, config)) error = R.string.share_stale
                        else destination = ShareDestination.Folder(host, config, favorite)
                    }
                    else -> openHerdr(host, config, retained, target)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = R.string.share_stale }
            finally { if (isActive) opening = false }
        }
    }

    private fun openHerdr(
        host: ShareHost, config: RemoteConnectionConfig, retained: HerdrAttachment?, target: HerdrUploadTarget?,
    ) {
        val core = retained?.controller?.core ?: (page == SharePage.CoreHosts)
        val key = herdrProviderKey(host.saved?.id ?: tailnetHerdrKey(host.profile, checkNotNull(host.peer)), core)
        val existing = app.herdrControllers[key]
        if (retained != null && (existing !== retained || target == null ||
                !retained.controller.shareCurrent(target, config))) {
            error = R.string.share_stale
            return
        }
        val attachment = existing ?: run {
            val route = if (host.saved != null)
                AppDestination.TraditionalHerdr(host.saved, host.saved.asPeer(config), core)
            else AppDestination.Herdr(checkNotNull(host.peer), key, core)
            val controller = app.createHerdrController(host.saved?.id ?: key, core)
            HerdrAttachment(controller, route, host.name).also { app.herdrControllers[key] = it }
        }
        destination = ShareDestination.Herdr(key, attachment, config, target, existing == null)
    }

    fun setFolderCloser(close: () -> Unit) { closeFolder = close }

    private fun release(closeViewer: Boolean = false) {
        resolving?.cancel()
        resolving = null
        opening = false
        closeFolder?.invoke()
        closeFolder = null
        val current = destination as? ShareDestination.Herdr
        if (current != null && app.herdrControllers[current.key] === current.attachment) {
            val controller = current.attachment.controller
            if (closeViewer || current.created && (share?.pending == true || !controller.state.value.connected)) {
                app.herdrControllers.remove(current.key)
                controller.close()
            }
        }
        destination = null
    }

    fun closeHerdr() {
        release(closeViewer = true)
        if (share?.pending != true) finish()
    }

    fun back() {
        if (share?.pending != true) return finish()
        error = 0
        if (opening || destination != null) return release()
        when (page) {
            SharePage.Start -> finish()
            SharePage.TuiHosts, SharePage.CoreHosts -> navigate(SharePage.Herdr)
            else -> navigate(SharePage.Start)
        }
    }

    fun finish() {
        if (finished) return
        finished = true
        cancelSource()
        release()
    }

    private fun cancelSource() {
        val signal = sourceSignal ?: return
        sourceSignal = null
        sourceJob?.cancel()
        sourceJob = null
        // onCleared can run after viewModelScope is cancelled, and provider cancellation may block.
        CoroutineScope(Dispatchers.IO).launch { signal.cancel() }
    }

    // The interactive viewer can outlive a dismissed receipt. A later share
    // should be allowed even when this viewer is still in the task stack.
    private fun releaseTicket() {
        if (owner === ticket) owner = null
    }

    override fun onCleared() {
        finish()
        invalidation?.close()
        releaseTicket()
    }
}
