package com.cart3r.bubbleasmr.ui

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.Locale

/** UI-only panel. The parent owns the audio session and its lifecycle. */
data class CustomSong8DPanelState(
    val trackName: String? = null,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val isPreparing: Boolean = false,
    val isPrepared: Boolean = false,
    val isPlaying: Boolean = false,
    val isComplete: Boolean = false,
    val stereoAvailable: Boolean = true,
    val errorMessage: String? = null
)

@Composable
fun CustomSong8DPanel(
    state: CustomSong8DPanelState,
    onSongSelected: (Uri, String) -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
                    }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Selected audio"
            onSongSelected(uri, name)
        }
    }

    val duration = state.durationMs.coerceAtLeast(0L)
    val actualProgress = if (duration > 0L) (state.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    var dragProgress by remember { mutableFloatStateOf(actualProgress) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(actualProgress, dragging) {
        if (!dragging) dragProgress = actualProgress
    }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Play Your Own Song in 8D", style = MaterialTheme.typography.titleMedium)
            Text(
                "Choose an audio file and hear it move around you in real time. Your song is not converted or exported. The built-in salsa journey resumes where it paused when you stop this track.",
                style = MaterialTheme.typography.bodyMedium
            )
            OutlinedButton(
                onClick = { picker.launch(arrayOf("audio/*")) },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (state.trackName == null) "Choose a song" else "Choose a different song") }

            state.trackName?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (state.isPreparing) Text("Preparing audio…", style = MaterialTheme.typography.bodySmall)
            if (!state.stereoAvailable) {
                Text("Connect stereo headphones to hear the 8D movement.", style = MaterialTheme.typography.bodySmall)
            }
            if (state.errorMessage != null) {
                Text(state.errorMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            if (state.trackName != null && duration > 0L) {
                Slider(
                    value = dragProgress,
                    onValueChange = {
                        dragging = true
                        dragProgress = it
                    },
                    onValueChangeFinished = {
                        onSeek((dragProgress * duration).toLong())
                        dragging = false
                    },
                    enabled = state.isPrepared || state.isPlaying || state.isComplete
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatTime(if (dragging) (dragProgress * duration).toLong() else state.positionMs), style = MaterialTheme.typography.labelSmall)
                    Text(formatTime(duration), style = MaterialTheme.typography.labelSmall)
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = if (state.isPlaying) onPause else onPlay,
                    enabled = state.stereoAvailable && (state.isPrepared || state.isPlaying || state.isComplete),
                    modifier = Modifier.weight(1f)
                ) { Text(if (state.isPlaying) "Pause" else if (state.isComplete) "Replay in 8D" else "Play in 8D") }
                OutlinedButton(
                    onClick = onStop,
                    enabled = state.trackName != null,
                    modifier = Modifier.weight(1f)
                ) { Text("Stop") }
            }
        }
    }
}

private fun formatTime(milliseconds: Long): String {
    val seconds = (milliseconds.coerceAtLeast(0L) / 1_000L)
    return String.format(Locale.US, "%d:%02d", seconds / 60L, seconds % 60L)
}
