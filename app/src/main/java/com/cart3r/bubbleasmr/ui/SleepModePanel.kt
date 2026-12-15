package com.cart3r.bubbleasmr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.ExperimentalFoundationApi

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
private val SleepGold = Color(0xFFD9BD83)
private val SleepMist = Color(0xFFB9D0D4)

/**
 * Presentation-only Sleep Mode sheet. It deliberately does not start services itself:
 * callers connect these callbacks to the existing StillwaterPlaybackService/session API.
 *
 * durationMinutes: 0 means unlimited playback. fadeSeconds is one of 30, 60, or 300;
 * callers should pass 0 fade for unlimited sessions and enforce that in the service too.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SleepModePanel(
    visible: Boolean,
    isPlaying: Boolean,
    isPaused: Boolean,
    remainingMillis: Long?,
    selectedDurationMinutes: Int,
    selectedFadeSeconds: Int,
    onDismiss: () -> Unit,
    onStart: (durationMinutes: Int, fadeSeconds: Int) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!visible) return

    val sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var duration by rememberSaveable { mutableIntStateOf(selectedDurationMinutes.coerceAtLeast(0)) }
    var fade by rememberSaveable { mutableIntStateOf(selectedFadeSeconds.coerceIn(30, 300)) }
    var customMinutes by rememberSaveable { mutableStateOf("") }
    var useCustom by rememberSaveable { mutableStateOf(false) }
    var validationError by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedDurationMinutes, selectedFadeSeconds) {
        duration = selectedDurationMinutes.coerceAtLeast(0)
        fade = selectedFadeSeconds.coerceIn(30, 300)
        useCustom = duration !in listOf(0, 15, 30, 45, 60, 90, 120)
        if (useCustom) customMinutes = duration.toString()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF102638),
        contentColor = Color(0xFFF4E8D2),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("SLEEP MODE", color = SleepGold, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
            Text(
                if (isPlaying) "Your Stillwater sounds can continue while the screen is off." else "Choose how long you would like Stillwater to play.",
                color = SleepMist,
                style = MaterialTheme.typography.bodyMedium
            )

            if (isPlaying && remainingMillis != null) {
                Text("TIME REMAINING", color = SleepMist, style = MaterialTheme.typography.labelMedium)
                Text(formatSleepRemaining(remainingMillis), color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Light)
            } else if (isPlaying) {
                Text("CONTINUOUS PLAYBACK · NO TIMER", color = SleepMist, style = MaterialTheme.typography.titleMedium)
            }

            Text("PLAYBACK DURATION", color = SleepGold, style = MaterialTheme.typography.labelLarge)
            val presets = listOf(0, 15, 30, 45, 60, 90, 120)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                presets.chunked(4).forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                        line.forEach { minutes ->
                            FilterChip(
                                selected = !useCustom && duration == minutes,
                                onClick = { duration = minutes; useCustom = false; validationError = null },
                                label = { Text(if (minutes == 0) "No timer" else "$minutes min") }
                            )
                        }
                    }
                }
            }
            FilterChip(
                selected = useCustom,
                onClick = { useCustom = true },
                label = { Text("Custom duration") }
            )
            if (useCustom) {
                OutlinedTextField(
                    value = customMinutes,
                    onValueChange = { value -> customMinutes = value.filter(Char::isDigit).take(3); validationError = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Minutes (1–720)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = validationError != null
                )
            }
            if (validationError != null) Text(validationError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

            Text("FINAL FADE", color = SleepGold, style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(30, 60, 300).forEach { seconds ->
                    FilterChip(
                        selected = fade == seconds,
                        onClick = { fade = seconds },
                        label = { Text(when (seconds) { 30 -> "30 sec"; 60 -> "1 min"; else -> "5 min" }) }
                    )
                }
            }
            Text("The fade lowers the complete Stillwater mix smoothly. Unlimited playback has no automatic fade.", color = SleepMist, style = MaterialTheme.typography.bodySmall)

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (isPlaying) {
                    if (isPaused) {
                        Button(onClick = onResume, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = SleepGold, contentColor = Color(0xFF091522))) { Text("Resume") }
                    } else {
                        Button(onClick = onPause, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = SleepGold, contentColor = Color(0xFF091522))) { Text("Pause") }
                    }
                    Button(onClick = onStop, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF593D43), contentColor = Color.White)) { Text("Stop") }
                } else {
                    Button(
                        onClick = {
                            val chosenDuration = if (useCustom) customMinutes.toIntOrNull() else duration
                            if (chosenDuration == null || chosenDuration !in 1..720 && chosenDuration != 0) {
                                validationError = "Enter a duration from 1 to 720 minutes."
                            } else {
                                validationError = null
                                onStart(chosenDuration, if (chosenDuration == 0) 0 else fade)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = SleepGold, contentColor = Color(0xFF091522))
                    ) { Text("Start Sleep Playback") }
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Close", color = SleepMist) }
            Spacer(Modifier.height(12.dp))
        }
    }
}

private fun formatSleepRemaining(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0L) + 999L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%02d:%02d".format(minutes, seconds)
}
