package com.cart3r.bubbleasmr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.weight
import androidx.compose.ui.unit.sp
import com.cart3r.bubbleasmr.audio.BinauralBeatPresets
import java.util.Locale

private val BinauralGold = Color(0xFFD9BD83)
private val BinauralMist = Color(0xFFB9D0D4)
private val BinauralPanel = Color(0xFF142B3C)
private val BinauralMuted = Color(0xFF8FA8B5)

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
    modifier: Modifier = Modifier
) {
    val selectedPreset = BinauralBeatPresets.all.firstOrNull { it.id == selectedPresetId }
        ?: BinauralBeatPresets.default
    val effectiveCarrier = if (customMode) carrierHz else selectedPreset.carrierHz.toFloat()
    val effectiveBeat = if (customMode) beatHz else selectedPreset.beatHz.toFloat()
    val leftHz = effectiveCarrier - effectiveBeat / 2f
    val rightHz = effectiveCarrier + effectiveBeat / 2f

    Column(
        modifier = modifier.fillMaxWidth().background(BinauralPanel, RoundedCornerShape(20.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("BINAURAL BEATS", color = BinauralGold, fontSize = 12.sp, letterSpacing = 1.8.sp, fontWeight = FontWeight.SemiBold)
                Text("A separate tone in each ear", color = BinauralMist, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = onEnabledChange, enabled = stereoAvailable)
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
                FilterChip(
                    selected = !customMode && selectedPreset.band == band,
                    onClick = {
                        onCustomModeChange(false)
                        BinauralBeatPresets.all.firstOrNull { it.band == band }?.let(onPresetSelected)
                    },
                    label = { Text(band.displayName, fontSize = 11.sp) }
                )
            }
        }

        Text("PRESETS", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold)
        val visiblePresets = if (customMode) emptyList() else BinauralBeatPresets.all.filter { it.band == selectedPreset.band }
        visiblePresets.chunked(3).forEach { line ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                line.forEach { preset ->
                    FilterChip(
                        modifier = Modifier.weight(1f),
                        selected = selectedPresetId == preset.id,
                        onClick = {
                            onCustomModeChange(false)
                            onPresetSelected(preset)
                        },
                        label = {
                            Text(
                                preset.name.removePrefix(preset.band.displayName).trim().ifBlank { "${preset.beatHz} Hz" },
                                fontSize = 10.sp,
                                maxLines = 1
                            )
                        }
                    )
                }
                repeat(3 - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("CUSTOM FREQUENCIES", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Switch(checked = customMode, onCheckedChange = onCustomModeChange)
        }
        if (customMode) {
            Text("Carrier frequency · ${formatHz(effectiveCarrier.toDouble())}", color = BinauralMist, style = MaterialTheme.typography.bodySmall)
            Slider(value = carrierHz.coerceIn(200f, 600f), onValueChange = onCarrierChange, valueRange = 200f..600f, steps = 399)
            Text("Beat frequency · ${formatHz(effectiveBeat.toDouble())}", color = BinauralMist, style = MaterialTheme.typography.bodySmall)
            Slider(value = beatHz.coerceIn(0.5f, 30f), onValueChange = onBeatChange, valueRange = 0.5f..30f, steps = 294)
            Text("Keep the beat below 30 Hz for this initial implementation. Both ear frequencies remain above zero.", color = BinauralMuted, style = MaterialTheme.typography.labelSmall)
        }

        Text("BINAURAL VOLUME · ${(volume.coerceIn(0f, 0.15f) / 0.15f * 100).toInt()}%", color = BinauralGold, fontSize = 10.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold)
        Slider(value = volume.coerceIn(0f, 0.15f), onValueChange = onVolumeChange, valueRange = 0f..0.15f)
        Text("Use stereo headphones. The displayed beat is the frequency difference between the two ears; it is not a guaranteed medical or sleep effect.", color = BinauralMuted, style = MaterialTheme.typography.labelSmall)
    }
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
