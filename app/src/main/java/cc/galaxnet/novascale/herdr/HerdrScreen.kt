/* NovaScale for Android. Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale.herdr

import cc.galaxnet.novascale.terminalfeature.upload.TerminalUploadReceipt
import cc.galaxnet.novascale.ui.NovaPrimaryButton
import cc.galaxnet.novascale.ui.NovaDestructiveButton

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.NovaScaleTopBar
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.sharing.IncomingShare
import cc.galaxnet.novascale.remote.HostKeyConfirmationDialog
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.review.rememberReviewThreshold
import cc.galaxnet.novascale.terminal.NovaTerminalView
import cc.galaxnet.novascale.terminal.hasPhysicalKeyboard
import cc.galaxnet.novascale.terminalfeature.TerminalLinkOptions
import cc.galaxnet.novascale.terminalfeature.terminalLinks
import cc.galaxnet.novascale.terminalfeature.TerminalAccessoryKeyboard
import cc.galaxnet.novascale.terminalfeature.TerminalPanelState
import cc.galaxnet.novascale.terminalfeature.TerminalFind
import cc.galaxnet.novascale.terminalfeature.TerminalFindBar
import cc.galaxnet.novascale.terminalfeature.TerminalSettings
import cc.galaxnet.novascale.terminalfeature.TerminalSystemBars
import cc.galaxnet.novascale.terminalfeature.TerminalThemePalette
import cc.galaxnet.novascale.terminalfeature.chromeColors
import cc.galaxnet.novascale.ui.NovaTheme
import cc.galaxnet.novascale.ui.UiText
import cc.galaxnet.novascale.ui.asString
import cc.galaxnet.novascale.ui.resolve

private val HerdrState.readyForReview: Boolean
    get() = connected && !busy && !recovering && !stoppedByService && snapshot != null &&
        hostKeyPrompt == null && actionError == null

/** The owner retains an attachment on detach and releases it on explicit close. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HerdrScreen(
    controller: HerdrController,
    config: RemoteConnectionConfig,
    settings: TerminalSettings,
    theme: TerminalThemePalette,
    onDetach: () -> Unit,
    onClose: () -> Unit,
    onEditSshSettings: (() -> Unit)? = onClose,
    hostName: String = config.host,
    onKeyOrder: (List<String>) -> Unit = {},
    linkOptions: TerminalLinkOptions = TerminalLinkOptions(),
    incoming: IncomingShare? = null,
    browseSessions: Boolean = false,
    retainedTarget: HerdrUploadTarget? = null,
    onCompletedWork: (() -> Unit)? = null,
) {
    val state by androidx.compose.runtime.key(controller) { controller.state.collectAsStateWithLifecycle() }
    if (state.stoppedByService) {
        LaunchedEffect(controller) { onDetach() }
        return
    }
    val reviewing = incoming?.pending == true
    if (reviewing) DisposableEffect(controller, incoming) {
        controller.reviewingShare = true
        onDispose { controller.reviewingShare = false }
    }
    var choice by remember(controller, incoming) {
        mutableStateOf(retainedTarget?.let { HerdrShareChoice(terminal = it.terminal, retained = it) })
    }
    val cancel = if (incoming != null && reviewing) incoming::cancel else onClose
    // Host browsing must not present or meter an unrelated retained attachment.
    if (reviewing && browseSessions && choice == null && state.sessionName != null) {
        if (!controller.core) {
            HerdrTuiShareBrowser(controller, config, hostName, cancel) { choice = it }
            return
        }
        if (state.connected) {
            HerdrCorePicker(controller, hostName, state.coreInventory, current = state.coreTarget,
                onDismiss = cancel, busy = state.busy || state.recovering,
                onShareSelection = { choice = HerdrShareChoice(terminal = it) },
                allowanceContent = { HerdrAllowance(controller) })
            return
        }
    }
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(controller, lifecycleOwner) {
        val owner = Any()
        val observer = androidx.lifecycle.LifecycleEventObserver { _, _ ->
            controller.setPresented(owner, lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        controller.setPresented(owner, lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); controller.setPresented(owner, false) }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val physicalKeyboard = LocalConfiguration.current.hasPhysicalKeyboard
    val imeVisible = WindowInsets.isImeVisible
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val chrome = remember(theme) { theme.chromeColors() }
    var terminal by remember(controller) { mutableStateOf<NovaTerminalView?>(null) }
    var initialInputView by remember(controller) { mutableStateOf<NovaTerminalView?>(null) }
    var terminalFocused by remember(controller) { mutableStateOf(false) }
    // In Core, sessionName is a display label that can change with every OSC title update.
    // Only the legacy TUI identifies the session by name.
    val sessionKey = if (controller.core) state.coreTarget else state.sessionName
    // A resize can temporarily invalidate the frame. Keep the custom panel through
    // that gap, but never carry it across a session, pane or recovery boundary.
    val panel = remember(controller, sessionKey, state.navigation.focusedPaneId,
        state.recovering, state.connected, physicalKeyboard) { TerminalPanelState() }
    val accessoryVisible = !physicalKeyboard && (imeVisible || panel.active) && terminalFocused
    var displayedTarget by remember(controller) { mutableStateOf<HerdrInputTarget?>(null) }
    var closeRequested by remember { mutableStateOf(false) }
    var control by remember(panel) { mutableStateOf(false) }
    var alt by remember(panel) { mutableStateOf(false) }
    var shift by remember(panel) { mutableStateOf(false) }
    var restoreTerminalFocus by remember { mutableStateOf(false) }
    var selectedSession by rememberSaveable(controller) { mutableStateOf("default") }
    var coreSection by remember(controller, state.coreTarget) { mutableStateOf<CoreSection?>(null) }
    val upload by androidx.compose.runtime.key(controller) { controller.uploads.state.collectAsStateWithLifecycle() }
    val usedLongEnough = rememberReviewThreshold(
        controller, sessionKey,
        active = onCompletedWork != null && incoming == null && state.readyForReview && !upload.busy,
    )
    val showingUpload = upload.busy && controller.uploads.visibleTo(incoming)
    val find = remember(controller, sessionKey, state.connected, state.recovering) { TerminalFind() }
    val linkHandler = androidx.compose.runtime.key(controller, sessionKey,
        state.navigation.bootId, state.navigation.focusedPaneId, state.connected, state.recovering) {
        terminalLinks(terminal, linkOptions) { state.snapshotTarget?.let(controller::linkHost) }
    }
    val openFind: (() -> Unit)? = if (state.connected && !state.recovering && state.snapshotTarget != null && !upload.busy) {
        {
            control = false
            alt = false
            shift = false
            restoreTerminalFocus = false
            find.open(terminal, imeVisible)
        }
    } else null
    var documentTicket by rememberSaveable(controller) { mutableStateOf<String?>(null) }
    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        controller.uploads.picked(documentTicket, uri)
        documentTicket = null
    }
    val pickUploadFile: () -> Unit = {
        controller.uploadTarget()?.let { target ->
            documentTicket = controller.uploads.beginPicker(target)
            try { documentPicker.launch(arrayOf("*/*")) }
            catch (_: android.content.ActivityNotFoundException) {
                controller.uploads.picked(documentTicket, null)
                documentTicket = null
                android.widget.Toast.makeText(context, R.string.herdr_core_upload_failed,
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    val uploadClipboardImage: () -> Unit = { controller.uploadClipboardImage(context) }
    fun leaveSession(exit: () -> Unit) {
        // A resize can briefly invalidate input. Require a live displayed frame at exit.
        val live = controller.state.value
        val completed = usedLongEnough() && live.readyForReview && live.actionPending == null &&
            live.snapshotTarget != null && live.snapshotTarget == displayedTarget && !controller.uploads.state.value.busy
        terminal?.releaseTerminalInput()
        keyboard?.hide()
        exit()
        if (completed) onCompletedWork?.invoke()
    }
    val detach = { leaveSession(if (reviewing) cancel else onDetach) }
    val leave = { if (state.sessionName != null) detach() else cancel() }
    BackHandler {
        if (incoming != null && showingUpload) controller.uploads.cancel()
        else if (imeVisible) { terminal?.releaseTerminalInput(); keyboard?.hide() }
        else leave()
    }

    LaunchedEffect(controller) { controller.connectIfNeeded(config) }
    LaunchedEffect(controller, theme) { controller.applyTheme(theme.toNativeTheme()) }
    LaunchedEffect(controller, settings.herdrImproveTextContrast) { controller.setImproveTextContrast(settings.herdrImproveTextContrast) }
    // Opening the IME invalidates the displayed input frame during a resize. Defer it
    // until the incoming upload and its optional paste have both finished.
    val deferFocus = incoming != null && (reviewing || !upload.idle)
    LaunchedEffect(terminal, windowFocused, state.connected, state.recovering, state.snapshotTarget != null, deferFocus, physicalKeyboard) {
        val view = terminal ?: return@LaunchedEffect
        if (deferFocus || (incoming != null && !controller.uploads.state.value.idle)) return@LaunchedEffect
        if (!find.active && windowFocused && state.connected && !state.recovering && state.snapshotTarget != null &&
            (physicalKeyboard || initialInputView !== view)) {
            // Refocus physical keys after attachment. Only open the IME once per presentation.
            initialInputView = view
            view.requestTerminalInput()
        }
    }
    LaunchedEffect(accessoryVisible) {
        if (!accessoryVisible) {
            control = false; alt = false; shift = false
            terminal?.setOneShotModifiers(false, false, false)
        }
    }
    LaunchedEffect(restoreTerminalFocus, state.actionPending, state.navigation.ready, state.snapshotTarget, displayedTarget, state.actionError) {
        if (restoreTerminalFocus && !state.recovering && state.actionPending == null && state.navigation.ready && state.actionError == null &&
            state.snapshotTarget != null && displayedTarget == state.snapshotTarget) {
            terminal?.requestTerminalInput(showSoftwareKeyboard = false)
            restoreTerminalFocus = false
        }
    }
    LaunchedEffect(controller) {
        controller.clipboardWrites.collect { text ->
            terminal?.takeIf { it.isShown && it.hasWindowFocus() && it.isFocused }?.copyRemoteText(text)
        }
    }
    LaunchedEffect(controller, context) {
        controller.notices.collect { notice ->
            android.widget.Toast.makeText(context, notice.resolve(context), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    DisposableEffect(controller) {
        onDispose {
            terminal?.setTerminalCallbacks(null, null)
            terminal?.releaseTerminalInput()
            terminal = null
            displayedTarget = null
        }
    }
    if (closeRequested) AlertDialog(onDismissRequest = { closeRequested = false },
        title = { Text(stringResource(R.string.herdr_close_title)) },
        text = { Text(stringResource(R.string.herdr_close_description)) },
        confirmButton = { NovaDestructiveButton(onClick = { closeRequested = false; leaveSession(onClose) }) {
            Text(stringResource(R.string.herdr_close))
        } },
        dismissButton = { TextButton(onClick = { closeRequested = false }) { Text(stringResource(R.string.action_cancel)) } })

    state.actionError?.let { message ->
        AlertDialog(onDismissRequest = controller::dismissActionError,
            title = { Text(stringResource(R.string.herdr_action_error)) }, text = { Text(message.asString()) },
            confirmButton = { TextButton(onClick = controller::dismissActionError) { Text(stringResource(R.string.action_done)) } },
            dismissButton = { TextButton(onClick = { controller.dismissActionError(); controller.reconnect(config) }) { Text(stringResource(R.string.herdr_reconnect)) } })
    }

    if (incoming != null) {
        DisposableEffect(controller, incoming) {
            onDispose { controller.uploads.cancelOwned(incoming) }
        }
        if (reviewing && state.connected && !state.busy && state.snapshot != null) {
            HerdrShareReview(incoming, choice, controller, config, hostName, state, displayedTarget)
        }
    }
    fun canPaste(displayed: HerdrInputTarget?) = controller.canPasteUpload(upload, displayed) &&
        (incoming == null || controller.uploads.targetFor(upload)?.let { controller.shareCurrent(it, config) } == true)
    if (!reviewing && controller.uploads.visibleTo(incoming)) TerminalUploadReceipt(
        upload = upload,
        canPaste = terminal != null && canPaste(displayedTarget),
        onPaste = { text ->
            val displayed = displayedTarget
            canPaste(displayed) &&
                terminal?.pasteText(text) { bytes -> controller.send(bytes, displayed) } == true
        },
        onDismiss = controller.uploads::dismiss,
    )
    if ((!state.connected && !state.recovering) || state.snapshot == null) {
        val missingKey = (state.status as? UiText.Resource)?.id == R.string.ssh_saved_key_unavailable
        Surface(Modifier.fillMaxSize(), color = NovaTheme.colors.backgroundPrimary) {
            Column(Modifier.fillMaxSize().imePadding()) {
                NovaScaleTopBar(stringResource(if (controller.core) R.string.herdr_core_title else R.string.herdr_title),
                    showBack = true, onBack = leave)
                if (missingKey || state.sessionName != null) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(hostName, style = MaterialTheme.typography.titleMedium)
                        Text(state.status.asString(), style = MaterialTheme.typography.bodyMedium)
                        if (state.busy) CircularProgressIndicator()
                        else if (missingKey) {
                            if (onEditSshSettings != null) NovaPrimaryButton(onClick = onEditSshSettings) { Text(stringResource(R.string.feature_ssh_settings)) }
                        } else if (state.hostKeyPrompt == null) {
                            NovaPrimaryButton(onClick = { controller.reconnect(config) }) { Text(stringResource(R.string.herdr_reconnect)) }
                            TextButton(onClick = { controller.discover(config) }) { Text(stringResource(R.string.herdr_choose_another)) }
                        }
                        TextButton(onClick = cancel) { Text(stringResource(R.string.action_cancel)) }
                    }
                }
            }
        }
        if (!missingKey && state.sessionName == null) {
            val allowanceContent: @Composable () -> Unit = { HerdrAllowance(controller) }
            val pickerError = when ((state.status as? UiText.Resource)?.id) {
                R.string.herdr_core_target_missing, R.string.pro_storage_error, R.string.pro_herdr_limit -> true
                else -> false
            }
            val status = state.status.asString().takeIf { !state.choosingSession || pickerError }
            if (controller.core) {
                HerdrCorePicker(controller, hostName, state.coreInventory.takeIf { state.choosingSession },
                    onRefresh = { controller.discover(config) },
                    onExecutable = { controller.discover(config, it) }, onDismiss = cancel,
                    onShareSelection = if (reviewing) ({ choice = HerdrShareChoice(terminal = it) }) else null,
                    busy = state.busy, status = status, allowanceContent = allowanceContent)
            } else {
                HerdrSessionPicker(hostName, state.sessions, controller.executable,
                    selected = selectedSession, onSelect = { selectedSession = it }, existingOnly = reviewing,
                    onConnect = { name ->
                        if (!reviewing) controller.selectSession(name)
                        else if (controller.state.value.sessions.any { it.name == name && it.running }) {
                            choice = HerdrShareChoice(sessionName = name)
                            controller.selectSession(name, existingOnly = true)
                        }
                    },
                    onRefresh = { controller.discover(config) }, onExecutable = { controller.discover(config, it) },
                    onDismiss = cancel, ready = state.choosingSession, busy = state.busy,
                    status = status, allowanceContent = allowanceContent)
            }
        }
        // Keep explicit SSH trust above the connection sheet, including discovery failures.
        state.hostKeyPrompt?.let { prompt ->
            HostKeyConfirmationDialog(prompt, config.endpoint, controller::acceptHostKey, controller::rejectHostKey)
        }
        return
    }
    TerminalSystemBars(chrome)
    CompositionLocalProvider(
        LocalContentColor provides chrome.foreground,
        LocalHerdrTerminalBackground provides chrome.background,
    ) {
        coreSection?.let { section ->
            if (state.connected && state.coreTarget != null) {
                HerdrCorePicker(controller, hostName, state.coreInventory, current = state.coreTarget, initial = section,
                    onDismiss = { coreSection = null }, busy = state.busy || state.recovering || upload.busy)
            }
        }
        Surface(Modifier.fillMaxSize(), color = chrome.background, contentColor = chrome.foreground) {
            Column(if (panel.active) Modifier.fillMaxSize() else Modifier.fillMaxSize().imePadding()) {
                val canUpload = !reviewing && documentTicket == null && controller.uploads.availableForShare() && controller.uploadTarget() != null
                if (find.active) {
                    TerminalFindBar(find, chrome, state.snapshotTarget?.sessionId, state.snapshotTarget?.epoch,
                        state.snapshot?.frameRevision ?: 0L, screenOnly = !controller.core, onClose = { find.close(terminal) })
                } else if (controller.core) {
                    HerdrCoreBar(hostName, state.sessionName.orEmpty(), state.recovering, chrome, onDetach = detach,
                        busy = state.busy, uploading = showingUpload, canUpload = canUpload,
                        onBrowse = { coreSection = it }, attention = state.coreInventory?.inbox?.any { it.status?.priority == 0 } == true,
                        onUpload = pickUploadFile, onUploadClipboardImage = uploadClipboardImage,
                        onCancelUpload = controller.uploads::cancel,
                        onFind = openFind, security = state.security,
                        onKeyboard = { terminal?.requestTerminalInput(showSoftwareKeyboard = true) },
                        onReconnect = { controller.reconnect(config) },
                        onClose = { closeRequested = true })
                } else HerdrNativeControls(
                    state.navigation, state.recovering || state.actionPending != null, hostName,
                    state.sessionName ?: stringResource(R.string.herdr_default_session), chrome,
                    connectionStatus = if (state.recovering) stringResource(R.string.herdr_restoring) else null,
                    uploading = showingUpload, canUpload = canUpload,
                    onUpload = pickUploadFile, onUploadClipboardImage = uploadClipboardImage,
                    onCancelUpload = controller.uploads::cancel,
                    onAction = { action, boot ->
                        control = false; alt = false; shift = false
                        terminal?.setOneShotModifiers(false, false, false)
                        restoreTerminalFocus = true
                        controller.performAction(action, boot)
                    },
                    onDetach = detach,
                    onFind = openFind, security = state.security,
                    onKeyboard = { terminal?.requestTerminalInput(showSoftwareKeyboard = true) },
                    onClose = { closeRequested = true }, onReconnect = { controller.reconnect(config) },
                )
                androidx.compose.runtime.key(state.coreTarget) {
                    AndroidView(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        factory = { NovaTerminalView(it).also { view -> terminal = view } },
                        update = { view ->
                            terminal = view
                            // Herdr Remote enables mouse reporting even at an ordinary shell prompt.
                            view.preferLocalTouchSelection = !controller.core
                            view.hardwareKeyboardConnected = physicalKeyboard
                            view.setOnFocusChangeListener { _, focused -> terminalFocused = focused }
                            terminalFocused = view.isFocused
                            view.applyAppearance(
                                token = "${theme.id}:${settings.fontId}:${settings.fontSizeSp}:${settings.cursorShapeId}",
                                typeface = settings.font.typeface(view.context), textSizeSp = settings.fontSizeSp,
                                cursorArgb = theme.cursor, cursorShape = settings.cursorShape.shapeOverride,
                                selectionArgb = theme.selection, selectedTextArgb = theme.selectedText,
                            )
                            state.snapshot?.let(view::submitSnapshot)
                            view.setFindMode(find.active, find.result, openFind)
                            val target = state.snapshotTarget.takeUnless { state.recovering }
                            displayedTarget = target
                            view.setOneShotModifiers(control, alt, shift)
                            view.setTerminalCallbacks(onInput = { bytes -> controller.send(bytes, target) },
                                onClipboardPaste = { clip ->
                                    herdrClipboardPaste(clip) { uri ->
                                        val destination = controller.uploadTarget()?.takeIf { it.frame == target }
                                        controller.uploads.clipboardImage(destination, uri)
                                    }
                                },
                                onScroll = if (controller.core) { rows -> controller.scrollCore(rows, target) } else null,
                                onRemoteScroll = if (controller.core) null else { bytes -> controller.send(bytes, target) },
                                onResize = null, onResizePixels = controller::resize, resizeToken = controller,
                                inputToken = target,
                                onLink = linkHandler.takeIf { target != null && state.actionPending == null },
                                onModifiersConsumed = { control = false; alt = false; shift = false })
                        },
                        onRelease = { view ->
                            view.setFindMode(false, null, null)
                            view.releaseTerminalInput()
                            view.setOnFocusChangeListener(null)
                            view.setTerminalCallbacks(null, null)
                            if (initialInputView === view) initialInputView = null
                            if (terminal === view) { terminal = null; displayedTarget = null; terminalFocused = false }
                        },
                    )
                }
                val inputTarget = state.snapshotTarget
                if (!find.active && accessoryVisible) androidx.compose.runtime.key(panel) {
                    TerminalAccessoryKeyboard(
                        panel = panel, keyOrder = settings.keyOrder, onKeyOrder = onKeyOrder,
                        onShowKeyboard = { terminal?.requestTerminalInput(true) },
                        colors = chrome, controlActive = control, altActive = alt, shiftActive = shift,
                        bracketedPasteEnabled = state.snapshot?.bracketedPasteEnabled == true,
                        keyboardFlags = state.snapshot?.keyboardEnhancementFlags ?: 0,
                        onDetach = detach, onCloseSession = { closeRequested = true },
                        onModifiersChanged = { ctrl, nextAlt, nextShift ->
                            control = ctrl; alt = nextAlt; shift = nextShift
                            terminal?.setOneShotModifiers(ctrl, nextAlt, nextShift)
                        },
                        onSend = { bytes ->
                            if (inputTarget != null && displayedTarget == inputTarget && controller.state.value.snapshotTarget == inputTarget) {
                                terminal?.sendAccessoryInput(bytes)
                            }
                        }, onPaste = { terminal?.pasteFromClipboard() },
                        onKeepTerminalFocus = { terminal?.requestTerminalInput(showSoftwareKeyboard = false) },
                        onCollapseInput = { terminal?.releaseTerminalInput(); keyboard?.hide() },
                    )
                }
            }
        }
    }
}
