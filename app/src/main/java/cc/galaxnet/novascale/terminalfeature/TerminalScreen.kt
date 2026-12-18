/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature

import cc.galaxnet.novascale.ui.NovaSecondaryButton

import cc.galaxnet.novascale.ui.NovaPrimaryButton
import cc.galaxnet.novascale.ui.NovaDestructiveButton

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager.LayoutParams
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.remote.SshSecurity
import cc.galaxnet.novascale.remote.SshSecurityIndicator
import cc.galaxnet.novascale.remote.SshSecurityMenuItem
import cc.galaxnet.novascale.remote.rememberSshSecuritySheet
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.remote.HostKeyConfirmationDialog
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.review.rememberReviewThreshold
import cc.galaxnet.novascale.sharing.IncomingShare
import cc.galaxnet.novascale.sharing.ShareUploadDialog
import cc.galaxnet.novascale.terminal.NovaTerminalView
import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploadReceipt
import cc.galaxnet.novascale.terminalfeature.upload.terminalClipboardPaste
import cc.galaxnet.novascale.ui.NovaSpacing
import cc.galaxnet.novascale.ui.NovaIcons
import cc.galaxnet.novascale.ui.NovaMenuDivider
import cc.galaxnet.novascale.ui.NovaTheme
import cc.galaxnet.novascale.ui.asString
import cc.galaxnet.novascale.ui.uiText
import java.util.UUID

internal data class TerminalChromeColors(
    val background: Color,
    val terminalBackground: Color,
    val foreground: Color,
    val secondary: Color,
    val border: Color,
    val accent: Color,
    val connected: Color,
    val destructive: Color,
    val warning: Color = foreground,
)

internal fun TerminalThemePalette.chromeColors(): TerminalChromeColors {
    val foreground = Color(foreground)
    return TerminalChromeColors(
        background = Color(adjustTerminalChromeBackground(background)),
        terminalBackground = Color(background),
        foreground = foreground,
        secondary = foreground.copy(alpha = 0.60f),
        border = foreground.copy(alpha = 0.15f),
        accent = Color(ansi[4]),
        connected = Color(ansi[2]),
        destructive = Color(ansi[1]),
        warning = Color(ansi[3]),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TerminalScreen(
    terminalSessions: TerminalSessionRegistry,
    sessionKey: String,
    hostId: String,
    peer: TailnetPeer,
    tailnetState: TailnetState,
    initialConfig: RemoteConnectionConfig,
    terminalSettings: TerminalSettings,
    terminalTheme: TerminalThemePalette,
    onTerminalFontSize: (Float) -> Unit,
    onExit: () -> Unit,
    onOpenNewWindow: () -> Unit,
    onEditSshSettings: (() -> Unit)?,
    onKeyOrder: (List<String>) -> Unit = {},
    linkOptions: TerminalLinkOptions = TerminalLinkOptions(),
    incoming: IncomingShare? = null,
    shareTarget: ShellShareTarget? = null,
    onCompletedWork: (() -> Unit)? = null,
) {
    val chrome = remember(terminalTheme) { terminalTheme.chromeColors() }
    val group = remember(terminalSessions, sessionKey, initialConfig, shareTarget) {
        shareTarget?.group ?: terminalSessions.getOrCreate(
            key = sessionKey,
            hostId = hostId,
            peer = peer,
            config = initialConfig,
        )
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val closed by group.isClosed.collectAsStateWithLifecycle()
    if (closed) {
        LaunchedEffect(group) {
            keyboardController?.hide()
            onExit()
        }
        return
    }
    val hostDisplayName = peer.displayName
    val tabs by group.tabs.collectAsStateWithLifecycle()
    val selectedTabId by group.selectedTabId.collectAsStateWithLifecycle()
    val tab = tabs.firstOrNull { it.id == selectedTabId } ?: tabs.first()
    val controller = tab.runtime
    val state by key(controller) { controller.state.collectAsStateWithLifecycle() }
    val viewAttachmentId = remember(group) { UUID.randomUUID().toString() }
    val routeReady = (controller.activeTransport ?: tab.config.transport) == SshTransport.DIRECT ||
        tailnetState is TailnetState.Running
    if (routeReady) {
        LifecycleResumeEffect(controller, viewAttachmentId, tab.config) {
            controller.setPresented(viewAttachmentId, true, tab.config)
            onPauseOrDispose { controller.setPresented(viewAttachmentId, false, tab.config) }
        }
    }
    var terminalView by remember(selectedTabId) { mutableStateOf<NovaTerminalView?>(null) }
    val uploads = controller.uploads
    val upload = key(controller) { uploads?.state?.collectAsStateWithLifecycle()?.value }
    val usedLongEnough = rememberReviewThreshold(
        controller, state.inputTarget,
        active = onCompletedWork != null && routeReady && state.connected && !state.busy &&
            state.snapshot != null && upload?.busy != true,
        minimumMs = 10_000L,
    )
    val pasteOrigin = remember(controller) { Any() }
    val displayed = state.inputTarget?.let { ShellUploadTarget(it, pasteOrigin) }
    fun stillSelected() = (uploads == null || displayed != null) && group.selectedTabId.value == tab.id &&
        group.tabs.value.any { it.id == tab.id && it.runtime === controller } &&
        controller.state.value.inputTarget == displayed?.input
    val linkHandler = key(controller, displayed?.input) {
        terminalLinks(terminalView, linkOptions) {
            displayed?.input?.takeIf { stillSelected() }?.let(controller::linkHost)
        }
    }
    LaunchedEffect(controller) {
        controller.clipboardWrites.collect { text ->
            // Hidden/background sessions must not overwrite the device clipboard.
            terminalView?.takeIf { it.hasWindowFocus() && it.isShown && it.isFocused }?.copyRemoteText(text)
        }
    }
    var lastAutoInputTarget by remember(group) {
        mutableStateOf<Pair<Int, NovaTerminalView>?>(null)
    }
    var terminalInputCollapsed by remember(selectedTabId) { mutableStateOf(false) }
    var controlActive by remember(selectedTabId, state.inputTarget) { mutableStateOf(false) }
    var altActive by remember(selectedTabId, state.inputTarget) { mutableStateOf(false) }
    var shiftActive by remember(selectedTabId, state.inputTarget) { mutableStateOf(false) }
    LaunchedEffect(state.connected) {
        if (!state.connected) {
            controlActive = false
            altActive = false
            shiftActive = false
            terminalView?.setOneShotModifiers(false, false, false)
        }
    }
    val find = remember(controller, state.inputTarget) { TerminalFind() }
    val imeVisible = WindowInsets.isImeVisible
    val openFind: (() -> Unit)? = if (state.connected && state.inputTarget != null && upload?.busy != true) {
        {
            controlActive = false
            altActive = false
            shiftActive = false
            find.open(terminalView, imeVisible)
        }
    } else null
    var closeSessionRequested by remember { mutableStateOf(false) }
    var tabActions by remember { mutableStateOf<TerminalSessionTab?>(null) }
    var tabPendingClose by remember { mutableStateOf<TerminalSessionTab?>(null) }
    var tabPendingRename by remember { mutableStateOf<TerminalSessionTab?>(null) }
    var renameValue by remember { mutableStateOf("") }
    val addTerminalTab: () -> Unit = {
        group.addTab(connectImmediately = (initialConfig.transport == SshTransport.DIRECT || tailnetState is TailnetState.Running))
    }
    val resignTerminalInput: () -> Unit = {
        controlActive = false
        altActive = false
        shiftActive = false
        terminalView?.setOneShotModifiers(false, false, false)
        terminalView?.releaseTerminalInput()
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    fun completedWork(): Boolean {
        val live = controller.state.value
        return usedLongEnough() && live.connected && !live.busy && live.inputTarget == state.inputTarget &&
            uploads?.state?.value?.busy != true
    }
    fun leaveTerminal(completed: Boolean) {
        resignTerminalInput()
        onExit()
        if (completed) onCompletedWork?.invoke()
    }
    val detachTerminal: () -> Unit = { leaveTerminal(completedWork()) }

    TerminalSystemBars(chrome)

    BackHandler {
        if (uploads?.state?.value?.busy == true && uploads.visibleTo(incoming)) uploads.cancel() else detachTerminal()
    }

    if (incoming != null && shareTarget != null) {
        DisposableEffect(incoming, shareTarget) {
            onDispose { shareTarget.uploads?.cancelOwned(incoming) }
        }
        if (incoming.pending) {
            fun ready() = displayed?.input == shareTarget.input && terminalView != null &&
                uploads != null && uploads === shareTarget.uploads && uploads.availableForShare() &&
                routeReady && stillSelected() && shareTarget.selected()
            ShareUploadDialog(
                share = incoming,
                destination = "${shareTarget.title.asString()} · ${shareTarget.endpoint}",
                enabled = ready(),
            ) {
                shareTarget.uploads?.shared(
                    displayed.takeIf { ready() }, incoming,
                    stillSelected = shareTarget::selected,
                )
            }
        }
    }

    if (incoming?.pending != true && uploads != null && upload != null && uploads.visibleTo(incoming)) {
        fun canPaste() = displayed != null && terminalView != null && stillSelected() &&
            uploads.targetFor(upload) == displayed && controller.shareEndpoint(displayed.input) != null
        TerminalUploadReceipt(
            upload = upload,
            canPaste = canPaste(),
            onPaste = { text ->
                displayed != null && canPaste() &&
                    terminalView?.pasteText(text) { bytes -> controller.pasteUpload(bytes, displayed.input) } == true
            },
            onDismiss = uploads::dismiss,
        )
    }

    DisposableEffect(group) {
        val attachment = group.attachView(viewAttachmentId)
        onDispose(attachment::close)
    }

    LaunchedEffect(group, selectedTabId) {
        group.activateView(viewAttachmentId)
    }

    LaunchedEffect(controller, terminalTheme.id) {
        controller.applyTheme(terminalTheme.toNativeTheme())
    }

    LaunchedEffect(tailnetState, group, initialConfig, shareTarget) {
        if (shareTarget == null && (initialConfig.transport == SshTransport.DIRECT ||
                tailnetState is TailnetState.Running) && initialConfig.validate() == null) {
            group.ensureConnected()
        }
    }

    // Keep the keyboard out of the way until upload and the explicit path decision finish.
    val shareInProgress = incoming != null && (incoming.pending || upload?.idle == false)
    LaunchedEffect(
        selectedTabId,
        terminalView,
        state.connected,
        state.snapshot != null,
        shareInProgress,
    ) {
        val view = terminalView ?: return@LaunchedEffect
        val target = selectedTabId to view
        if (
            state.connected &&
            state.snapshot != null &&
            !terminalInputCollapsed && !find.active && !shareInProgress &&
            lastAutoInputTarget != target
        ) {
            lastAutoInputTarget = target
            view.requestTerminalInput()
        }
    }

    state.shellChoices?.let { choices ->
        key(controller, choices) {
            ShellSessionPicker(hostDisplayName, choices, terminalBackground = chrome.background) { target, create ->
                controller.selectShell(choices, target, create)
            }
        }
    }
    state.hostKeyPrompt?.let { prompt ->
        HostKeyConfirmationDialog(
            prompt = prompt,
            endpoint = runCatching { tab.config.endpoint }.getOrDefault(tab.config.host),
            onTrust = controller::acceptHostKey,
            onReject = controller::rejectHostKey,
        )
    }
    if (closeSessionRequested) {
        AlertDialog(
            onDismissRequest = { closeSessionRequested = false },
            title = { Text(stringResource(R.string.close_terminal_title)) },
            text = {
                Text(
                    if (tabs.size > 1) {
                        stringResource(R.string.close_terminal_multiple_description, tabs.size)
                    } else {
                        stringResource(R.string.close_terminal_single_description)
                    },
                )
            },
            confirmButton = {
                NovaDestructiveButton(
                    onClick = {
                        closeSessionRequested = false
                        detachTerminal()
                        group.closeSession()
                    },
                ) {
                    Text(stringResource(R.string.action_close))
                }
            },
            dismissButton = {
                NovaSecondaryButton(onClick = { closeSessionRequested = false }) {
                    Text(stringResource(R.string.keep_session))
                }
            },
        )
    }
    tabActions?.let { selected ->
        val localTitle = selected.title.asString()
        val selectedTitle = selected.displayTitle(terminalSettings) ?: localTitle
        AlertDialog(
            onDismissRequest = { tabActions = null },
            title = { Text(selectedTitle) },
            text = {
                Column {
                    TextButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            // Keep server-generated text out of the user's editable name.
                            renameValue = localTitle
                            tabPendingRename = selected
                            tabActions = null
                        },
                    ) { Text(stringResource(R.string.action_rename)) }
                    TextButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            tabPendingClose = selected
                            tabActions = null
                        },
                    ) {
                        Text(stringResource(R.string.close_tab), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                NovaPrimaryButton(onClick = { tabActions = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
    tabPendingRename?.let { selected ->
        AlertDialog(
            onDismissRequest = { tabPendingRename = null },
            title = { Text(stringResource(R.string.rename_tab)) },
            text = {
                OutlinedTextField(
                    value = renameValue,
                    onValueChange = { renameValue = it.take(TerminalSessionGroup.MAX_TAB_TITLE_LENGTH) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.tab_name)) },
                )
            },
            confirmButton = {
                NovaPrimaryButton(
                    onClick = {
                        if (group.renameTab(selected.id, renameValue)) {
                            tabPendingRename = null
                        }
                    },
                    enabled = renameValue.isNotBlank(),
                ) { Text(stringResource(R.string.action_rename)) }
            },
            dismissButton = {
                NovaSecondaryButton(onClick = { tabPendingRename = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
    tabPendingClose?.let { selected ->
        val selectedTitle = selected.displayTitle(terminalSettings) ?: selected.title.asString()
        AlertDialog(
            onDismissRequest = { tabPendingClose = null },
            title = {
                Text(stringResource(R.string.close_named_tab_title, selectedTitle))
            },
            text = { Text(stringResource(R.string.close_tab_description)) },
            confirmButton = {
                NovaDestructiveButton(
                    onClick = {
                        tabPendingClose = null
                        val completed = completedWork()
                        if (group.closeTab(selected.id)) leaveTerminal(completed)
                    },
                ) {
                    Text(stringResource(R.string.close_tab))
                }
            },
            dismissButton = {
                NovaSecondaryButton(onClick = { tabPendingClose = null }) {
                    Text(stringResource(R.string.keep_tab))
                }
            },
        )
    }

    Column(
        modifier = if (find.active) Modifier.fillMaxSize().imePadding() else Modifier.fillMaxSize(),
    ) {
        if (find.active) {
            TerminalFindBar(find, chrome, state.inputTarget?.sessionId, state.inputTarget?.epoch,
                state.snapshot?.frameRevision ?: 0L, onClose = { find.close(terminalView) })
        } else TerminalSessionHeader(
            colors = chrome,
            tab = tab,
            settings = terminalSettings,
            hostDisplayName = hostDisplayName,
            status = if (upload?.busy == true && uploads?.visibleTo(incoming) == true) {
                stringResource(R.string.terminal_clipboard_uploading)
            } else if (state.shellChoices != null) {
                stringResource(R.string.terminal_status_ssh_authenticated)
            } else {
                state.status.asString()
            },
            connected = state.connected,
            security = state.security,
            showAddTab = tabs.size == 1,
            onExit = detachTerminal,
            onAddTab = addTerminalTab,
            onOpenNewWindow = onOpenNewWindow,
            onFind = openFind,
            onDisconnect = { closeSessionRequested = true },
        )
        if (!find.active && shouldShowTerminalTabBar(tabs.size)) {
            TerminalTabBar(
                colors = chrome,
                tabs = tabs,
                settings = terminalSettings,
                selectedTabId = selectedTabId,
                onSelect = group::selectTab,
                onAdd = addTerminalTab,
                onActions = { tabActions = it },
            )
        }

        if (state.connected && state.snapshot != null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                AndroidView(
                    factory = { viewContext ->
                        NovaTerminalView(viewContext).apply {
                            setOnFocusChangeListener { _, focused ->
                                if (focused) {
                                    terminalInputCollapsed = false
                                    group.activateView(viewAttachmentId)
                                }
                            }
                            setWindowFocusGainedListener {
                                group.activateView(viewAttachmentId)
                            }
                            terminalView = this
                            applyAppearance(
                                token = terminalAppearanceToken(terminalSettings, terminalTheme),
                                typeface = terminalSettings.font.typeface(viewContext),
                                textSizeSp = terminalSettings.fontSizeSp,
                                cursorArgb = terminalTheme.cursor,
                                cursorShape = terminalSettings.cursorShape.shapeOverride,
                                selectionArgb = terminalTheme.selection,
                                selectedTextArgb = terminalTheme.selectedText,
                            )
                            setTextSizeChangedListener(onTerminalFontSize)
                            setOneShotModifiers(controlActive, altActive, shiftActive)
                            setTerminalCallbacks(
                                onInput = controller::send,
                                onResize = null,
                                resizeToken = tab.id,
                                inputToken = displayed?.input ?: tab.id,
                                onResizePixels = { columns, rows, cellWidth, cellHeight ->
                                    group.resizeFromView(tab.id, viewAttachmentId, columns, rows, cellWidth, cellHeight)
                                },
                                onScroll = controller::scroll,
                                onModifiersConsumed = {
                                    controlActive = false
                                    altActive = false
                                    shiftActive = false
                                },
                            )
                            state.snapshot?.let(::submitSnapshot)
                        }
                    },
                    update = { view ->
                        terminalView = view
                        view.setOnFocusChangeListener { _, focused ->
                            if (focused) {
                                terminalInputCollapsed = false
                                group.activateView(viewAttachmentId)
                            }
                        }
                        view.applyAppearance(
                            token = terminalAppearanceToken(terminalSettings, terminalTheme),
                            typeface = terminalSettings.font.typeface(view.context),
                            textSizeSp = terminalSettings.fontSizeSp,
                            cursorArgb = terminalTheme.cursor,
                            cursorShape = terminalSettings.cursorShape.shapeOverride,
                            selectionArgb = terminalTheme.selection,
                            selectedTextArgb = terminalTheme.selectedText,
                        )
                        view.setTextSizeChangedListener(onTerminalFontSize)
                        view.setOneShotModifiers(controlActive, altActive, shiftActive)
                        view.setWindowFocusGainedListener {
                            group.activateView(viewAttachmentId)
                        }
                        view.setTerminalCallbacks(
                            onInput = controller::send,
                            onResize = null,
                            resizeToken = tab.id,
                            inputToken = displayed?.input ?: tab.id,
                            onLink = linkHandler.takeIf { displayed != null && routeReady },
                            onResizePixels = { columns, rows, cellWidth, cellHeight ->
                                group.resizeFromView(tab.id, viewAttachmentId, columns, rows, cellWidth, cellHeight)
                            },
                            onScroll = controller::scroll,
                            onModifiersConsumed = {
                                controlActive = false
                                altActive = false
                                shiftActive = false
                            },
                        )
                        state.snapshot?.let(view::submitSnapshot)
                        view.setFindMode(find.active, find.result, openFind)
                    },
                    onRelease = { view ->
                        view.setFindMode(false, null, null)
                        view.releaseTerminalInput()
                        if (terminalView === view) terminalView = null
                        view.setOnFocusChangeListener(null)
                        view.setWindowFocusGainedListener(null)
                        view.setTextSizeChangedListener(null)
                        view.setTerminalCallbacks(
                            onInput = null,
                            onResize = null,
                            onScroll = null,
                            onModifiersConsumed = null,
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (!terminalInputCollapsed && !find.active) {
                key(selectedTabId, state.inputTarget) {
                    TerminalAccessoryKeyboard(
                        keyOrder = terminalSettings.keyOrder,
                        onKeyOrder = onKeyOrder,
                        onShowKeyboard = { if (stillSelected()) terminalView?.requestTerminalInput(true) },
                        colors = chrome,
                        controlActive = controlActive,
                        altActive = altActive,
                        shiftActive = shiftActive,
                        bracketedPasteEnabled = state.snapshot?.bracketedPasteEnabled == true,
                        keyboardFlags = state.snapshot?.keyboardEnhancementFlags ?: 0,
                        onDetach = detachTerminal,
                        onCloseSession = { closeSessionRequested = true },
                        onModifiersChanged = { control, alt, shift ->
                            controlActive = control
                            altActive = alt
                            shiftActive = shift
                            terminalView?.setOneShotModifiers(control, alt, shift)
                        },
                        onSend = { bytes -> if (stillSelected()) terminalView?.sendAccessoryInput(bytes) },
                        onPaste = {
                            if (stillSelected()) terminalView?.pasteFromClipboard { clip ->
                                terminalClipboardPaste(clip) { uri, image ->
                                    uploads?.clipboardAttachment(displayed, uri, image)
                                }
                            }
                        },
                        onKeepTerminalFocus = {
                            terminalView?.requestTerminalInput(showSoftwareKeyboard = false)
                        },
                        onCollapseInput = {
                            terminalView?.releaseTerminalInput()
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            terminalInputCollapsed = true
                        },
                    )
                }
            }
        } else if (state.shellChoices == null) {
            // SSH is already authenticated while the picker is open. Leave the
            // terminal canvas clear of the connection prompt and busy spinner.
            TerminalConnectionSurface(
                modifier = Modifier.weight(1f),
                hostDisplayName = hostDisplayName,
                endpoint = runCatching { initialConfig.endpoint }.getOrDefault(initialConfig.host),
                state = state,
                tailnetRunning = (initialConfig.transport == SshTransport.DIRECT || tailnetState is TailnetState.Running),
                configurationValid = initialConfig.validate() == null,
                onRetry = { controller.connect(tab.config) },
                onEditSshSettings = if (onEditSshSettings == null) null else ({
                    resignTerminalInput()
                    onEditSshSettings()
                }),
            )
        }
    }
}

private fun terminalAppearanceToken(
    settings: TerminalSettings,
    theme: TerminalThemePalette,
): String = "${theme.id}:${settings.font.id}:${settings.fontSizeSp}:${settings.cursorShape.id}"

@Suppress("DEPRECATION")
@Composable
internal fun TerminalSystemBars(colors: TerminalChromeColors) {
    val view = LocalView.current
    val activity = remember(view) { view.context.findActivity() } ?: return
    val appBackground = NovaTheme.colors.backgroundPrimary

    // Terminal input and Find request the IME explicitly. With the default
    // state, Android can reopen a dismissed IME when a task returns from Home.
    DisposableEffect(activity) {
        val window = activity.window
        val previous = window.attributes.softInputMode
        window.setSoftInputMode((previous and LayoutParams.SOFT_INPUT_MASK_STATE.inv()) or
            LayoutParams.SOFT_INPUT_STATE_UNCHANGED)
        onDispose { window.setSoftInputMode(previous) }
    }

    DisposableEffect(activity, view, colors.background, appBackground) {
        val window = activity.window
        val insetsController = WindowCompat.getInsetsController(window, view)
        val previousStatusBarColor = window.statusBarColor
        val previousNavigationBarColor = window.navigationBarColor
        val previousLightStatusBars = insetsController.isAppearanceLightStatusBars
        val previousLightNavigationBars = insetsController.isAppearanceLightNavigationBars

        fun apply(color: Color) {
            window.statusBarColor = color.toArgb()
            window.navigationBarColor = color.toArgb()
            val useDarkIcons = color.luminance() >= 0.5f
            insetsController.isAppearanceLightStatusBars = useDarkIcons
            insetsController.isAppearanceLightNavigationBars = useDarkIcons
        }

        apply(colors.background)
        onDispose {
            window.statusBarColor = previousStatusBarColor
            window.navigationBarColor = previousNavigationBarColor
            insetsController.isAppearanceLightStatusBars = previousLightStatusBars
            insetsController.isAppearanceLightNavigationBars = previousLightNavigationBars
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** The local default stays hidden in single-tab mode, where the host is already shown. */
@Composable
private fun TerminalSessionTab.displayTitle(settings: TerminalSettings): String? = when {
    hasCustomTitle -> title.asString()
    settings.remoteTitlesEnabled -> key(runtime) { runtime.metadata?.title?.collectAsStateWithLifecycle()?.value }
    else -> null
}

@Composable
private fun TerminalSessionHeader(
    colors: TerminalChromeColors,
    tab: TerminalSessionTab,
    settings: TerminalSettings,
    hostDisplayName: String,
    status: String,
    connected: Boolean,
    security: SshSecurity?,
    showAddTab: Boolean,
    onExit: () -> Unit,
    onAddTab: () -> Unit,
    onOpenNewWindow: () -> Unit,
    onFind: (() -> Unit)?,
    onDisconnect: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val showSecurity = rememberSshSecuritySheet(security, hostDisplayName)
    var showGestures by remember { mutableStateOf(false) }
    if (showGestures) TerminalGestureGuide { showGestures = false }
    val progress = if (connected && settings.commandProgressEnabled) key(tab.runtime) {
        tab.runtime.metadata?.progress?.collectAsStateWithLifecycle()?.value
    } else null
    val singleTitle = if (connected && showAddTab) tab.displayTitle(settings) else null
    // Overlay the existing header border. Changing progress cannot resize the terminal or cover text.
    Box {
        Surface(
            color = colors.background,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(horizontal = NovaSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onExit) {
                    Icon(
                        NovaIcons.ArrowBack,
                        contentDescription = stringResource(R.string.cd_detach_terminal_to_host),
                        tint = colors.foreground,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(NovaSpacing.xxs),
                ) {
                    Text(
                        hostDisplayName,
                        color = colors.foreground,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NovaSpacing.xs)) {
                        SshSecurityIndicator(security, colors.connected, colors.secondary)
                        Text(
                            status,
                            color = if (connected) colors.connected else colors.secondary,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                        )
                        when (progress?.state) {
                            TerminalCommandProgress.State.Paused -> Icon(Icons.Outlined.Pause, null, Modifier.size(14.dp), tint = colors.warning)
                            TerminalCommandProgress.State.Error -> Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(14.dp), tint = colors.destructive)
                            else -> Unit
                        }
                        if (singleTitle != null && singleTitle != hostDisplayName) {
                            Text("· $singleTitle", color = colors.secondary, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (showAddTab) {
                    IconButton(onClick = onAddTab) {
                        Icon(
                            NovaIcons.Add,
                            contentDescription = stringResource(R.string.cd_new_terminal_tab),
                            tint = colors.foreground,
                        )
                    }
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.cd_terminal_actions),
                            tint = colors.foreground,
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        if (onFind != null) TerminalFindItem(screenOnly = false, enabled = true) {
                            menuExpanded = false
                            onFind()
                        }
                        SshSecurityMenuItem(security) {
                            menuExpanded = false
                            showSecurity()
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.terminal_gestures)) },
                            onClick = { menuExpanded = false; showGestures = true },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.open_new_window)) },
                            trailingIcon = {
                                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null)
                            },
                            onClick = {
                                menuExpanded = false
                                onOpenNewWindow()
                            },
                        )
                        NovaMenuDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.close_session), color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                menuExpanded = false
                                onDisconnect()
                            },
                        )
                    }
                }
            }
        }
        if (progress != null) {
            TerminalProgressBar(progress, colors, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun TerminalProgressBar(progress: TerminalCommandProgress, colors: TerminalChromeColors, modifier: Modifier) {
    val (label, tint) = when (progress.state) {
        TerminalCommandProgress.State.Paused -> R.string.terminal_command_paused to colors.warning
        TerminalCommandProgress.State.Error -> R.string.terminal_command_error to colors.destructive
        else -> R.string.terminal_command_running to colors.accent
    }
    val description = stringResource(label)
    val track = modifier.fillMaxWidth().height(3.dp).semantics { contentDescription = description }
    val percent = progress.percent
    when {
        percent != null -> LinearProgressIndicator(
            progress = { percent / 100f }, modifier = track, color = tint, trackColor = colors.border,
        )
        progress.state == TerminalCommandProgress.State.Indeterminate ->
            LinearProgressIndicator(modifier = track, color = tint, trackColor = colors.border)
        // An error or pause can arrive without a percentage. Never announce an invented value.
        else -> Box(track.background(tint))
    }
}

internal fun shouldShowTerminalTabBar(tabCount: Int): Boolean = tabCount > 1

@Composable
private fun TerminalConnectionSurface(
    modifier: Modifier,
    hostDisplayName: String,
    endpoint: String,
    state: TerminalConnectionState,
    tailnetRunning: Boolean,
    configurationValid: Boolean,
    onRetry: () -> Unit,
    onEditSshSettings: (() -> Unit)?,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = false) {}
            .padding(NovaSpacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(NovaSpacing.md),
        ) {
            Icon(
                imageVector = NovaIcons.Terminal,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = NovaTheme.colors.primary,
            )
            Text(
                hostDisplayName,
                style = MaterialTheme.typography.titleLarge,
                color = NovaTheme.colors.textPrimary,
            )
            Text(
                endpoint,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                color = NovaTheme.colors.textSecondary,
            )
            if (
                state.busy ||
                (
                    tailnetRunning &&
                        configurationValid &&
                        state.status == uiText(R.string.terminal_status_preparing)
                )
            ) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
            }
            Text(
                when {
                    !tailnetRunning -> stringResource(R.string.terminal_requires_tailnet)
                    !configurationValid -> stringResource(R.string.terminal_requires_settings)
                    else -> state.status.asString()
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (!tailnetRunning || !configurationValid) {
                    NovaTheme.colors.statusDisconnected
                } else {
                    NovaTheme.colors.textSecondary
                },
            )
            if (!state.busy) {
                Row(horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm)) {
                    if (tailnetRunning && configurationValid) {
                        NovaPrimaryButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                    }
                    if (onEditSshSettings != null) TextButton(onClick = onEditSshSettings) {
                        Text(stringResource(R.string.feature_ssh_settings))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TerminalTabBar(
    colors: TerminalChromeColors,
    tabs: List<TerminalSessionTab>,
    settings: TerminalSettings,
    selectedTabId: Int,
    onSelect: (Int) -> Unit,
    onAdd: () -> Unit,
    onActions: (TerminalSessionTab) -> Unit,
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 40.dp) {
        Surface(
            color = colors.background,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = NovaSpacing.sm),
                horizontalArrangement = Arrangement.spacedBy(NovaSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { tab ->
                    val selected = tab.id == selectedTabId
                    val title = tab.displayTitle(settings) ?: tab.title.asString()
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = if (selected) colors.foreground.copy(alpha = 0.13f) else Color.Transparent,
                        border = if (selected) BorderStroke(1.dp, colors.foreground.copy(alpha = 0.28f)) else null,
                        modifier = Modifier.combinedClickable(
                            onClick = { onSelect(tab.id) },
                            onLongClickLabel = stringResource(R.string.cd_manage_tab, title),
                            onLongClick = { onActions(tab) },
                        ),
                    ) {
                        Text(
                            text = title,
                            modifier = Modifier.widthIn(min = 48.dp, max = 176.dp).heightIn(min = 40.dp).wrapContentHeight(Alignment.CenterVertically)
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (selected) colors.foreground else colors.secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = onAdd, enabled = tabs.size < 6, modifier = Modifier.size(40.dp)) {
                    Icon(
                        NovaIcons.Add,
                        contentDescription = stringResource(R.string.cd_new_terminal_tab),
                        tint = if (tabs.size < 6) colors.secondary else colors.secondary.copy(alpha = 0.35f),
                    )
                }
            }
        }
    }
}
