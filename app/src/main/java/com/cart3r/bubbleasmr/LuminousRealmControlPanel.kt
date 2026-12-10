package com.cart3r.bubbleasmr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Luminous Realms controls. The host screen owns/persists the selected values and connects the two audio actions to its existing analyzer/player lifecycle.
 * Sensitivity: 0=Low, 1=Balanced, 2=High.
 * Palette: 0=Cosmic Blue, 1=Aurora Teal, 2=Solar Ember, 3=Emerald Gold.
 */
@Composable
fun LuminousRealmControlPanel(
    audioSensitivity: Int,
    onAudioSensitivityChange: (Int) -> Unit,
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

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("AUDIO / FRACTAL SENSITIVITY", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Low", "Balanced", "High").forEachIndexed { index, label ->
                Button(
                    onClick = { onAudioSensitivityChange(index) },
                    modifier = Modifier.height(42.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (audioSensitivity == index) selected else idle,
                        contentColor = if (audioSensitivity == index) MaterialTheme.colorScheme.onPrimary else idleContent
                    ),
                    contentPadding = ButtonDefaults.ContentPadding
                ) { Text(label, maxLines = 1) }
            }
        }

        Text("COLOR SCHEME", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Cosmic", "Aurora", "Solar", "Emerald").forEachIndexed { index, label ->
                OutlinedButton(
                    onClick = { onColorSchemeChange(index) },
                    modifier = Modifier.height(42.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (colorScheme == index) selected.copy(alpha = 0.20f) else idle.copy(alpha = 0.35f),
                        contentColor = if (colorScheme == index) selected else idleContent
                    ),
                    contentPadding = ButtonDefaults.ContentPadding
                ) {
                    Text(label, maxLines = 1, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        // These two actions intentionally share identical sizing and layout so
        // they remain visually uniform regardless of label length.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onReactToOtherAppsChange(!reactToOtherApps) },
                modifier = Modifier
                    .height(48.dp)
                    .weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (reactToOtherApps) selected else idle,
                    contentColor = if (reactToOtherApps) MaterialTheme.colorScheme.onPrimary else idleContent
                )
            ) {
                Text(if (reactToOtherApps) "React to Other Apps: ON" else "React to Other Apps: OFF", textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
            }
            Button(
                onClick = onStopExternalMusic,
                modifier = Modifier
                    .height(48.dp)
                    .weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = idle, contentColor = idleContent)
            ) {
                Text("Stop External Music", textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
