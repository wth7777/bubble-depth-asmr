package com.cart3r.bubbleasmr

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val LrDeep = Color(0xFF102638)
private val LrPearl = Color(0xFFF4E8D2)
private val LrMist = Color(0xFFB9D0D4)
private val LrTeal = Color(0xFF78B9B7)

private fun Modifier.luminousTopCenterIllumination(tint: Color, enabled: Boolean = true): Modifier =
    drawBehind {
        if (enabled) {
            val radius = size.width * 0.34f
            val centerX = size.width * 0.5f
            val centerY = 0f
            val diameter = (radius * 2).roundToInt()
            // Draw a radial gradient circle using drawRect with radial gradient brush
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        tint.copy(alpha = 0.27f),
                        tint.copy(alpha = 0.10f),
                        Color.Transparent
                    ),
                    center = Offset(centerX, centerY),
                    radius = radius
                ),
                topLeft = Offset(centerX - radius, centerY - radius),
                size = androidx.compose.ui.geometry.Size((radius * 2).toFloat(), (radius * 2).toFloat())
            )
        }
    }

/**
 * Luminous Realms controls styled to match the established Bubble Drift controls.
 * The host owns persistence, audio click playback, and MediaProjection permission flow.
 */
@Composable
fun LuminousRealmControlPanel(
    audioSensitivity: Float,
    onAudioSensitivityChange: (Float) -> Unit,
    designIntervalSeconds: Float,
    onDesignIntervalChange: (Float) -> Unit,
    colorScheme: Int,
    onColorSchemeChange: (Int) -> Unit,
    reactToOtherApps: Boolean,
    onReactToOtherAppsChange: (Boolean) -> Unit,
    onStopExternalMusic: () -> Unit,
    neonDimensionsEnabled: Boolean = false,
    onNeonDimensionsChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    onUiClick: () -> Unit = {},
    onSensitivityPreview: (Float, Boolean) -> Unit = { _, _ -> },
    onIntervalPreview: (Float, Boolean) -> Unit = { _, _ -> }
) {
    val gain = audioSensitivity.coerceIn(0.12f, 6.00f)
    val sensitivityInteraction = remember { MutableInteractionSource() }
    val interval = designIntervalSeconds.coerceIn(8f, 30f)
    val intervalInteraction = remember { MutableInteractionSource() }
    val intervalDragging by intervalInteraction.collectIsDraggedAsState()
    LaunchedEffect(intervalDragging, interval) {
        val previewLevel = ((interval - 8f) / 22f).coerceIn(0f, 1f)
        onIntervalPreview(previewLevel, intervalDragging)
    }
    val sensitivityDragging by sensitivityInteraction.collectIsDraggedAsState()
    LaunchedEffect(sensitivityDragging, gain) {
        val previewLevel = ((gain - 0.12f) / (6.00f - 0.12f)).coerceIn(0f, 1f)
        onSensitivityPreview(if (sensitivityDragging) previewLevel else 0f, sensitivityDragging)
    }
    DisposableEffect(Unit) {
        onDispose { onSensitivityPreview(0f, false); onIntervalPreview(0f, false) }
    }
    val palettes = listOf(
        Triple("Cosmic Blue", Color(0xFF79A9F5), 0),
        Triple("Aurora Teal", Color(0xFF78D3C6), 1),
        Triple("Solar Ember", Color(0xFFE89B70), 2),
        Triple("Emerald Gold", Color(0xFFE6C66F), 3),
        Triple("Violet Nebula", Color(0xFFB79AFF), 4),
        Triple("Prismatic Infinity", Color(0xFFF1A7D8), 5),
        Triple("Tropical Flava", Color(0xFF00FFFF), 6)
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.linearGradient(
                    listOf(Color(0x553A6273), Color(0x33283F56), Color(0x222D405B))
                )
            )
            .border(1.dp, Color(0x447FC4C2), RoundedCornerShape(24.dp))
            .padding(16.dp)
            .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.75f)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                "AUDIO / FRACTAL SENSITIVITY",
                color = LrPearl,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.sp
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Response strength", color = LrMist, fontSize = 12.sp)
                Spacer(Modifier.weight(1f))
                Text(
                    "${(gain * 100f).roundToInt()}%  ·  ${"%.2f".format(gain)}×",
                    color = LrTeal,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Slider(
                value = gain,
                onValueChange = { onAudioSensitivityChange(it.coerceIn(0.12f, 6.00f)) },
                valueRange = 0.12f..6.00f,
                interactionSource = sensitivityInteraction,
                colors = SliderDefaults.colors(
                    thumbColor = LrPearl,
                    activeTrackColor = LrTeal,
                    inactiveTrackColor = Color(0x557C9BA7),
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent
                )
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("SUBTLE", color = LrMist.copy(alpha = 0.62f), fontSize = 8.sp, letterSpacing = 0.8.sp)
                Text("ORIGINAL", color = LrMist.copy(alpha = 0.62f), fontSize = 8.sp, letterSpacing = 0.8.sp)
                Text("BUMP", color = LrMist.copy(alpha = 0.62f), fontSize = 8.sp, letterSpacing = 0.8.sp)
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("DESIGN INTERVAL", color = LrPearl, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
                Spacer(Modifier.weight(1f))
                Text("${interval.roundToInt()} seconds", color = LrTeal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Slider(
                value = interval,
                onValueChange = { onDesignIntervalChange(it.coerceIn(8f, 30f)) },
                valueRange = 8f..30f,
                interactionSource = intervalInteraction,
                colors = SliderDefaults.colors(
                    thumbColor = LrPearl,
                    activeTrackColor = LrTeal,
                    inactiveTrackColor = Color(0x557C9BA7),
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent
                )
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("8 SEC", color = LrMist.copy(alpha = 0.62f), fontSize = 8.sp, letterSpacing = 0.8.sp)
                Text("30 SEC", color = LrMist.copy(alpha = 0.62f), fontSize = 8.sp, letterSpacing = 0.8.sp)
            }
        }

        Text(
            "COLOR PALETTES / VISUAL COLLECTIONS",
            color = LrPearl,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.sp
        )

        for (rowStart in palettes.indices step 2) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (index in rowStart until minOf(rowStart + 2, palettes.size)) {
                    val (name, tint, paletteIndex) = palettes[index]
                    LuminousPaletteButton(
                        label = name,
                        tint = tint,
                        selected = !neonDimensionsEnabled && colorScheme == paletteIndex,
                        modifier = Modifier.weight(1f)
                    ) {
                        onUiClick()
                        onNeonDimensionsChange(false)
                        onColorSchemeChange(paletteIndex)
                    }
                }
                if (rowStart + 1 >= palettes.size) {
                    // Neon is a visual collection selector and uses the same peer-button
                    // component, dimensions, radius, typography and selected treatment.
                    LuminousPaletteButton(
                        label = "Neon Dimensions",
                        tint = Color(0xFFA78BFA),
                        selected = neonDimensionsEnabled,
                        modifier = Modifier.weight(1f)
                    ) {
                        onUiClick()
                        onNeonDimensionsChange(true)
                    }
                }
            }
        }

        Text(
            "EXTERNAL APP AUDIO",
            color = LrPearl,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.sp
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LuminousActionButton(
                label = if (reactToOtherApps) "EXTERNAL AUDIO  ·  ON" else "EXTERNAL AUDIO  ·  OFF",
                tint = LrTeal,
                selected = reactToOtherApps,
                modifier = Modifier.weight(1.25f)
            ) {
                onUiClick()
                onReactToOtherAppsChange(!reactToOtherApps)
            }
        }
    }
}

@Composable
private fun LuminousPaletteButton(
    label: String,
    tint: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    LuminousButtonSurface(
        modifier = modifier.height(48.dp),
        tint = tint,
        selected = selected,
        radius = 14.dp,
        onClick = onClick
    ) {
        Text(
            label,
            color = if (selected) LrPearl else LrMist,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.15.sp,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
        Text(
            if (selected) "● SELECTED" else "TAP TO SELECT",
            color = if (selected) tint else LrMist.copy(alpha = 0.48f),
            fontSize = 7.sp,
            letterSpacing = 0.55.sp
        )
    }
}

@Composable
private fun LuminousActionButton(
    label: String,
    tint: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    LuminousButtonSurface(
        modifier = modifier.height(48.dp),
        tint = tint,
        selected = selected,
        radius = 15.dp,
        onClick = onClick
    ) {
        Text(
            label,
            color = if (selected) LrPearl else LrMist,
            fontSize = 8.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.35.sp,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
        Text(
            if (selected) "ACTIVE" else "",
            color = tint,
            fontSize = 7.sp,
            letterSpacing = 0.7.sp
        )
    }
}

@Composable
private fun LuminousButtonSurface(
    modifier: Modifier,
    tint: Color,
    selected: Boolean,
    radius: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.965f else 1f,
        label = "luminousButtonPress"
    )
    Column(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(radius))
            .background(
                if (selected) {
                    Brush.radialGradient(
                        colors = listOf(
                            tint.copy(alpha = 0.34f),
                            tint.copy(alpha = 0.16f),
                            Color(0x1B02070D)
                        ),
                        center = Offset.Zero,
                        radius = 260f
                    )
                } else {
                    Brush.radialGradient(listOf(Color(0x220E1B28), Color(0x1B02070D)))
                }
            )
            .border(
                BorderStroke(
                    1.dp,
                    if (selected) tint.copy(alpha = 0.82f) else Color(0x447FC4C2)
                ),
                RoundedCornerShape(radius)
            )
            .luminousTopCenterIllumination(tint, enabled = selected || pressed)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 5.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        content()
    }
}
