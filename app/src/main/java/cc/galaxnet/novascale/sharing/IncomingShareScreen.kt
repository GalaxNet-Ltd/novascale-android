// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.sharing

import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.galaxnet.novascale.*
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.billing.PaywallHost
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.files.*
import cc.galaxnet.novascale.herdr.HerdrScreen
import cc.galaxnet.novascale.herdr.HerdrUploadTarget
import cc.galaxnet.novascale.remote.SshProfileStore
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.tailnet.TailnetUiState
import cc.galaxnet.novascale.tailnet.TailnetViewModel
import cc.galaxnet.novascale.terminalfeature.*
import cc.galaxnet.novascale.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun IncomingShareScreen(app: NovaScaleApplication, model: ShareModel) {
    BackHandler(onBack = model::back)
    val share = model.share
    if (share == null) {
        ShareFrame(stringResource(R.string.share_title), true, model::finish) {
            Box(Modifier.fillMaxSize().padding(NovaSpacing.md), contentAlignment = Alignment.Center) {
                if (model.error == 0) CircularProgressIndicator() else Text(stringResource(model.error))
            }
        }
        return
    }

    val tailnet: TailnetViewModel = viewModel(factory = remember(app) { TailnetViewModel.Factory(app.tailnetBackend) })
    val network by tailnet.uiState.collectAsStateWithLifecycle()
    val settings: TerminalSettingsViewModel = viewModel(
        factory = remember(app) { TerminalSettingsViewModel.Factory(app, app.preferences) })
    val terminal by settings.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(app) {
        app.billing.manager.refresh()
        app.tailnetProfiles.restore()
    }
    when (val route = model.destination) {
        null -> SharePicker(app, model, share, network)
        is ShareDestination.Shell -> {
            val context = LocalContext.current
            val group = route.target.group
            SharedTerminalFrame(terminal.selectedTheme.background) {
                TerminalScreen(
                    terminalSessions = app.terminalSessions, sessionKey = group.key, hostId = group.hostId,
                    peer = group.peer, tailnetState = network.connection, initialConfig = route.config,
                    terminalSettings = terminal.settings, terminalTheme = terminal.selectedTheme,
                    onTerminalFontSize = settings::setFontSize, onKeyOrder = settings::setKeyOrder,
                    onExit = share::cancel, onEditSshSettings = null,
                    onOpenNewWindow = {
                        context.startActivity(TerminalWindowIntent.create(context, group.peer, group.key))
                    },
                    incoming = share, shareTarget = route.target,
                )
            }
        }
        is ShareDestination.Herdr -> {
            if (app.herdrControllers[route.key] !== route.attachment) {
                LaunchedEffect(route) { model.finish() }
                return
            }
            SharedTerminalFrame(terminal.selectedTheme.background) {
                HerdrScreen(
                    controller = route.attachment.controller, config = route.config, hostName = route.attachment.hostName,
                    settings = terminal.settings, theme = terminal.selectedTheme, onKeyOrder = settings::setKeyOrder,
                    onDetach = share::cancel, onClose = { if (share.pending) model.back() else model.closeHerdr() },
                    onEditSshSettings = null,
                    incoming = share, browseSessions = route.retained == null, retainedTarget = route.retained,
                )
            }
            PaywallHost(app.billing) { app.herdrUsage }
        }
        is ShareDestination.Folder -> {
            val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            ShareFrame(route.host.name, false, { back?.onBackPressed() ?: model.back() }) {
                SftpScreen(
                    tailnet = app.tailnetBackend, tailnetState = network.connection, initialConfig = route.config,
                    previewSettings = FilePreviewSettings(), onContentFullScreen = {}, onEditSshSettings = null,
                    onSessionCloser = { close -> model.setFolderCloser { close() } }, hostId = route.host.id,
                    incoming = share, favorite = route.favorite,
                )
            }
        }
    }
}

@Composable
private fun SharedTerminalFrame(background: Int, content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxSize()
            .background(Color(adjustTerminalChromeBackground(background)))
            .windowInsetsPadding(WindowInsets.novaContent),
    ) { content() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareFrame(title: String, root: Boolean, onBack: () -> Unit, content: @Composable () -> Unit) {
    Scaffold(
        contentWindowInsets = WindowInsets.novaContent,
        containerColor = NovaTheme.colors.backgroundPrimary,
        topBar = {
            TopAppBar(
                title = { Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(if (root) NovaIcons.Close else NovaIcons.ArrowBack,
                            stringResource(if (root) R.string.action_close else R.string.action_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = NovaTheme.colors.backgroundPrimary),
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) { content() }
    }
}

@Composable
private fun Attachment(share: IncomingShare) {
    NovaGroupedCard {
        NovaActionRow(share.name, Icons.AutoMirrored.Outlined.InsertDriveFile, NovaTheme.colors.menuFile,
            description = share.size?.let { Formatter.formatFileSize(LocalContext.current, it) },
            titleMaxLines = 4, trailing = {})
    }
}

@Composable
internal fun ShareUploadDialog(
    share: IncomingShare, destination: String, enabled: Boolean, onUpload: () -> Unit,
) {
    if (!share.pending) return
    AlertDialog(
        onDismissRequest = share::cancel,
        title = { Text(stringResource(R.string.herdr_core_upload)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                Text(share.name)
                Text(destination, color = NovaTheme.colors.textSecondary)
                if (!enabled) Text(stringResource(R.string.share_waiting), color = NovaTheme.colors.textSecondary)
            }
        },
        confirmButton = {
            NovaSheetButton(stringResource(R.string.share_upload),
                onClick = { if (enabled) onUpload() },
                icon = Icons.Outlined.Upload, style = NovaSheetButtonStyle.Primary, enabled = enabled)
        },
        dismissButton = { NovaSheetButton(stringResource(R.string.action_cancel), share::cancel) },
    )
}

@Composable
private fun shareHosts(app: NovaScaleApplication, network: TailnetUiState): List<ShareHost> {
    val profiles by app.tailnetProfiles.state.collectAsStateWithLifecycle()
    val saved by app.traditionalHosts.hosts.collectAsStateWithLifecycle()
    val profile = profiles.active?.id?.takeIf {
        !profiles.busy && network.connection is TailnetState.Running && it == app.tailnetBackend.currentProfileId
    }
    val peers = network.peers
    val hosts by produceState(emptyList(), profile, peers, saved) {
        value = withContext(Dispatchers.IO) {
            buildList {
                saved.forEach { host ->
                    if (host.transport == SshTransport.DIRECT) add(ShareHost(host, null, null))
                    else if (profile != null && host.tailnetProfileId == profile) add(ShareHost(host, null, profile))
                }
                if (profile != null) {
                    val store = SshProfileStore(app, profile)
                    peers.filter { it.stableNodeId.isNotEmpty() && store.contains(it.stableNodeId) }
                        .forEach { add(ShareHost(null, it, profile)) }
                }
            }
        }
    }
    return hosts
}

private data class RetainedViewer(
    val attachment: HerdrAttachment, val host: ShareHost, val target: HerdrUploadTarget, val label: String,
)

@Composable
private fun liveViewers(app: NovaScaleApplication, hosts: List<ShareHost>): List<RetainedViewer> =
    app.herdrControllers.entries.mapNotNull { (id, attachment) ->
        val controller = attachment.controller
        val host = hosts.firstOrNull { candidate ->
            val hostKey = candidate.saved?.id ?: tailnetHerdrKey(candidate.profile, checkNotNull(candidate.peer))
            id == herdrProviderKey(hostKey, controller.core)
        }
        if (host == null) null else key(attachment) {
            val viewer by remember(attachment, host) {
                combine(controller.state, controller.uploads.state) { state, upload ->
                    val target = controller.uploadTarget()
                    if (target != null && (target.terminal != null || target.paneId.isNotBlank()) &&
                        upload.idle && state.sessionName != null) {
                        val machine = target.terminal?.machineCoreId?.let { key ->
                            state.coreInventory?.machines?.firstOrNull { it.id == key }?.name ?: key
                        }
                        val label = listOfNotNull(safeTerminalTitle(machine), safeTerminalTitle(state.sessionName),
                            safeTerminalTitle(target.terminal?.terminalId)).distinct().joinToString(" · ")
                        RetainedViewer(attachment, host, target, label.ifBlank { host.name })
                    } else null
                }.distinctUntilChanged()
            }.collectAsStateWithLifecycle(initialValue = null)
            viewer
        }
    }

@Composable
private fun SharePicker(app: NovaScaleApplication, model: ShareModel, share: IncomingShare, network: TailnetUiState) {
    val page = model.page
    val hosts = if (page == SharePage.Start || page == SharePage.Terminal) emptyList() else shareHosts(app, network)
    val shells = if (page == SharePage.Terminal)
        app.terminalSessions.shareTargets.collectAsStateWithLifecycle(initialValue = emptyList()).value else emptyList()
    val live = if (page == SharePage.Herdr) liveViewers(app, hosts) else emptyList()
    val favorites = if (page == SharePage.Files) rememberSftpFavorites().mapNotNull { folder ->
        hosts.find { it.id == folder.hostId && (it.saved != null) == folder.traditional && it.profile == folder.profileId }
            ?.let { it to folder }
    } else emptyList()
    val busy = model.opening
    ShareFrame(stringResource(page.label), page == SharePage.Start, model::back) {
        Column {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (model.error != 0) Text(stringResource(model.error),
                Modifier.padding(horizontal = NovaSpacing.md), color = MaterialTheme.colorScheme.error)
            key(page) {
                LazyColumn(
                    contentPadding = PaddingValues(NovaSpacing.screenMargin),
                    verticalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
                ) {
                    item { Attachment(share) }
                    if (page == SharePage.Start) {
                        item { NovaSectionLabel(stringResource(R.string.share_destination)) }
                        item {
                            NovaGroupedCard { Column {
                                Choice(SharePage.Terminal, R.string.share_shell_detail, NovaIcons.Terminal, model)
                                NovaMenuDivider()
                                Choice(SharePage.Herdr, R.string.share_herdr_detail, Icons.Outlined.Widgets, model)
                                NovaMenuDivider()
                                Choice(SharePage.Files, R.string.share_folder_detail, NovaIcons.Files, model)
                            } }
                        }
                    }
                    if (page == SharePage.Terminal) {
                        if (shells.isEmpty()) item { Hint(R.string.share_no_shells) }
                        items(shells, key = { it.group.key + "/" + it.tabId }) { shell ->
                            val ambiguous = shells.any { it !== shell && it.endpoint == shell.endpoint && it.title == shell.title }
                            val started = if (ambiguous) java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM)
                                .format(java.util.Date(shell.group.summary().startedAtEpochMillis)) else null
                            NovaGroupedCard {
                                NovaActionRow(shell.title.asString(), NovaIcons.Terminal, NovaTheme.colors.menuPrimary,
                                    Modifier.clickable { model.selectShell(shell) },
                                    description = listOfNotNull(shell.group.peer.displayName, shell.endpoint, started)
                                        .joinToString(" · "), descriptionMaxLines = 3)
                            }
                        }
                    }
                    if (page == SharePage.Herdr) {
                        if (live.isNotEmpty()) item { NovaSectionLabel(stringResource(R.string.share_sessions)) }
                        items(live) { viewer ->
                            NovaGroupedCard {
                                val kind = stringResource(if (viewer.attachment.controller.core) R.string.herdr_core_title else R.string.herdr_title)
                                NovaActionRow(viewer.label, Icons.Outlined.Widgets, NovaTheme.colors.menuGreen,
                                    Modifier.clickable(enabled = !busy) {
                                        model.selectHost(viewer.host, retained = viewer.attachment, target = viewer.target)
                                    }, description = kind + " · " + viewer.host.name, titleMaxLines = 2, descriptionMaxLines = 2)
                            }
                        }
                        item { NovaSectionLabel(stringResource(R.string.share_discover)) }
                        item {
                            NovaGroupedCard { Column {
                                Choice(SharePage.TuiHosts, R.string.share_tui_detail, Icons.Outlined.Widgets, model)
                                NovaMenuDivider()
                                Choice(SharePage.CoreHosts, R.string.share_core_detail, Icons.Outlined.Hub, model)
                            } }
                        }
                    }
                    if (page == SharePage.Files) {
                        item { NovaSectionLabel(stringResource(R.string.share_favorites)) }
                        if (favorites.isEmpty()) item { Hint(R.string.share_star_hint) }
                        items(favorites, key = { it.second.id }) { (host, folder) ->
                            FavoriteRow(app, host, folder, model)
                        }
                    }
                    if (page == SharePage.Files || page == SharePage.CoreHosts || page == SharePage.TuiHosts) {
                        item { NovaSectionLabel(stringResource(R.string.share_hosts)) }
                        if (hosts.isEmpty()) item { Hint(R.string.share_no_hosts) }
                        items(hosts) { host ->
                            NovaGroupedCard {
                                NovaActionRow(host.name, NovaIcons.Server, NovaTheme.colors.menuPrimary,
                                    Modifier.clickable(enabled = !busy) { model.selectHost(host) },
                                    description = host.address, descriptionMaxLines = 2)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Hint(message: Int) {
    Text(stringResource(message), Modifier.padding(horizontal = NovaSpacing.xs),
        style = MaterialTheme.typography.bodyMedium, color = NovaTheme.colors.textSecondary)
}

@Composable
private fun Choice(page: SharePage, detail: Int, icon: ImageVector, model: ShareModel) {
    val colors = NovaTheme.colors
    NovaActionRow(stringResource(page.label), icon,
        when (page) {
            SharePage.Files -> colors.menuFile
            SharePage.Terminal -> colors.menuPrimary
            else -> colors.menuGreen
        },
        Modifier.clickable(enabled = !model.opening) { model.navigate(page) },
        description = stringResource(detail), descriptionMaxLines = 3)
}

@Composable
private fun FavoriteRow(app: NovaScaleApplication, host: ShareHost, folder: SftpFavorite, model: ShareModel) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    NovaGroupedCard {
        NovaActionRow(folder.path, Icons.Outlined.Star, NovaTheme.colors.menuFile,
            Modifier.clickable(enabled = !model.opening) { model.selectHost(host, folder) },
            description = host.name + " · " + folder.username + "@" + folder.endpoint,
            titleMaxLines = 3, descriptionMaxLines = 3,
            trailing = {
                IconButton(onClick = {
                    scope.launch {
                        try { app.sftpFavorites.remove(folder) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { Toast.makeText(context, R.string.sftp_favorite_failed, Toast.LENGTH_SHORT).show() }
                    }
                }, enabled = !model.opening) {
                    Icon(Icons.Outlined.StarOutline, stringResource(R.string.share_unstar, folder.path))
                }
            })
    }
}
