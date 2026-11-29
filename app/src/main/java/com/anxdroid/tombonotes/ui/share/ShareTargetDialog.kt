package com.anxdroid.tombonotes.ui.share

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anxdroid.tombonotes.core.LaunchActions
import com.anxdroid.tombonotes.core.SharePayload
import com.anxdroid.tombonotes.data.repository.AuthRepository
import com.anxdroid.tombonotes.data.repository.NotesRepository
import com.anxdroid.tombonotes.data.repository.ShareImporter
import com.anxdroid.tombonotes.domain.NoteMarkup
import com.anxdroid.tombonotes.ui.common.formatDate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ShareTargetViewModel @Inject constructor(
    notesRepo: NotesRepository,
    private val importer: ShareImporter,
    private val auth: AuthRepository,
) : ViewModel() {
    val notes = notesRepo.notes
    val busy = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    fun isHidden(id: String, locked: Boolean) = locked && !auth.isNoteUnlocked(id)

    /** Screenshot catturato: nuova nota con l'immagine, poi l'editor apre subito la tela sopra la foto. */
    fun importScreenshot(jpeg: ByteArray, onDone: (noteId: String, imageId: String) -> Unit) = viewModelScope.launch {
        runCatching { importer.importScreenshot(jpeg) }
            .onSuccess { (noteId, imageId) -> onDone(noteId, imageId) }
            .onFailure { error.value = it.message ?: "Screenshot non salvato" }
    }

    fun import(payload: SharePayload, target: String?, onDone: (String, String) -> Unit) = viewModelScope.launch {
        busy.value = true; error.value = null
        runCatching { importer.import(payload, target) }
            .onSuccess { r ->
                LaunchActions.consumeShare()
                val msg = buildString {
                    append(if (r.added == 1) "1 elemento aggiunto" else "${r.added} elementi aggiunti")
                    if (r.skipped.isNotEmpty()) append(" · non importati: ${r.skipped.joinToString()}")
                }
                onDone(r.noteId, msg)
            }
            .onFailure { error.value = it.message ?: "Importazione non riuscita" }
        busy.value = false
    }
}

/**
 * "Dove vuoi salvarlo?": mostrato quando si condivide qualcosa verso Tombo da un'altra app.
 * Nuova nota oppure una nota esistente (ricerca, più recenti in alto).
 */
@Composable
fun ShareTargetDialog(payload: SharePayload, onImported: (noteId: String, message: String) -> Unit, vm: ShareTargetViewModel = hiltViewModel()) {
    val all by vm.notes.collectAsState()
    val busy by vm.busy.collectAsState()
    val error by vm.error.collectAsState()
    var query by remember { mutableStateOf("") }
    val resolver = LocalContext.current.contentResolver
    val summary = remember(payload) {
        val types = payload.uris.map { resolver.getType(it).orEmpty() }
        listOfNotNull(
            types.count { it.startsWith("image/") }.takeIf { it > 0 }?.let { if (it == 1) "1 immagine" else "$it immagini" },
            types.count { it.startsWith("audio/") }.takeIf { it > 0 }?.let { if (it == 1) "1 audio" else "$it audio" },
            types.count { !it.startsWith("image/") && !it.startsWith("audio/") }.takeIf { it > 0 }?.let { if (it == 1) "1 file" else "$it file" },
            payload.text?.takeIf { it.isNotBlank() }?.let { "testo" },
        ).joinToString(", ")
    }
    val candidates = all.filter { !it.isTrashed && it.editable }
        .filter { query.isBlank() || it.title.contains(query, true) || (!vm.isHidden(it.id, it.locked) && it.content.contains(query, true)) }
        .sortedByDescending { it.modified }

    AlertDialog(
        onDismissRequest = { if (!busy) LaunchActions.consumeShare() },
        title = { Text("Salva in Tombo Notes") },
        text = {
            Column {
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.size(8.dp))
                Button(onClick = { vm.import(payload, null, onImported) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.AutoMirrored.Filled.NoteAdd, null); Spacer(Modifier.size(8.dp)); Text("Nuova nota")
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                Text("Oppure aggiungi a una nota esistente", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Cerca nota") },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(candidates, key = { it.id }) { n ->
                        val hidden = vm.isHidden(n.id, n.locked)
                        ListItem(
                            headlineContent = { Text(n.title, maxLines = 1) },
                            supportingContent = {
                                Text(if (hidden) "Nota bloccata: aprila prima per aggiungerci contenuti" else
                                    "${formatDate(n.modified)} · ${NoteMarkup.preview(n.content, 60).replace('\n', ' ')}", maxLines = 1)
                            },
                            trailingContent = { if (n.locked) Icon(Icons.Default.Lock, null) },
                            modifier = Modifier.clickable(enabled = !busy && !hidden) { vm.import(payload, n.id, onImported) },
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { LaunchActions.consumeShare() }, enabled = !busy) { Text("Annulla") } },
    )
}
