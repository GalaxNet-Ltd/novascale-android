// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import cc.galaxnet.novascale.ui.NovaSemanticColors

internal enum class TourFeature(val tint: Color, val shade: Color) {
    Hosts(Color(0xFF668DFF), Color(0xFF2443C5)),
    Shell(Color(0xFF1EB897), Color(0xFF006352)),
    Herdr(Color(0xFFB07AFF), Color(0xFF6236B1)),
    Desktop(Color(0xFF28B8ED), Color(0xFF005395)),
    Browser(Color(0xFFFFAD40), Color(0xFFA44310));

    fun ink(colors: NovaSemanticColors) = when (this) {
        Hosts -> colors.primary
        Shell -> colors.menuGreen
        Herdr -> colors.menuAppearance
        Desktop -> colors.statusInfo
        Browser -> colors.statusWarning
    }
}

private val mint = Color(0xFF53E8B2)
private val gold = Color(0xFFFFC66C)
private val ice = Color(0xFF93C9FF)
private val panel = Color(0xFF16223C)

// Decorative miniatures use a shared 240 × 132 viewport. All information is in the page text.
@Composable
internal fun TourIllustration(feature: TourFeature) {
    Box(Modifier.widthIn(max = 240.dp).fillMaxWidth().aspectRatio(240f / 132f)) {
        Canvas(Modifier.matchParentSize()) {
            scale(size.width / 240f, pivot = Offset.Zero) {
                window(feature)
                when (feature) {
                    TourFeature.Hosts, TourFeature.Shell -> terminal(feature)
                    TourFeature.Herdr -> workspaces()
                    TourFeature.Desktop -> monitor()
                    TourFeature.Browser -> dashboard()
                }
            }
        }
        val tile = RoundedCornerShape(16.dp)
        Box(Modifier.align(Alignment.BottomEnd).padding(end = 22.dp, bottom = 4.dp)
            .size(56.dp).shadow(8.dp, tile).background(Brush.linearGradient(listOf(feature.tint, feature.shade)), tile),
            contentAlignment = Alignment.Center) {
            if (feature == TourFeature.Hosts) {
                Icon(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(76.dp), tint = Color.White)
            } else {
                val icon = when (feature) {
                    TourFeature.Shell -> Icons.Outlined.FolderOpen
                    TourFeature.Herdr -> Icons.Outlined.Notifications
                    TourFeature.Desktop -> Icons.Outlined.Mouse
                    else -> Icons.Outlined.Language
                }
                Icon(icon, null, Modifier.size(32.dp), tint = Color.White)
            }
        }
    }
}

private fun DrawScope.block(x: Float, y: Float, w: Float, h: Float, color: Color, radius: Float = 3f) {
    drawRoundRect(color, Offset(x, y), Size(w, h), CornerRadius(radius))
}

private fun DrawScope.window(feature: TourFeature) {
    block(44f, 2f, 148f, 98f, feature.tint.copy(.42f), 14f)
    block(23f, 22f, 160f, 100f, feature.shade.copy(.12f), 14f)
    block(28f, 14f, 160f, 100f, panel, 12f)
    block(28f, 14f, 160f, 22f, Color(0xFF334362), 11f)
    block(28f, 25f, 160f, 10f, Color(0xFF334362), 0f)
    listOf(Color(0xFFFF868F), gold, mint).forEachIndexed { i, color ->
        drawCircle(color, 2.8f, Offset(41f + i * 10, 25f))
    }
    block(78f, 22f, 81f, 6f, Color.White.copy(.2f))
}

private fun DrawScope.terminal(feature: TourFeature) {
    fun prompt(y: Float) {
        drawLine(mint, Offset(43f, y - 5), Offset(49f, y), 3f, StrokeCap.Round)
        drawLine(mint, Offset(49f, y), Offset(43f, y + 5), 3f, StrokeCap.Round)
    }
    prompt(51f)
    block(58f, 48f, 25f, 6f, mint)
    block(89f, 48f, 46f, 6f, Color.White)
    if (feature == TourFeature.Hosts) {
        block(43f, 65f, 47f, 5f, ice)
        block(96f, 65f, 20f, 5f, gold)
        block(122f, 65f, 28f, 5f, ice)
        block(43f, 76f, 80f, 5f, ice.copy(.55f))
    } else {
        listOf(gold, ice, mint).forEachIndexed { i, color ->
            val x = 43f + 36 * i
            block(x, 66f, 26f, 15f, color)
            block(x, 63f, 12f, 7f, color)
        }
    }
    prompt(96f)
    block(58f, 90f, 7f, 12f, Color.White, 1f)
}

private fun DrawScope.workspaces() {
    block(36f, 42f, 44f, 65f, Color.White.copy(.09f), 6f)
    val purple = Color(0xFFBD9BFF)
    listOf(purple, mint, gold).forEachIndexed { i, color ->
        val y = 55f + 18 * i
        drawCircle(color, 3f, Offset(45f, y))
        block(53f, y - 2, 19f, 4f, Color.White.copy(.8f))
    }
    block(88f, 44f, 36f, 8f, purple)
    block(129f, 44f, 31f, 8f, Color.White.copy(.2f))
    block(88f, 62f, 53f, 5f, ice)
    block(96f, 74f, 44f, 5f, purple)
    block(96f, 86f, 31f, 5f, Color.White)
    block(88f, 98f, 14f, 5f, mint)
}

private fun DrawScope.monitor() {
    block(96f, 114f, 24f, 10f, Color(0xFF526385), 0f)
    block(74f, 123f, 68f, 5f, Color(0xFF334362))
    drawRoundRect(Brush.linearGradient(listOf(ice, Color(0xFF4D70D9)), Offset(40f, 45f), Offset(120f, 108f)),
        Offset(35f, 41f), Size(146f, 66f), CornerRadius(6f))
    block(46f, 50f, 66f, 46f, panel, 5f)
    block(53f, 59f, 36f, 4f, mint)
    block(53f, 69f, 46f, 4f, ice)
    block(53f, 79f, 12f, 4f, gold)
    block(120f, 50f, 50f, 46f, Color.White.copy(.93f), 5f)
    block(127f, 58f, 30f, 4f, TourFeature.Desktop.shade)
    block(127f, 68f, 20f, 4f, ice)
}

private fun DrawScope.dashboard() {
    listOf(20, 34, 26, 44, 35, 51, 58).forEachIndexed { i, height ->
        block(43f + i * 16, 98f - height, 10f, height.toFloat(), if (i < 4) ice else gold)
    }
    block(42f, 101f, 110f, 2f, Color.White.copy(.35f))
}
