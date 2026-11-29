package com.anxdroid.tombonotes.ui.common

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anxdroid.tombonotes.core.ink.InkImage
import com.anxdroid.tombonotes.core.media.ClipPlayer

/**
 * Azione di un'icona del foglio: audio → finestra con riproduzione (parte da sola), posizione → mappa grande.
 * Con [marker] nullo non mostra nulla.
 */
@Composable
fun MarkerActionHost(marker: InkImage?, onDismiss: () -> Unit) {
    when (marker?.kind) {
        InkImage.KIND_PLACE -> PlaceDialog(marker.lat, marker.lon, marker.label, onDismiss)
        InkImage.KIND_AUDIO -> AudioMarkerDialog(marker, onDismiss)
        else -> Unit
    }
}

@Composable
private fun AudioMarkerDialog(marker: InkImage, onDismiss: () -> Unit) {
    var player by remember(marker.id) { mutableStateOf<android.media.MediaPlayer?>(null) }
    var playing by remember(marker.id) { mutableStateOf(false) }
    var position by remember(marker.id) { mutableIntStateOf(0) }
    var duration by remember(marker.id) { mutableIntStateOf(0) }
    var error by remember(marker.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(marker.id) {
        runCatching {
            ClipPlayer.prepare(marker.jpeg) { playing = false; position = 0 }.also { duration = it.duration; it.start() }
        }.onSuccess { player = it; playing = true }.onFailure { error = "Riproduzione non riuscita" }
    }
    DisposableEffect(marker.id) { onDispose { runCatching { player?.release() }; player = null } }
    LaunchedEffect(playing) { while (playing) { player?.let { position = it.currentPosition }; kotlinx.coroutines.delay(200) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nota audio") },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    val p = player ?: return@IconButton
                    if (p.isPlaying) { p.pause(); playing = false } else { p.start(); playing = true }
                }) { Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pausa" else "Riproduci") }
                if (error != null) Text(error!!)
                else LinearProgressIndicator(progress = { if (duration > 0) position.toFloat() / duration else 0f }, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                Text("%d:%02d".format(duration / 60000, (duration / 1000) % 60))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
}
