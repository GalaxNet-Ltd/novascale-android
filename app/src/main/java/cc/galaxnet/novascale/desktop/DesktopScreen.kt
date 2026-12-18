// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.galaxnet.novascale.AppPreferences.DesktopMouseMode
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.billing.ProFeature
import cc.galaxnet.novascale.core.TailnetConnectionPath
import cc.galaxnet.novascale.nativecore.DesktopEvent
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.review.rememberReviewThreshold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

@Composable
internal fun rememberDesktopController(target: DesktopTarget): DesktopController {
    val holder: DesktopViewModel = viewModel()
    val controller = remember(holder, target) { holder.acquire(target) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = LocalContext.current.activity()
    DisposableEffect(controller, lifecycle) {
        fun sync() = controller.setResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> sync() }
        lifecycle.addObserver(observer)
        sync()
        onDispose {
            lifecycle.removeObserver(observer)
            controller.setResumed(false)
            if (activity?.isChangingConfigurations != true) holder.release(controller)
        }
    }
    return controller
}

private val DesktopController.readyForReview: Boolean
    get() = busy && resumedAndVisible && picture && switchingTo == null && error == null

@Composable
internal fun DesktopScreen(
    controller: DesktopController,
    onCompletedWork: (() -> Unit)? = null,
    exit: () -> Unit,
) {
    // Only the port survives a presentation change or retry. Leaving the sheet
    // discards the password and the opt-in to save it.
    var port by rememberSaveable(controller) { mutableStateOf<String?>(null) }
    var setupError by remember(controller) { mutableStateOf(false) }
    LaunchedEffect(controller) {
        if (port != null) return@LaunchedEffect
        try {
            val lastPort = controller.secrets.lastPort(controller.target)
            if (port == null) port = lastPort.toString()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (port == null) setupError = true }
    }
    // A rejected reservation can finish after the viewer was shown. Avoid
    // reopening setup on top of the visit limit prompt in that frame.
    val paywall by controller.app.billing.manager.request.collectAsStateWithLifecycle()
    if (controller.busy) {
        val presentation = controller.presentationId
        val usedLongEnough = rememberReviewThreshold(
            controller, presentation,
            active = onCompletedWork != null && paywall == null && controller.readyForReview,
        )
        val leaveViewer = {
            val completed = usedLongEnough() && controller.readyForReview && controller.presentationId == presentation &&
                controller.target.live(controller.app)
            exit()
            if (completed) onCompletedWork?.invoke()
        }
        // The viewer's own Back handler dismisses keyboard shortcuts first.
        BackHandler(onBack = leaveViewer)
        Surface(Modifier.fillMaxSize().imePadding()) {
            BoxWithConstraints { DesktopViewer(controller, leaveViewer, maxHeight) }
        }
    } else if (paywall?.feature != ProFeature.DESKTOP_VISITS) key(controller) {
        DesktopConnectionSheet(controller, port.orEmpty(), { port = it }, setupError, exit)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopViewer(controller: DesktopController, exit: () -> Unit, availableHeight: Dp) {
    var canvas by remember(controller) { mutableStateOf<DesktopCanvas?>(null) }
    var menu by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    val preferences = controller.app.preferences
    val mode by preferences.desktopMouseMode.collectAsStateWithLifecycle(initialValue = DesktopMouseMode.AUTO)
    val scope = rememberCoroutineScope()
    var mouse by remember(mode) { mutableStateOf(mode != DesktopMouseMode.HIDDEN) }
    var external by remember(mode) { mutableStateOf(false) }
    val configuration = LocalConfiguration.current
    val physicalKeyboard = configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
        configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    val keyboardShown = WindowInsets.isImeVisible
    val state = controller.display
    val control = controller.control
    // A hardware keyboard can suppress the IME entirely. The user can still
    // open the remote shortcuts, and Back dismisses them before leaving.
    var shortcutsOnly by remember(controller, control, physicalKeyboard, keyboardShown) { mutableStateOf(false) }
    val keyboardActive = keyboardShown || shortcutsOnly
    BackHandler(enabled = shortcutsOnly) { shortcutsOnly = false }
    var modifiers by remember(state?.epoch, control, keyboardActive) { mutableIntStateOf(0) }
    var dock by remember(control) { mutableStateOf(IntSize.Zero) }
    val switching = controller.switchingTo
    LaunchedEffect(controller, controller.error, controller.picture) {
        if (controller.picture && controller.error == R.string.desktop_switch_failed) {
            delay(5_000)
            controller.dismissSwitchFailure()
        }
    }
    if (help) {
        DisposableEffect(controller) {
            controller.setHelp(true)
            onDispose { controller.setHelp(false) }
        }
        AlertDialog(onDismissRequest = { help = false }, title = { Text(stringResource(R.string.desktop_help)) },
            text = { Text(stringResource(R.string.desktop_hints)) },
            confirmButton = { TextButton(onClick = { help = false }) { Text(stringResource(R.string.desktop_close)) } })
    }
    // A landscape IME can leave less room than the toolbar and shortcuts alone.
    // Share one row when the two 48 dp bars and the padded dock no longer fit.
    val showKeys = control && keyboardActive && state != null
    val inlineTools = showKeys && availableHeight < 48.dp + 72.dp + 48.dp
    // Even the one-row mouse needs 48 dp below the toolbar. Keep the user's
    // selection while it cannot fit, then restore it when the IME closes.
    val mouseFits = availableHeight >= 48.dp + 48.dp
    @Composable
    fun Shortcuts() {
        val platform = state?.platform.orEmpty().ifBlank {
            val target = controller.target
            if (target.savedHost) "" else controller.app.tailnetBackend.currentPeers
                .firstOrNull { it.stableNodeId == target.hostId && it.nodeKeyDigest == target.peerDigest }?.os.orEmpty()
        }
        DesktopKeyboard(platform, modifiers, onModifiersChange = {
            modifiers = it
            canvas?.modifiers = it
        }, onKey = { canvas?.sendKey(it) })
    }
    @Composable
    fun Controls(modifier: Modifier) {
        DesktopControls(
            mouse = mouse.takeIf { mouseFits }, keyboard = keyboardActive,
            toggleMouse = { mouse = !mouse },
            toggleKeyboard = {
                if (physicalKeyboard && !keyboardShown) {
                    shortcutsOnly = !shortcutsOnly
                    if (shortcutsOnly) canvas?.keyboard(false)
                } else canvas?.keyboard(keyboardShown)
            },
            modifier = modifier,
            inline = inlineTools,
        )
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = exit) { Icon(Icons.Outlined.Close, stringResource(R.string.desktop_exit)) }
            Text(controller.target.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (inlineTools) {
                Box(Modifier.weight(4.5f).padding(horizontal = 4.dp)) { Shortcuts() }
                Controls(Modifier)
            }
            if (state?.controllable == false) Text(stringResource(R.string.desktop_viewonly),
                style = MaterialTheme.typography.labelMedium)
            if (state != null && state.displays.size > 1) {
                DesktopDisplays(state, controller.picture && switching == null, controller::select)
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.desktop_menu)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.desktop_fit)) },
                        onClick = { menu = false; canvas?.fit() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.desktop_stats)) },
                        trailingIcon = { if (controller.showStats) Icon(Icons.Outlined.Check, null) },
                        onClick = { menu = false; controller.showStats = !controller.showStats })
                    DropdownMenuItem(text = { Text(stringResource(R.string.desktop_help)) },
                        onClick = { menu = false; help = true })
                    HorizontalDivider()
                    Text(stringResource(R.string.desktop_mouse), modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelSmall)
                    listOf(DesktopMouseMode.AUTO to R.string.desktop_auto, DesktopMouseMode.SHOWN to R.string.desktop_shown,
                        DesktopMouseMode.HIDDEN to R.string.desktop_hidden).forEach { (setting, label) ->
                        DropdownMenuItem(text = { Text(stringResource(label)) }, trailingIcon = {
                            if (mode == setting) Icon(Icons.Outlined.Check, null)
                        }, onClick = {
                            menu = false
                            scope.launch {
                                try {
                                    preferences.setDesktopMouseMode(setting)
                                    external = false
                                    mouse = setting != DesktopMouseMode.HIDDEN
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) {
                                    Toast.makeText(controller.app, R.string.desktop_storage, Toast.LENGTH_SHORT).show()
                                }
                            }
                        })
                    }
                }
            }
        }
        // A zoomed TextureView can draw outside its layout and cover the toolbar.
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().background(Color.Black)) {
            AndroidView(
                factory = { context -> DesktopCanvas(context, controller).also { canvas = it } },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.dispose() },
                update = { view ->
                    view.modifiers = modifiers
                    view.clearModifiers = { modifiers = 0 }
                    view.onMouse = { if (!external && mode == DesktopMouseMode.AUTO) { external = true; mouse = false } }
                    view.update(state)
                },
            )
            if (!controller.picture) {
                Column(Modifier.fillMaxSize().background(Color.Black),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    val message = if (switching != null) stringResource(R.string.desktop_switching, switching + 1)
                        else stringResource(controller.status)
                    Text(message, color = Color.White, modifier = Modifier.padding(12.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    })
                    TextButton(onClick = controller::cancel) { Text(stringResource(R.string.action_cancel)) }
                }
            } else {
                if (controller.showStats) {
                    val monitor = state?.displays?.getOrNull(state.display)
                    val size = monitor?.let { "${it.width} × ${it.height}" }.orEmpty()
                    val route = desktopRoute(controller)
                    Text("$route · $size\n${controller.stats}", color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(6.dp).background(Color.Black.copy(alpha = 0.7f),
                            RoundedCornerShape(8.dp)).padding(8.dp))
                }
                if (control && state != null) {
                    if (!inlineTools) Controls(Modifier.align(AbsoluteAlignment.BottomRight).onSizeChanged { dock = it })
                    if (mouse && mouseFits) canvas?.let {
                        FloatingMouse(it, state.epoch, if (inlineTools) IntSize.Zero else dock)
                    }
                }
                controller.error?.let {
                    Text(stringResource(it), color = Color.White,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (control) 72.dp else 8.dp)
                            .background(Color.Black.copy(alpha = 0.86f), RoundedCornerShape(8.dp))
                            .padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
        if (showKeys && !inlineTools) Shortcuts()
    }
}

@Composable
private fun DesktopDisplays(state: DesktopEvent.State, enabled: Boolean, select: (Int) -> Unit) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    val label = stringResource(R.string.desktop_switch_display, state.display + 1)
    Box {
        TextButton(
            onClick = { expanded = true }, enabled = enabled,
            contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = label },
        ) {
            Icon(Icons.Outlined.DesktopWindows, null, modifier = Modifier.size(20.dp))
            Text((state.display + 1).toString(), Modifier.padding(start = 6.dp).clearAndSetSemantics {})
            Icon(Icons.Outlined.ExpandMore, null, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            state.displays.forEach { monitor ->
                val active = state.display == monitor.index
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_display, monitor.index + 1, monitor.width, monitor.height)) },
                    trailingIcon = { if (active) Icon(Icons.Outlined.Check, null) },
                    enabled = enabled && !active,
                    onClick = { expanded = false; select(monitor.index) },
                )
            }
        }
    }
}

@Composable
private fun DesktopControls(
    mouse: Boolean?, keyboard: Boolean, toggleMouse: () -> Unit, toggleKeyboard: () -> Unit, modifier: Modifier,
    inline: Boolean,
) {
    // The dock floats over arbitrary desktop colors. Each icon keeps a full
    // touch target, with a smaller filled circle indicating the active tool.
    Surface(
        modifier = if (inline) modifier else modifier.padding(12.dp), shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
        shadowElevation = if (inline) 0.dp else 6.dp,
    ) {
        Row(Modifier.padding(horizontal = 2.dp)) {
            @Composable
            fun Tool(active: Boolean, action: () -> Unit, icon: ImageVector, label: Int) {
                IconToggleButton(checked = active, onCheckedChange = { action() }) {
                    val scheme = MaterialTheme.colorScheme
                    Box(Modifier.size(36.dp).background(if (active) scheme.primary else Color.Transparent,
                        CircleShape), contentAlignment = Alignment.Center) {
                        Icon(icon, stringResource(label), tint = if (active) scheme.onPrimary else scheme.onSurface,
                            modifier = Modifier.size(22.dp))
                    }
                }
            }
            if (mouse != null) Tool(mouse, toggleMouse, Icons.Outlined.Mouse, R.string.desktop_mouse)
            Tool(keyboard, toggleKeyboard, Icons.Outlined.Keyboard, R.string.desktop_keyboard)
        }
    }
}

/** Only a visible, explicitly opened connection panel requests path information. */
@Composable
private fun desktopRoute(controller: DesktopController): String {
    val target = controller.target
    if (target.transport == SshTransport.DIRECT) return stringResource(R.string.desktop_direct)
    var path by remember(controller) { mutableStateOf<TailnetConnectionPath?>(null) }
    val visible = controller.resumedAndVisible
    LaunchedEffect(controller, visible) {
        if (target.savedHost || !visible) return@LaunchedEffect
        while (target.live(controller.app)) {
            path = try {
                val result = controller.app.tailnetBackend.ping(target.address)
                result.path.takeIf { result.failure == null && target.live(controller.app) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            delay(5_000)
        }
    }
    return stringResource(when (path) {
        TailnetConnectionPath.DIRECT -> R.string.connection_direct
        TailnetConnectionPath.PEER_RELAY -> R.string.connection_peer_relay
        TailnetConnectionPath.DERP_RELAY -> R.string.connection_derp_relay
        null -> R.string.desktop_tailnet
    })
}
