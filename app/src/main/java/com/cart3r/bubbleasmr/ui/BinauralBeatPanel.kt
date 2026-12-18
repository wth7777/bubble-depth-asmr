package com.cart3r.bubbleasmr.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cart3r.bubbleasmr.audio.BinauralBeatPresets
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val BinauralGold = Color(0xFFD9BD83)
private val BinauralMist = Color(0xFFB9D0D4)
private val BinauralPanel = Color(0xFF142B3C)
private val BinauralMuted = Color(0xFF8FA8B5)

/** Small top-centre lamp glow used by Stillwater's selected/tappable controls. */
private fun Modifier.binauralLamp(tint: Color, active: Boolean = true): Modifier = drawBehind {
    if (active) {
        val radius = size.width * 0.30f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(tint.copy(alpha = 0.23f), tint.copy(alpha = 0.08f), Color.Transparent),
                center = Offset(size.width * 0.5f, 0f),
                radius = radius
            ),
            radius = radius,
            center = Offset(size.width * 0.5f, 0f)
        )
    }
}

/**
 * Presentation-only Binaural Beats controls for the Sound Settings screen.
 * The parent owns and persists all values and connects callbacks to AsmrAudioEngine.
 * Availability must be determined by the audio engine's current route policy;
 * this panel does not guess whether an output route is stereo.
 */
@Composable
fun BinauralBeatPanel(
    enabled: Boolean,
    selectedPresetId: String,
    customMode: Boolean,
    carrierHz: Float,
    beatHz: Float,
    volume: Float,
    stereoAvailable: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onPresetSelected: (BinauralBeatPresets.Preset) -> Unit,
    onCustomModeChange: (Boolean) -> Unit,
    onCarrierChange: (Float) -> Unit,
    onBeatChange: (Float) -> Unit,
    onVolumeChange: (Float) -> Unit,
    onChannelTest: (Int) -> Unit,
    onTestClick: () -> Unit,
    onSliderPreview: (Float, Boolean) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val selectedPreset = BinauralBeatPresets.all.firstOrNull { it.id == selectedPresetId }
        ?: BinauralBeatPresets.default
    val effectiveCarrier = if (customMode) carrierHz else selectedPreset.carrierHz.toFloat()
    val effectiveBeat = if (customMode) beatHz else selectedPreset.beatHz.toFloat()
    val leftHz = effectiveCarrier - effectiveBeat / 2f
    val rightHz = effectiveCarrier + effectiveBeat / 2f
    val testScope = rememberCoroutineScope()
    var channelTestRunning by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth().background(BinauralPanel, RoundedCornerShape(20.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("BINAURAL BEATS", color = BinauralGold, fontSize = 12.sp, letterSpacing = 1.8.sp, fontWeight = FontWeight.SemiBold)
                Text("A separate tone in each ear", color = BinauralMist, style = MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = enabled,
                onCheckedChange = onEnabledChange,
                enabled = stereoAvailable,
                modifier = Modifier.binauralLamp(BinauralGold, enabled)
            )
        }

        if (!stereoAvailable) {
            Column(
                Modifier.fillMaxWidth().background(Color(0xFF3B3030), RoundedCornerShape(12.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("STEREO OUTPUT UNAVAILABLE", color = Color(0xFFFFD7B8), fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
                Text("Binaural beats need separate left and right headphone channels. Change to a stereo output route to use this feature.", color = Color(0xFFE8D9D0), style = MaterialTheme.typography.bodySmall)
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FrequencyReadout("LEFT EAR", leftHz, modifier = Modifier.weight(1f))
            FrequencyReadout("RIGHT EAR", rightHz, modifier = Modifier.weight(1f))
            FrequencyReadout("BEAT", effectiveBeat, modifier = Modifier.weight(1f))
        }

        Text("FREQUENCY FAMILY", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                BinauralBeatPresets.Band.DELTA,
                BinauralBeatPresets.Band.THETA,
                BinauralBeatPresets.Band.ALPHA,
                BinauralBeatPresets.Band.BETA
            ).forEach { band ->
                BinauralChoiceChip(
                    label = band.displayName,
                    selected = !customMode && selectedPreset.band == band,
                    fontSize = 11,
                    onClick = {
                        BinauralBeatPresets.all.firstOrNull { it.band == band }?.let(onPresetSelected)
                    }
                )
            }
        }

        Text("PRESETS", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold)
        val visiblePresets = if (customMode) emptyList() else BinauralBeatPresets.all.filter { it.band == selectedPreset.band }
        visiblePresets.chunked(3).forEach { line ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                line.forEach { preset ->
                    BinauralChoiceChip(
                        label = preset.name.removePrefix(preset.band.displayName).trim().ifBlank { "${preset.beatHz} Hz" },
                        selected = selectedPresetId == preset.id,
                        modifier = Modifier.weight(1f),
                        onClick = { onPresetSelected(preset) }
                    )
                }
                repeat(3 - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("CUSTOM FREQUENCIES", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Switch(
                checked = customMode,
                onCheckedChange = onCustomModeChange,
                modifier = Modifier.binauralLamp(BinauralGold, customMode)
            )
        }
        if (customMode) {
            Text("Carrier frequency · ${formatHz(effectiveCarrier.toDouble())}", color = BinauralMist, style = MaterialTheme.typography.bodySmall)
            BinauralPreviewSlider(
                value = carrierHz.coerceIn(100f, 600f),
                valueRange = 100f..600f,
                steps = 499,
                previewLevel = { ((it - 100f) / 500f).coerceIn(0f, 1f) },
                onValueChange = onCarrierChange,
                onPreview = onSliderPreview
            )
            Text("Lower carrier presets near 220 Hz are available in the Theta preset list.", color = BinauralMuted, style = MaterialTheme.typography.labelSmall)
            Text("Beat frequency · ${formatHz(effectiveBeat.toDouble())}", color = BinauralMist, style = MaterialTheme.typography.bodySmall)
            BinauralPreviewSlider(
                value = beatHz.coerceIn(0.5f, 30f),
                valueRange = 0.5f..30f,
                steps = 294,
                previewLevel = { ((it - 0.5f) / 29.5f).coerceIn(0f, 1f) },
                onValueChange = onBeatChange,
                onPreview = onSliderPreview
            )
            Text("Keep the beat below 30 Hz for this initial implementation. Both ear frequencies remain above zero.", color = BinauralMuted, style = MaterialTheme.typography.labelSmall)
        }

        Text("BINAURAL VOLUME · ${(volume.coerceIn(0f, 0.15f) / 0.15f * 100).toInt()}%", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold)
        BinauralPreviewSlider(
            value = volume.coerceIn(0f, 0.15f),
            valueRange = 0f..0.15f,
            previewLevel = { (it / 0.15f).coerceIn(0f, 1f) },
            onValueChange = onVolumeChange,
            onPreview = onSliderPreview
        )
        Text("CHANNEL CHECK", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold)
        val channelTestInteraction = remember { MutableInteractionSource() }
        val channelTestPressed by channelTestInteraction.collectIsPressedAsState()
        val channelTestScale by animateFloatAsState(
            targetValue = if (channelTestPressed) 0.97f else 1f,
            label = "binauralTestPress"
        )
        Button(
            interactionSource = channelTestInteraction,
            onClick = {
                onTestClick()
                if (!channelTestRunning) {
                    channelTestRunning = true
                    testScope.launch {
                        try {
                            onChannelTest(1)
                            delay(700L)
                            onChannelTest(2)
                            delay(700L)
                        } finally {
                            onChannelTest(0)
                            channelTestRunning = false
                        }
                    }
                }
            },
            enabled = stereoAvailable && !channelTestRunning,
            modifier = Modifier.fillMaxWidth()
                .graphicsLayer { scaleX = channelTestScale; scaleY = channelTestScale }
                .binauralLamp(BinauralGold, channelTestRunning || channelTestPressed)
        ) {
            Text(if (channelTestRunning) "LEFT  →  RIGHT" else "TEST LEFT THEN RIGHT")
        }
        Text("You should hear a brief 440 Hz tone in the left ear, then the right ear. Mute other sounds for a clear check. If both sides sound identical, check the headphone connection and Android mono-audio setting.", color = BinauralMuted, style = MaterialTheme.typography.labelSmall)
        Text("You may not hear two separate pitches at once: each ear receives one steady carrier tone, while the brain perceives the small left/right difference as the beat.", color = BinauralMist, style = MaterialTheme.typography.bodySmall)
        Text("Tone generator only — it does not start built-in music or request exclusive audio focus. Other-app music may continue when Android allows simultaneous playback.", color = BinauralMuted, style = MaterialTheme.typography.labelSmall)
        Text("Use stereo headphones. The displayed beat is the frequency difference between the two ears; it is not a guaranteed medical or sleep effect.", color = BinauralMuted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun BinauralChoiceChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    fontSize: Int = 10,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.965f else 1f,
        label = "binauralChoicePress"
    )
    FilterChip(
        selected = selected,
        onClick = onClick,
        interactionSource = interaction,
        modifier = modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .binauralLamp(BinauralGold, selected || pressed),
        label = { Text(label, fontSize = fontSize.sp, maxLines = 1) }
    )
}

@Composable
private fun BinauralPreviewSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    previewLevel: (Float) -> Float,
    onValueChange: (Float) -> Unit,
    onPreview: (Float, Boolean) -> Unit,
    steps: Int = 0
) {
    val interaction = remember { MutableInteractionSource() }
    val dragging by interaction.collectIsDraggedAsState()
    LaunchedEffect(dragging, value) {
        onPreview(if (dragging) previewLevel(value) else 0f, dragging)
    }
    DisposableEffect(Unit) {
        onDispose { onPreview(0f, false) }
    }
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        steps = steps,
        interactionSource = interaction,
        modifier = Modifier.binauralLamp(BinauralGold, dragging),
        colors = androidx.compose.material3.SliderDefaults.colors(
            thumbColor = if (dragging) BinauralGold else BinauralMist,
            activeTrackColor = if (dragging) BinauralGold else BinauralMist,
            inactiveTrackColor = Color(0x557C9BA7)
        )
    )
}

@Composable
private fun FrequencyReadout(label: String, frequency: Float, modifier: Modifier = Modifier, suffix: String = "Hz") {
    Column(
        modifier = modifier.background(Color(0xFF0D2030), RoundedCornerShape(11.dp)).padding(vertical = 10.dp, horizontal = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(label, color = BinauralMuted, fontSize = 8.sp, letterSpacing = 0.8.sp, maxLines = 1)
        Text("${formatHz(frequency.toDouble())} $suffix", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

private fun formatHz(value: Double): String = String.format(Locale.US, "%.2f", value)
