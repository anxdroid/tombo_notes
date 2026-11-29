package com.anxdroid.tombonotes.ui.editor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anxdroid.tombonotes.data.repository.HistoryFile
import com.anxdroid.tombonotes.data.repository.HistoryRepository
import com.anxdroid.tombonotes.data.repository.NoteVersion
import com.anxdroid.tombonotes.data.repository.ServerAuditEvent
import com.anxdroid.tombonotes.domain.NoteMarkup
import com.anxdroid.tombonotes.ui.drawing.InkPreview
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val fmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")
private fun fmtDate(iso: String) = runCatching { Instant.parse(iso).atZone(ZoneId.systemDefault()).format(fmt) }.getOrDefault(iso)

private fun reasonLabel(r: String) = when (r) {
    "save" -> "Fine modifica"; "before-edit" -> "Prima della modifica"; "before-restore" -> "Prima del ripristino"
    "merge" -> "Unione modifiche contemporanee"; else -> r
}

/** Time machine: elenco versioni (chi, quando, dove, cosa) con anteprima e ripristino. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimeMachineDialog(vm: EditorViewModel, onDismiss: () -> Unit) {
    var data by remember { mutableStateOf<Pair<HistoryFile, List<ServerAuditEvent>>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<NoteVersion?>(null) }
    LaunchedEffect(Unit) { data = vm.loadHistory(); loading = false }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(if (selected == null) "Time machine" else fmtDate(selected!!.timestamp)) },
                navigationIcon = {
                    if (selected != null) IconButton(onClick = { selected = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Indietro") }
                    else IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Chiudi") }
                },
            )
        }) { padding ->
            val (file, events) = data ?: (HistoryFile() to emptyList())
            when {
                loading -> Row(Modifier.padding(padding).fillMaxSize(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator() }
                selected != null -> VersionDetail(file, selected!!, vm, Modifier.padding(padding)) { vm.restoreVersion(file, selected!!); onDismiss() }
                else -> LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (file.entries.isEmpty()) item {
                        Text("Nessuna versione salvata finora. Le versioni vengono create quando modifichi la nota.", color = MaterialTheme.colorScheme.outline)
                    }
                    items(file.entries.reversed(), key = { it.id }) { v -> VersionCard(v) { selected = v } }
                    if (events.isNotEmpty()) {
                        item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); Text("Eventi registrati dal server", style = MaterialTheme.typography.titleSmall) }
                        items(events.sortedByDescending { it.date }) { e ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text("${fmtDate(e.date)} · ${HistoryRepository.eventName(e.type)}", style = MaterialTheme.typography.bodyMedium)
                                Text("IP ${e.ip ?: "?"} · utente ${e.userId?.take(8) ?: "?"} · dispositivo ${e.device ?: "?"}",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VersionCard(v: NoteVersion, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.History, null, Modifier.size(18.dp)); Spacer(Modifier.size(6.dp))
                Text(fmtDate(v.timestamp), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.weight(1f))
                Text(reasonLabel(v.reason), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            Text(v.userEmail ?: v.userId ?: "?", style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Computer, null, Modifier.size(14.dp)); Spacer(Modifier.size(4.dp))
                Text("${v.device} · IP ${v.ips.joinToString().ifEmpty { "?" }} · v${v.appVersion}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
            Text(v.title + " — " + NoteMarkup.preview(v.content, 120).replace('\n', ' '),
                style = MaterialTheme.typography.bodySmall, maxLines = 2)
        }
    }
}

@Composable
private fun VersionDetail(file: HistoryFile, v: NoteVersion, vm: EditorViewModel, modifier: Modifier, onRestore: () -> Unit) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text(v.title, style = MaterialTheme.typography.headlineSmall)
        Text("${reasonLabel(v.reason)} · ${v.userEmail ?: v.userId} · ${v.device}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
        Text("IP: ${v.ips.joinToString().ifEmpty { "?" }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
        Spacer(Modifier.size(12.dp))
        Button(onClick = onRestore, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Restore, null); Spacer(Modifier.size(6.dp)); Text("Ripristina questa versione")
        }
        Spacer(Modifier.size(12.dp))
        Text("Contenuto (payload)", style = MaterialTheme.typography.titleSmall)
        v.content.split('\n').forEach { line ->
            val ink = NoteMarkup.INK.matchEntire(line.trim())
            if (ink != null) {
                val bytes = vm.inkBytes(file, v, ink.groupValues[1])
                val doc = bytes?.let(vm::decodeInk)
                if (doc != null) Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) { InkPreview(doc) }
                else Text("[disegno non presente in questa versione]", color = MaterialTheme.colorScheme.outline)
            } else {
                Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
