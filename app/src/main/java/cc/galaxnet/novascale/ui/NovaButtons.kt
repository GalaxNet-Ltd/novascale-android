// Copyright (C) 2026 NovaScale contributors; SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun NovaPrimaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    Button(onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary), content = content)
}

@Composable
fun NovaSecondaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    OutlinedButton(onClick, modifier.heightIn(min = 48.dp), enabled = enabled,
        shape = MaterialTheme.shapes.medium, content = content)
}

@Composable
fun NovaDestructiveButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    OutlinedButton(onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error), content = content)
}

internal enum class NovaSheetButtonStyle { Neutral, Tonal, Primary }

/** Fixed sheet footer. The sheet supplies the navigation inset and the list ends flush against this row. */
@Composable
internal fun NovaSheetActions(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = NovaSpacing.screenMargin, vertical = NovaSpacing.xs),
        horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** Raised sheet action with a 40 dp face and a 48 dp target for both touch and mouse input. */
@Composable
internal fun NovaSheetButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    style: NovaSheetButtonStyle = NovaSheetButtonStyle.Neutral,
    enabled: Boolean = true,
) = RaisedButton(label, icon, onClick, modifier, style, enabled, compact = true)

/** Standard-height alternative beside a primary action in a form or detail view. */
@Composable
internal fun NovaNeutralButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) = RaisedButton(label, null, onClick, modifier, NovaSheetButtonStyle.Neutral, enabled, compact = false)

@Composable
private fun RaisedButton(
    label: String,
    icon: ImageVector?,
    onClick: () -> Unit,
    modifier: Modifier,
    style: NovaSheetButtonStyle,
    enabled: Boolean,
    compact: Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val elevation by animateDpAsState(if (enabled && !pressed) 1.dp else 0.dp, label = "Raised button")
    val colors = when (style) {
        NovaSheetButtonStyle.Neutral -> ButtonDefaults.elevatedButtonColors(
            containerColor = if (scheme.surface.luminance() < .5f) scheme.surfaceContainerHigh else scheme.surface,
            contentColor = scheme.onSurface,
        )
        NovaSheetButtonStyle.Tonal -> ButtonDefaults.elevatedButtonColors(
            containerColor = scheme.primaryContainer, contentColor = scheme.onPrimaryContainer,
        )
        NovaSheetButtonStyle.Primary -> ButtonDefaults.elevatedButtonColors(
            containerColor = scheme.primary, contentColor = scheme.onPrimary,
        )
    }
    Surface(
        // The 4 dp strips stay clickable for a mouse as well as a finger. Keep them
        // when the label wraps so the visible gap above the button stays constant.
        modifier = modifier.clickable(
            enabled = enabled, role = Role.Button, onClick = onClick,
            interactionSource = interactions, indication = null,
        ).minimumInteractiveComponentSize().padding(vertical = if (compact) NovaSpacing.xs else 0.dp),
        shape = MaterialTheme.shapes.medium,
        color = if (enabled) colors.containerColor else colors.disabledContainerColor,
        contentColor = if (enabled) colors.contentColor else colors.disabledContentColor,
        shadowElevation = elevation,
        border = if (enabled && focused) {
            BorderStroke(2.dp, if (style == NovaSheetButtonStyle.Primary) scheme.onPrimary else scheme.primary)
        } else null,
    ) {
        Row(
            Modifier.indication(interactions, ripple())
                .defaultMinSize(
                    minWidth = ButtonDefaults.MinWidth,
                    minHeight = if (compact) ButtonDefaults.MinHeight else NovaSizes.minimumTouchTarget,
                )
                .padding(if (compact) PaddingValues(horizontal = NovaSpacing.rowSpacing, vertical = NovaSpacing.sm)
                    else ButtonDefaults.ContentPadding),
            horizontalArrangement = Arrangement.spacedBy(NovaSpacing.sm, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) Icon(
                icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize),
                tint = if (enabled && style == NovaSheetButtonStyle.Neutral) scheme.primary else LocalContentColor.current,
            )
            Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
        }
    }
}
