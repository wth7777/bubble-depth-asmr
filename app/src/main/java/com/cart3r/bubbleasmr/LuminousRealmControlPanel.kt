package com.cart3r.bubbleasmr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Luminous Realms controls. The host owns persistence and connects the external
 * audio callback to the app's existing MediaProjection lifecycle.
 * Sensitivity range: 0.25x..2.50x; 1.00x preserves the original response.
 * Palette indices: 0 Cosmic Blue, 1 Aurora Teal, 2 Solar Ember, 3 Emerald Gold.
 */
@Composable
fun LuminousRealmControlPanel(
    audioSensitivity: Float,
    onAudioSensitivityChange: (Float) -> Unit,
    colorScheme: Int,
    onColorSchemeChange: (Int) -> Unit,
    reactToOtherApps: Boolean,
    onReactToOtherAppsChange: (Boolean) -> Unit,
    onStopExternalMusic: () -> Unit,
    modifier: Modifier = Modifier
) {
    val selected = MaterialTheme.colorScheme.primary
    val idle = MaterialTheme.colorScheme.surfaceVariant
    val idleContent = MaterialTheme.colorScheme.onSurfaceVariant
    val gain = audioSensitivity.coerceIn(0.25f, 2.50f)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text("AUDIO / FRACTAL SENSITIVITY", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Response strength", style = MaterialTheme.typography.bodyMedium)
            Text("${((gain * 100f).roundToInt())}%", style = MaterialTheme.typography.labelLarge, color = selected)
        }
        Slider(
            value = gain,
            onValueChange = { onAudioSensitivityChange(it.coerceIn(0.25f, 2.50f)) },
            valueRange = 0.25f..2.50f,
            onValueChangeFinished = { /* Host may persist the final value here. */ }
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Subtle", style = MaterialTheme.typography.labelSmall, color = idleContent)
            Text("Original", style = MaterialTheme.typography.labelSmall, color = idleContent)
            Text("Strong", style = MaterialTheme.typography.labelSmall, color = idleContent)
        }

        Text("COLOR PALETTE", style = MaterialTheme.typography.labelLarge)
        val palettes = listOf("Cosmic Blue", "Aurora Teal", "Solar Ember", "Emerald Gold")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (0..1).forEach { index ->
                OutlinedButton(
                    onClick = { onColorSchemeChange(index) },
                    modifier = Modifier.weight(1f).height(44.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (colorScheme == index) selected.copy(alpha = 0.22f) else idle.copy(alpha = 0.35f),
                        contentColor = if (colorScheme == index) selected else idleContent
                    )
                ) { Text(palettes[index], maxLines = 1, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (2..3).forEach { index ->
                OutlinedButton(
                    onClick = { onColorSchemeChange(index) },
                    modifier = Modifier.weight(1f).height(44.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (colorScheme == index) selected.copy(alpha = 0.22f) else idle.copy(alpha = 0.35f),
                        contentColor = if (colorScheme == index) selected else idleContent
                    )
                ) { Text(palettes[index], maxLines = 1, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium) }
            }
        }

        Text("EXTERNAL APP AUDIO", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onReactToOtherAppsChange(!reactToOtherApps) },
                modifier = Modifier.weight(1f).height(48.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (reactToOtherApps) selected else idle,
                    contentColor = if (reactToOtherApps) MaterialTheme.colorScheme.onPrimary else idleContent
                )
            ) {
                Text(if (reactToOtherApps) "React to Other Apps: ON" else "React to Other Apps: OFF", textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = onStopExternalMusic,
                modifier = Modifier.weight(1f).height(48.dp)
            ) { Text("Stop External Audio", textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium) }
        }
    }
}
