// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.R
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first

/** Give the scrollable body weight(1f, fill = false) and place NovaSheetActions after it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NovaPickerSheet(
    onDismiss: () -> Unit,
    statusBarBackground: Color? = null,
    allowMedium: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val density = LocalDensity.current
    val height = with(density) { windowHeight.toDp() }
    val compact = height < 420.dp
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = height < 760.dp * density.fontScale)
    // Keep the same modal and drag state when discovery, a pin or a section switch changes the count.
    // A short section can be just taller than half the display. Reveal it in full on entry.
    LaunchedEffect(sheet, allowMedium) {
        if (!allowMedium && snapshotFlow { sheet.targetValue }.first { it != SheetValue.Hidden } == SheetValue.PartiallyExpanded) {
            sheet.expand()
        }
    }
    val background = NovaTheme.colors.backgroundPrimary
    val backdrop = statusBarBackground ?: background
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.statusBarsPadding(),
        sheetState = sheet,
        containerColor = background,
        contentColor = NovaTheme.colors.textPrimary,
        dragHandle = if (compact) null else ({ BottomSheetDefaults.DragHandle() }),
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = backdrop.luminance() >= .5f,
            isAppearanceLightNavigationBars = background.luminance() >= .5f,
        ),
    ) {
        Column(Modifier.fillMaxWidth().layout { measurable, constraints ->
            // A medium detent only exposes part of the surface. Size the list and footer
            // in that viewport, retaining the larger drag anchor only when content fills it.
            // During entry/dismissal the surface slides as a unit below the medium detent.
            val offset = if (sheet.hasPartiallyExpandedState) {
                sheet.requireOffset().roundToInt().coerceIn(0, windowHeight / 2)
            } else 0
            val available = (constraints.maxHeight - offset).coerceAtLeast(0)
            // One extra pixel distinguishes an exact fit at the expanded anchor from overflow.
            // Without this distinction a wrapped list can oscillate between its own height and full height.
            val limit = minOf(available + 1, constraints.maxHeight)
            val child = measurable.measure(constraints.copy(minHeight = 0, maxHeight = limit))
            val surfaceHeight = if (child.height > available) constraints.maxHeight else child.height
            layout(child.width, surfaceHeight) { child.placeRelative(0, 0) }
        }) {
            content()
        }
    }
}

@Composable
internal fun NovaPickerHeader(
    title: String, hostName: String?, onDismiss: () -> Unit, dismissLabel: Int,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val compact = with(LocalDensity.current) { windowHeight.toDp() < 420.dp }
    Row(
        Modifier.fillMaxWidth().padding(
            start = NovaSpacing.screenMargin,
            end = NovaSpacing.sm,
            top = if (compact) NovaSpacing.xs else 0.dp,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                Modifier.semantics { heading() },
                style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                maxLines = if (compact) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!hostName.isNullOrBlank()) {
                Text(
                    hostName, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    color = NovaTheme.colors.textSecondary, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                )
            }
        }
        actions()
        IconButton(onClick = onDismiss) {
            Icon(NovaIcons.Close, stringResource(dismissLabel), Modifier.size(20.dp), tint = NovaTheme.colors.textSecondary)
        }
    }
}

/** Keep the connection form compact while exposing the full local-day policy on demand. */
@Composable
internal fun NovaVisitSummary(
    summary: String, exhausted: Boolean, details: String, explanation: String, day: Long,
) {
    var showDetails by rememberSaveable { mutableStateOf(false) }
    Row(
        Modifier.padding(horizontal = NovaSpacing.sm)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClickLabel = details) { showDetails = true }
            .heightIn(min = NovaSizes.minimumTouchTarget)
            .padding(horizontal = NovaSpacing.sm),
        horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            summary, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
            color = if (exhausted) NovaTheme.colors.textPrimary else NovaTheme.colors.textSecondary,
        )
        Icon(NovaIcons.Info, null, Modifier.size(18.dp), tint = NovaTheme.colors.primary)
    }
    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text(details) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(NovaSpacing.md)) {
                    Text(explanation)
                    Text(stringResource(R.string.pro_herdr_reset, LocalDate.ofEpochDay(day + 1).toString()))
                }
            },
            confirmButton = {
                TextButton(onClick = { showDetails = false }) { Text(stringResource(R.string.action_done)) }
            },
        )
    }
}
