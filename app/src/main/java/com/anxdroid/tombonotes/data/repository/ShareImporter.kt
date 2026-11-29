package com.anxdroid.tombonotes.data.repository

import android.content.Context
import android.provider.OpenableColumns
import com.anxdroid.tombonotes.core.SharePayload
import com.anxdroid.tombonotes.core.media.ImageCompress
import com.anxdroid.tombonotes.domain.NoteMarkup
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Esito dell'import: nota di destinazione e quanti elementi sono stati aggiunti o scartati. */
data class ShareResult(val noteId: String, val added: Int, val skipped: List<String>)

/**
 * Importa i contenuti condivisi da altre app in una nota nuova o esistente, aggiungendoli in fondo:
 * immagini → `[[img:..]]` (JPEG ≤ 2048 px, come dall'editor), audio → `[[audio:..]]`, testo → righe,
 * altri file → allegati normali. Tutto passa dalla stessa cifratura E2E degli allegati.
 */
@Singleton
class ShareImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val notes: NotesRepository,
) {
    suspend fun import(payload: SharePayload, targetNoteId: String?): ShareResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val existing = targetNoteId?.let { notes.note(it) }

        // Nota di destinazione (le operazioni sugli allegati richiedono che esista già)
        val noteId = existing?.id ?: notes.saveNote(
            NoteDraft(null, defaultTitle(payload), "", null, null, emptyList(), favorite = false, locked = false),
            push = false,
        )

        val lines = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        var added = 0
        for (uri in payload.uris) {
            val type = resolver.getType(uri).orEmpty()
            val name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: uri.lastPathSegment ?: "file"
            runCatching {
                when {
                    type.startsWith("image/") -> {
                        val id = UUID.randomUUID().toString()
                        notes.putAttachment(noteId, "${NotesRepository.IMG_PREFIX}$id.jpg", ImageCompress.jpeg(resolver, uri))
                        lines += "[[img:$id]]"
                    }
                    type.startsWith("audio/") -> {
                        val id = UUID.randomUUID().toString()
                        notes.putAttachment(noteId, NoteMarkup.audioFileName(id), readLimited(uri))
                        lines += "[[audio:$id]]"
                    }
                    else -> notes.putAttachment(noteId, name, readLimited(uri))
                }
                added++
            }.onFailure { android.util.Log.w("TomboShare", "import di $uri ($type) fallito", it); skipped += "$name (${it.message ?: "errore"})" }
        }
        payload.text?.takeIf { it.isNotBlank() }?.let { text ->
            // Il testo condiviso (anche un link) diventa una o più righe; l'oggetto, se presente e non già
            // usato come titolo, va in testa in grassetto.
            if (existing != null && !payload.subject.isNullOrBlank()) lines += "**${payload.subject.trim()}**"
            lines += text.trim().lines()
            added++
        }

        val note = notes.note(noteId)
        val base = note?.content.orEmpty().trimEnd()
        val content = listOf(base, lines.joinToString("\n")).filter { it.isNotEmpty() }.joinToString("\n")
        notes.saveNote(
            NoteDraft(noteId, note?.title ?: defaultTitle(payload), content, note?.folderId, note?.organizationId,
                note?.collectionIds.orEmpty(), note?.favorite ?: false, note?.locked ?: false),
        )
        ShareResult(noteId, added, skipped)
    }

    /** Screenshot (JPEG già pronto) → nuova nota "Screenshot <data>" con l'immagine; restituisce nota e id immagine. */
    suspend fun importScreenshot(jpeg: ByteArray): Pair<String, String> = withContext(Dispatchers.IO) {
        val title = "Screenshot " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date())
        val noteId = notes.saveNote(NoteDraft(null, title, "", null, null, emptyList(), favorite = false, locked = false), push = false)
        val imageId = UUID.randomUUID().toString()
        notes.putAttachment(noteId, "${NotesRepository.IMG_PREFIX}$imageId.jpg", jpeg)
        notes.saveNote(NoteDraft(noteId, title, "[[img:$imageId]]", null, null, emptyList(), favorite = false, locked = false))
        noteId to imageId
    }

    private fun readLimited(uri: android.net.Uri): ByteArray {
        val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        require(bytes.size <= 100 * 1024 * 1024) { "file troppo grande (max 100 MB)" }
        return bytes
    }

    private fun defaultTitle(p: SharePayload): String =
        p.subject?.trim()?.takeIf { it.isNotEmpty() }?.take(80)
            ?: p.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(60)?.takeIf { !it.startsWith("http") }
            ?: "Condiviso il ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date())}"
}
