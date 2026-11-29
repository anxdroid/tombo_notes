package com.anxdroid.tombonotes.ui.common

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anxdroid.tombonotes.core.geo.TileMap
import java.util.Locale

fun formatCoords(lat: Double, lon: Double) = String.format(Locale.US, "%.5f, %.5f", lat, lon)

/** Mappa nel testo della nota: anteprima fissa col puntatore, tocco = mappa grande in una finestra. */
@Composable
fun PlaceBlock(lat: Double, lon: Double, label: String, editable: Boolean, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    Surface(tonalElevation = 2.dp, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column {
            Box(Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)).clickable { open = true }) {
                TileMap(lat, lon, zoom = 16, modifier = Modifier.fillMaxSize())
            }
            Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    Text(label.ifBlank { "Posizione" }, style = MaterialTheme.typography.titleSmall)
                    Text(formatCoords(lat, lon), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                }
                if (editable) Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Opzioni posizione") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Elimina posizione") }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                            onClick = { menu = false; onDelete() })
                    }
                }
            }
        }
    }
    if (open) PlaceDialog(lat, lon, label, onDismiss = { open = false })
}

/** Finestra con la mappa grande: trascinamento, zoom e apertura nell'app Mappe di sistema. */
@Composable
fun PlaceDialog(lat: Double, lon: Double, label: String, onDismiss: () -> Unit) {
    var zoom by remember { mutableIntStateOf(16) }
    val context = LocalContext.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().padding(12.dp), shape = RoundedCornerShape(20.dp)) {
            Column {
                Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(label.ifBlank { "Posizione" }, style = MaterialTheme.typography.titleMedium)
                        Text(formatCoords(lat, lon), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Chiudi") }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    TileMap(lat, lon, zoom, Modifier.fillMaxSize(), interactive = true)
                    Column(Modifier.align(Alignment.CenterEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(shape = RoundedCornerShape(12.dp), tonalElevation = 4.dp, shadowElevation = 2.dp) {
                            IconButton(onClick = { zoom = (zoom + 1).coerceAtMost(19) }) { Icon(Icons.Default.Add, "Avvicina") }
                        }
                        Surface(shape = RoundedCornerShape(12.dp), tonalElevation = 4.dp, shadowElevation = 2.dp) {
                            IconButton(onClick = { zoom = (zoom - 1).coerceAtLeast(3) }) { Icon(Icons.Default.Remove, "Allontana") }
                        }
                    }
                    Text("© OpenStreetMap", style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.align(Alignment.BottomStart).padding(6.dp))
                }
                TextButton(onClick = {
                    val uri = android.net.Uri.parse("geo:0,0?q=${lat},${lon}(${android.net.Uri.encode(label.ifBlank { "Posizione" })})")
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null); Text("  Apri nell'app Mappe")
                }
            }
        }
    }
}
