// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.outlined.East
import androidx.compose.material.icons.outlined.KeyboardCommandKey
import androidx.compose.material.icons.outlined.KeyboardOptionKey
import androidx.compose.material.icons.outlined.North
import androidx.compose.material.icons.outlined.South
import androidx.compose.material.icons.outlined.West
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.ui.NovaSizes
import cc.galaxnet.novascale.ui.NovaTheme

internal enum class DesktopKeyboardLayout(@StringRes val alt: Int, @StringRes val meta: Int) {
    Apple(R.string.desktop_key_option, R.string.desktop_key_command),
    Windows(R.string.desktop_key_alt, R.string.desktop_key_windows),
    Other(R.string.desktop_key_alt, R.string.desktop_key_super);

    companion object {
        fun forHost(platform: String): DesktopKeyboardLayout {
            val os = platform.trim().lowercase()
            return when {
                os.startsWith("mac") || os.startsWith("darwin") || os == "ios" || os == "ipados" -> Apple
                os.startsWith("windows") || os == "win32" || os == "win64" -> Windows
                else -> Other
            }
        }
    }
}

/** The key channel accepts named controls and one printable ASCII key.
 *  Legacy Shift-only text is already translated when it reaches the host. */
internal inline fun desktopImeCommit(
    text: String,
    modifiers: Int,
    key: (String, Int) -> Unit,
    input: (String) -> Unit,
) {
    when {
        text.isEmpty() -> Unit
        text == "\n" || text == "\r" || text == "\r\n" -> key("Enter", modifiers)
        text == "\t" -> key("Tab", modifiers)
        text == " " && modifiers != 0 -> key("Space", modifiers)
        modifiers == 4 && text.codePointCount(0, text.length) == 1 -> input(text.uppercase())
        modifiers != 0 && text.length == 1 && text[0] in '!'..'~' -> key(text, modifiers)
        else -> input(text)
    }
}

/** The modifier bits are the DesktopNative protocol's Ctrl, Alt, Shift and Meta on every host. */
@Composable
internal fun DesktopKeyboard(
    platform: String,
    modifiers: Int,
    onModifiersChange: (Int) -> Unit,
    onKey: (String) -> Unit,
) {
    val layout = remember(platform) { DesktopKeyboardLayout.forHost(platform) }
    val meta = when (layout) {
        DesktopKeyboardLayout.Apple -> Icons.Outlined.KeyboardCommandKey
        DesktopKeyboardLayout.Windows -> ImageVector.vectorResource(R.drawable.ic_platform_windows)
        DesktopKeyboardLayout.Other -> null
    }
    val option = if (layout == DesktopKeyboardLayout.Apple) Icons.Outlined.KeyboardOptionKey else null
    BoxWithConstraints(Modifier.fillMaxWidth().background(NovaTheme.colors.backgroundSecondary)) {
        // Keep a single row above the IME. Each label can grow beyond the compact
        // minimum at larger system font scales and the row will scroll.
        val width = ((maxWidth - 24.dp) / 12).coerceIn(32.dp, NovaSizes.minimumTouchTarget)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DesktopKey(width, R.string.desktop_key_escape, "Esc") { onKey("Escape") }
            DesktopKey(width, R.string.desktop_key_tab, "Tab") { onKey("Tab") }
            KeyDivider()
            DesktopKey(width, R.string.desktop_key_control, "Ctl", armed = modifiers and 1 != 0) {
                onModifiersChange(modifiers xor 1)
            }
            DesktopKey(width, layout.alt, "Alt", icon = option, armed = modifiers and 2 != 0) {
                onModifiersChange(modifiers xor 2)
            }
            DesktopKey(width, R.string.terminal_shift, icon = ImageVector.vectorResource(R.drawable.ic_terminal_shift),
                armed = modifiers and 4 != 0) { onModifiersChange(modifiers xor 4) }
            DesktopKey(width, layout.meta, "Super", icon = meta, armed = modifiers and 8 != 0,
                onLongClick = { onModifiersChange(0); onKey("Meta") }) { onModifiersChange(modifiers xor 8) }
            KeyDivider()
            DesktopKey(width, R.string.terminal_arrow_left, icon = Icons.Outlined.West) { onKey("ArrowLeft") }
            DesktopKey(width, R.string.terminal_arrow_down, icon = Icons.Outlined.South) { onKey("ArrowDown") }
            DesktopKey(width, R.string.terminal_arrow_up, icon = Icons.Outlined.North) { onKey("ArrowUp") }
            DesktopKey(width, R.string.terminal_arrow_right, icon = Icons.Outlined.East) { onKey("ArrowRight") }
            KeyDivider()
            DesktopKey(width, R.string.desktop_key_delete, "Del") { onKey("Delete") }
            DesktopKey(width, R.string.desktop_key_enter, icon = Icons.AutoMirrored.Outlined.KeyboardReturn) { onKey("Enter") }
        }
    }
}

@Composable
private fun KeyDivider() {
    Spacer(Modifier.padding(horizontal = 2.dp).size(1.dp, 18.dp).background(NovaTheme.colors.borderSubtle))
}

@Composable
private fun DesktopKey(
    width: Dp,
    @StringRes description: Int,
    label: String = "",
    icon: ImageVector? = null,
    armed: Boolean? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val name = stringResource(description)
    val colors = NovaTheme.colors
    val tint = if (armed == true) colors.backgroundSecondary else colors.textPrimary
    Box(
        Modifier.widthIn(min = width).heightIn(min = NovaSizes.minimumTouchTarget)
            .semantics(mergeDescendants = true) {
                contentDescription = name
                if (armed != null) selected = armed
            }
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                role = Role.Button, onClick = onClick, onLongClick = onLongClick,
                onLongClickLabel = if (onLongClick == null) null else stringResource(R.string.desktop_key_alone, name),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.padding(horizontal = 1.dp).widthIn(min = width - 2.dp).heightIn(min = 34.dp)
                .background(if (armed == true) colors.textPrimary else Color.Transparent, MaterialTheme.shapes.small)
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (icon != null) Icon(icon, null, Modifier.size(17.dp), tint = tint)
            else Text(label, Modifier.clearAndSetSemantics {}, color = tint, maxLines = 1,
                fontSize = 12.sp, lineHeight = 16.sp, fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium)
        }
    }
}
