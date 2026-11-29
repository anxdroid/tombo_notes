package com.anxdroid.tombonotes.ui.editor

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.anxdroid.tombonotes.core.ink.InkDocument
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.repository.AuthRepository
import com.anxdroid.tombonotes.data.repository.NoteDraft
import com.anxdroid.tombonotes.data.repository.NotesRepository
import com.anxdroid.tombonotes.di.ApplicationScope
import com.anxdroid.tombonotes.domain.Folder
import com.anxdroid.tombonotes.domain.Note
import com.anxdroid.tombonotes.domain.NoteAttachment
import com.anxdroid.tombonotes.domain.NoteMarkup
import com.anxdroid.tombonotes.ui.EditorRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID
import javax.inject.Inject

data class EditorState(
    val loaded: Boolean = false,
    val noteId: String? = null,
    val title: String = "",
    val blocks: List<NoteBlock> = listOf(NoteBlocks.text(TextKind.Paragraph, "")),
    val favorite: Boolean = false,
    val locked: Boolean = false,
    val folderId: String? = null,
    val organizationId: String? = null,
    val collectionIds: List<String> = emptyList(),
    val editable: Boolean = true,
    val trashed: Boolean = false,
    val modified: Instant? = null,
    /** Nota bloccata non ancora sbloccata in questa sessione: contenuto nascosto. */
    val gated: Boolean = false,
    val focusedKey: Long? = null,
    /** Richiesta di focus (chiave blocco + selezione) consumata dalla UI. */
    val focusRequest: Pair<Long, TextRange>? = null,
    val files: List<NoteAttachment> = emptyList(),
    val pendingSync: Boolean = false,
    val drawing: DrawingSession? = null,
    /** Registrazione audio in corso: istante di inizio (ms) per il timer, null se ferma. */
    val recordingSince: Long? = null,
    val message: String? = null,
    val closed: Boolean = false,
)

data class DrawingSession(
    val inkId: String,
    val initial: InkDocument?,
    val isNew: Boolean,
    /** Se valorizzato si sta scrivendo sopra questa foto (sfondo della tela). */
    val backgroundImageId: String? = null,
)

@HiltViewModel
class EditorViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repo: NotesRepository,
    private val auth: AuthRepository,
    private val store: AccountStore,
    private val history: com.anxdroid.tombonotes.data.repository.HistoryRepository,
    private val changeNotifier: com.anxdroid.tombonotes.core.notify.NoteChangeNotifier,
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val route = savedStateHandle.toRoute<EditorRoute>()
    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()

    /** Disegni e immagini decifrati in memoria (chiave = id del marcatore). */
    private val _inks = MutableStateFlow<Map<String, InkDocument?>>(emptyMap())
    val inks: StateFlow<Map<String, InkDocument?>> = _inks.asStateFlow()
    private val _images = MutableStateFlow<Map<String, ImageBitmap?>>(emptyMap())
    val images: StateFlow<Map<String, ImageBitmap?>> = _images.asStateFlow()

    /** Id di disegni/immagini che non è stato possibile caricare (file mancante, corrotto, offline). */
    private val _mediaErrors = MutableStateFlow<Set<String>>(emptySet())
    val mediaErrors: StateFlow<Set<String>> = _mediaErrors.asStateFlow()

    val folders: StateFlow<List<Folder>> = repo.folders
    val fingerDrawing = store.prefs.map { it.fingerDrawing }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Ultimo titolo/contenuto visto nel database: base del merge con le modifiche remote. */
    private var dbTitle: String = ""
    private var dbContent: String = ""

    /** Collaboratori attivi su questa nota (aggiornato in tempo reale, scade dopo 45 s). */
    val presences: StateFlow<List<com.anxdroid.tombonotes.domain.Presence>> = kotlinx.coroutines.flow.combine(
        repo.presence,
        kotlinx.coroutines.flow.flow { while (true) { emit(Unit); delay(5_000) } },
        _state,
    ) { list, _, st -> list.filter { it.noteId == st.noteId && it.isFresh }.distinctBy { it.deviceId } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private var presenceJob: Job? = null
    private var heartbeatJob: Job? = null
    private var lastPublishedBlock = -1

    /** Pubblica la propria posizione (debounce 1 s) e mantiene un battito ogni 15 s. */
    private fun schedulePresence() {
        val s = _state.value
        val id = s.noteId ?: return
        if (s.gated || id.startsWith("local-")) return
        val idx = s.blocks.indexOfFirst { it.key == s.focusedKey }.coerceAtLeast(0)
        presenceJob?.cancel()
        presenceJob = viewModelScope.launch {
            delay(if (idx == lastPublishedBlock) 5_000 else 1_000)
            val excerpt = (s.blocks.getOrNull(idx) as? NoteBlock.Text)?.value?.text.orEmpty()
            runCatching { repo.publishPresence(id, idx, excerpt) }
            lastPublishedBlock = idx
        }
        if (heartbeatJob == null) heartbeatJob = viewModelScope.launch {
            while (true) {
                delay(15_000)
                val st = _state.value
                val nid = st.noteId ?: continue
                val i = st.blocks.indexOfFirst { it.key == st.focusedKey }.coerceAtLeast(0)
                runCatching { repo.publishPresence(nid, i, "") }
            }
        }
    }

    private var autosaveJob: Job? = null
    private val saveMutex = Mutex()
    private var dirty = false

    init {
        load()
        // Nota aperta: niente notifiche per lei, e quelle già mostrate vengono rimosse.
        route.noteId?.let { com.anxdroid.tombonotes.core.notify.OpenNoteTracker.noteId = it; changeNotifier.clear(it) }
        viewModelScope.launch {
            repo.idChanges.collect { (old, new) ->
            _state.update { if (it.noteId == old) it.copy(noteId = new) else it }
            if (com.anxdroid.tombonotes.core.notify.OpenNoteTracker.noteId == old) com.anxdroid.tombonotes.core.notify.OpenNoteTracker.noteId = new
        }
        }
        viewModelScope.launch {
            // Aggiorna allegati/stato sync quando cambiano (es. upload completato).
            repo.notes.collect { list ->
                val id = _state.value.noteId ?: return@collect
                val n = list.firstOrNull { it.id == id } ?: return@collect
                _state.update { it.copy(files = n.attachments.filter(::isPlainFile), pendingSync = n.pendingSync, modified = n.modified) }
                if (!_state.value.gated && (n.content != dbContent || n.title != dbTitle)) onExternalChange(n)
            }
        }
    }

    private fun load() {
        val id = route.noteId
        if (id == null && route.startDrawing) {
            _state.value = EditorState(loaded = true, folderId = route.folderId, organizationId = route.organizationId,
                collectionIds = listOfNotNull(route.collectionId))
            startNewDrawing()
            return
        }
        if (id == null) {
            _state.value = EditorState(
                loaded = true,
                folderId = route.folderId,
                organizationId = route.organizationId,
                collectionIds = listOfNotNull(route.collectionId),
                focusRequest = null,
            )
            return
        }
        val note = repo.note(id) ?: run { _state.update { it.copy(loaded = true, message = "Nota non trovata", closed = true) }; return }
        val gated = note.locked && !auth.isNoteUnlocked(id)
        dbTitle = note.title; dbContent = note.content
        _state.value = note.toState(gated)
        // Screenshot appena catturato: tela aperta sopra la foto appena l'immagine è decifrata.
        route.annotateImageId?.takeIf { !gated }?.let { imageId ->
            loadImage(imageId)
            viewModelScope.launch {
                kotlinx.coroutines.withTimeoutOrNull(10_000) { _images.first { it[imageId] != null } }
                startAnnotation(imageId)
            }
        }
    }

    /**
     * La nota aperta è cambiata su un altro dispositivo (push in tempo reale): merge a tre vie tra
     * l'ultima versione vista (base), il testo nell'editor (locale) e quella nuova (remota).
     */
    private fun onExternalChange(n: Note) {
        val s = _state.value
        val local = NoteBlocks.serialize(s.blocks)
        val result = com.anxdroid.tombonotes.domain.TextMerge.merge3(dbContent, local, n.content)
        val title = if (s.title == dbTitle) n.title else s.title
        dbContent = n.content; dbTitle = n.title
        if (result.text == local && title == s.title) return
        _state.update { it.copy(title = title, blocks = reuseKeys(it.blocks, NoteBlocks.parse(result.text))) }
        if (result.text != n.content || title != n.title) changed()
        toast(if (result.conflicts > 0) "Modifiche contemporanee unite: controlla le righe duplicate (${result.conflicts})"
              else "Nota aggiornata da un altro dispositivo")
    }

    /** Riusa chiavi e cursore dei blocchi invariati, così il campo in modifica non perde il focus. */
    private fun reuseKeys(old: List<NoteBlock>, fresh: List<NoteBlock>): List<NoteBlock> {
        val pool = old.toMutableList()
        return fresh.map { nb ->
            val match = pool.firstOrNull { ob ->
                when {
                    ob is NoteBlock.Text && nb is NoteBlock.Text -> ob.kind == nb.kind && ob.checked == nb.checked && ob.value.text == nb.value.text
                    ob is NoteBlock.Ink && nb is NoteBlock.Ink -> ob.inkId == nb.inkId
                    ob is NoteBlock.Image && nb is NoteBlock.Image -> ob.imageId == nb.imageId
                    ob is NoteBlock.Audio && nb is NoteBlock.Audio -> ob.audioId == nb.audioId
                    ob is NoteBlock.Place && nb is NoteBlock.Place -> ob.lat == nb.lat && ob.lon == nb.lon && ob.label == nb.label
                    else -> false
                }
            }
            if (match != null) { pool.remove(match); match } else nb
        }
    }

    private fun Note.toState(gated: Boolean) = EditorState(
        loaded = true,
        noteId = id,
        title = title,
        blocks = if (gated) emptyList() else NoteBlocks.parse(content),
        favorite = favorite,
        locked = locked,
        folderId = folderId,
        organizationId = organizationId,
        collectionIds = collectionIds,
        editable = editable && !isTrashed,
        trashed = isTrashed,
        modified = modified,
        gated = gated,
        files = attachments.filter(::isPlainFile),
        pendingSync = pendingSync,
    )

    private fun isPlainFile(a: NoteAttachment) =
        !a.fileName.endsWith(NoteMarkup.INK_EXT) && !a.fileName.startsWith(NotesRepository.IMG_PREFIX) &&
            !a.fileName.startsWith(NoteMarkup.AUDIO_PREFIX) &&
            a.fileName != com.anxdroid.tombonotes.data.repository.HistoryRepository.FILE_NAME

    // ---------------------------------------------------------------------------------------
    // Blocca nota
    // ---------------------------------------------------------------------------------------

    fun unlockWithBiometric(activity: FragmentActivity) = viewModelScope.launch {
        val id = _state.value.noteId ?: return@launch
        if (auth.isBiometricEnrolled() && auth.unlockNoteWithBiometric(activity, id)) reveal(id)
    }

    fun unlockWithPassword(password: CharArray) = viewModelScope.launch {
        val id = _state.value.noteId ?: return@launch
        if (auth.unlockNoteWithPassword(id, password)) reveal(id) else toast("Master password errata")
    }

    fun canUseBiometric() = auth.isBiometricEnrolled()

    private fun reveal(id: String) {
        val note = repo.note(id) ?: return
        dbTitle = note.title; dbContent = note.content
        _state.value = note.toState(gated = false)
    }

    fun toggleLock() {
        _state.update { it.copy(locked = !it.locked) }
        _state.value.noteId?.let { if (_state.value.locked) Unit else auth.relockNote(it) }
        changed()
        toast(if (_state.value.locked) "Nota bloccata: verrà richiesta la biometria all'apertura" else "Blocco rimosso")
    }

    // ---------------------------------------------------------------------------------------
    // Testo
    // ---------------------------------------------------------------------------------------

    fun onTitleChange(t: String) {
        _state.update { it.copy(title = t.replace("\n", " ")) }
        changed()
    }

    fun onFocus(key: Long) {
        _state.update { it.copy(focusedKey = key) }
        schedulePresence()
    }

    fun consumeFocusRequest() = _state.update { it.copy(focusRequest = null) }

    /** Ultimo "a capo": (riga sorgente, nuova riga, istante). Vedi [onValueChange]. */
    private var lastSplit: Triple<Long, Long, Long>? = null

    fun onValueChange(key: Long, value: TextFieldValue) {
        if ('\n' in value.text) {
            // Invio rapido: il focus non è ancora passato alla nuova riga, quindi l'a capo arriva alla
            // riga precedente. Lo reindirizziamo alla nuova riga (es. doppio Invio = esci dall'elenco).
            val ls = lastSplit
            if (ls != null && ls.first == key && System.currentTimeMillis() - ls.third < FAST_ENTER_MS) {
                val target = _state.value.blocks.firstOrNull { it.key == ls.second } as? NoteBlock.Text
                if (target != null) {
                    updateBlock(key) { (it as NoteBlock.Text).copy(value = value.copy(text = value.text.replace("\n", ""), selection = TextRange(value.text.indexOf('\n')))) }
                    val t = target.value.text
                    val c = target.value.selection.start.coerceIn(0, t.length)
                    splitAtNewline(target.key, TextFieldValue(t.substring(0, c) + "\n" + t.substring(c), TextRange(c + 1)))
                    return
                }
            }
            splitAtNewline(key, value); return
        }
        updateBlock(key) { (it as NoteBlock.Text).copy(value = value) }
        changed()
        schedulePresence()
    }

    private fun splitAtNewline(key: Long, value: TextFieldValue) {
        val blocks = _state.value.blocks.toMutableList()
        val idx = blocks.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: return
        val block = blocks[idx] as NoteBlock.Text
        val parts = value.text.split('\n')

        // Invio su voce di elenco vuota = esci dall'elenco (comportamento Samsung Notes / Google Keep).
        if (block.kind.isList && parts.size == 2 && parts[0].isEmpty() && parts[1].isEmpty()) {
            blocks[idx] = block.copy(kind = TextKind.Paragraph, value = TextFieldValue(""), checked = false)
            _state.update { it.copy(blocks = blocks) }
            changed(); return
        }

        blocks[idx] = block.copy(value = TextFieldValue(parts[0], TextRange(parts[0].length)))
        val isTypedEnter = parts.size == 2
        val newBlocks = parts.drop(1).mapIndexed { i, line ->
            if (isTypedEnter) {
                val kind = if (block.kind.isList) block.kind else TextKind.Paragraph
                NoteBlocks.text(kind, line, cursor = 0)
            } else {
                NoteBlocks.parseLine(line).let { b -> if (b is NoteBlock.Text && i == parts.size - 2) b.copy(value = TextFieldValue(b.value.text, TextRange(b.value.text.length))) else b }
            }
        }
        blocks.addAll(idx + 1, newBlocks)
        val target = newBlocks.lastOrNull { it is NoteBlock.Text } as NoteBlock.Text?
        lastSplit = if (isTypedEnter && target != null) Triple(key, target.key, System.currentTimeMillis()) else null
        _state.update { it.copy(blocks = blocks, focusRequest = target?.let { t -> t.key to t.value.selection }) }
        changed()
    }

    /** Backspace a inizio riga: prima toglie lo stile della riga, poi unisce con la riga precedente. */
    fun onBackspaceAtStart(key: Long): Boolean {
        val blocks = _state.value.blocks.toMutableList()
        val idx = blocks.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: return false
        val block = blocks[idx] as? NoteBlock.Text ?: return false
        if (block.kind != TextKind.Paragraph) {
            blocks[idx] = block.copy(kind = TextKind.Paragraph, checked = false)
            _state.update { it.copy(blocks = blocks) }
            changed(); return true
        }
        if (idx == 0) return false
        when (val prev = blocks[idx - 1]) {
            is NoteBlock.Text -> {
                val joint = prev.value.text.length
                blocks[idx - 1] = prev.copy(value = TextFieldValue(prev.value.text + block.value.text, TextRange(joint)))
                blocks.removeAt(idx)
                _state.update { it.copy(blocks = blocks, focusRequest = prev.key to TextRange(joint)) }
            }
            else -> if (block.value.text.isEmpty()) {
                blocks.removeAt(idx)
                val before = blocks.subList(0, idx).lastOrNull { it is NoteBlock.Text } as NoteBlock.Text?
                _state.update { it.copy(blocks = blocks, focusRequest = before?.let { b -> b.key to TextRange(b.value.text.length) }) }
            } else return false
        }
        changed()
        return true
    }

    fun toggleCheck(key: Long) {
        updateBlock(key) { (it as NoteBlock.Text).copy(checked = !it.checked) }
        changed()
    }

    fun cycleHeading() = updateFocusedKind { k ->
        when (k) { TextKind.H1 -> TextKind.H2; TextKind.H2 -> TextKind.H3; TextKind.H3 -> TextKind.Paragraph; else -> TextKind.H1 }
    }

    fun toggleBullet() = updateFocusedKind { if (it == TextKind.Bullet) TextKind.Paragraph else TextKind.Bullet }
    fun toggleChecklist() = updateFocusedKind { if (it == TextKind.Check) TextKind.Paragraph else TextKind.Check }

    fun toggleInline(marker: String) {
        val key = _state.value.focusedKey ?: return
        val block = _state.value.blocks.firstOrNull { it.key == key } as? NoteBlock.Text ?: return
        val updated = NoteBlocks.toggleInline(block.value, marker)
        updateBlock(key) { block.copy(value = updated) }
        _state.update { it.copy(focusRequest = key to updated.selection) }
        changed()
    }

    private fun updateFocusedKind(change: (TextKind) -> TextKind) {
        val key = _state.value.focusedKey ?: _state.value.blocks.lastOrNull { it is NoteBlock.Text }?.key ?: return
        updateBlock(key) { b -> (b as? NoteBlock.Text)?.let { it.copy(kind = change(it.kind), checked = false) } ?: b }
        // La riga cambia layout (checkbox/pallino): riporta il focus e il cursore dov'erano.
        val sel = (_state.value.blocks.firstOrNull { it.key == key } as? NoteBlock.Text)?.value?.selection ?: TextRange.Zero
        _state.update { it.copy(focusRequest = key to sel) }
        changed()
    }

    private fun updateBlock(key: Long, change: (NoteBlock) -> NoteBlock) =
        _state.update { s -> s.copy(blocks = s.blocks.map { if (it.key == key) change(it) else it }) }

    fun deleteBlock(key: Long) {
        _state.update { s -> s.copy(blocks = s.blocks.filterNot { it.key == key }.ifEmpty { listOf(NoteBlocks.text(TextKind.Paragraph, "")) }) }
        changed()
    }

    // ---------------------------------------------------------------------------------------
    // Disegni (S Pen)
    // ---------------------------------------------------------------------------------------

    fun startNewDrawing() {
        _state.update { it.copy(drawing = DrawingSession(UUID.randomUUID().toString(), null, isNew = true)) }
    }

    /** Scrivi sopra una foto: apre la tela con la foto come sfondo e l'eventuale annotazione esistente. */
    fun startAnnotation(imageId: String) {
        val inkId = NoteMarkup.annotationInkId(imageId)
        _state.update { it.copy(drawing = DrawingSession(inkId, _inks.value[inkId], isNew = false, backgroundImageId = imageId)) }
    }

    fun editDrawing(inkId: String) {
        _state.update { it.copy(drawing = DrawingSession(inkId, _inks.value[inkId], isNew = false)) }
    }

    fun cancelDrawing() = _state.update { it.copy(drawing = null) }

    fun finishDrawing(doc: InkDocument) {
        val session = _state.value.drawing ?: return
        _state.update { it.copy(drawing = null) }
        if (doc.isEmpty && session.isNew) return
        if (session.backgroundImageId != null && doc.isEmpty && _inks.value[session.inkId] == null) return
        _inks.update { it + (session.inkId to doc) }
        if (session.isNew && session.backgroundImageId == null) insertAfterFocused(NoteBlock.Ink(NoteBlocks.nextKey(), session.inkId))
        viewModelScope.launch {
            runCatching {
                val id = saveNow(force = true) ?: return@launch
                repo.saveInk(id, session.inkId, doc)
            }.onFailure { toast(it.message ?: "Errore salvataggio disegno") }
        }
    }

    fun loadInk(inkId: String) {
        if (_inks.value.containsKey(inkId)) return
        _inks.update { it + (inkId to null) }
        val id = _state.value.noteId ?: return
        viewModelScope.launch {
            val doc = runCatching { repo.loadInk(id, inkId) }.getOrNull()
            if (doc != null) _inks.update { it + (inkId to doc) }
            else if (!inkId.startsWith(NoteMarkup.ANNOT_PREFIX)) _mediaErrors.update { it + inkId }
        }
    }

    fun setFingerDrawing(v: Boolean) = viewModelScope.launch { store.setFingerDrawing(v) }

    /**
     * Contenuto decifrato per stampa, presentazione e trasmissione: carica foto, annotazioni e disegni
     * mancanti (attesa limitata) e li converte in immagini.
     */
    suspend fun snapshot(): com.anxdroid.tombonotes.core.present.NoteSnapshot {
        saveNow(force = false)
        val st = _state.value
        val imageIds = st.blocks.filterIsInstance<NoteBlock.Image>().map { it.imageId }
        val inkIds = st.blocks.filterIsInstance<NoteBlock.Ink>().map { it.inkId }
        imageIds.forEach { loadImage(it); loadInk(NoteMarkup.annotationInkId(it)) }
        inkIds.forEach(::loadInk)
        kotlinx.coroutines.withTimeoutOrNull(10_000) {
            _images.first { m -> imageIds.all { m[it] != null || it in _mediaErrors.value } }
            _inks.first { m -> inkIds.all { m[it] != null || it in _mediaErrors.value } }
        }
        // Le annotazioni possono non esistere: breve attesa, poi si procede senza.
        kotlinx.coroutines.withTimeoutOrNull(2_000) {
            _inks.first { m -> imageIds.all { m[NoteMarkup.annotationInkId(it)] != null } }
        }
        val images = _images.value; val inks = _inks.value
        return withContext(Dispatchers.Default) {
            val blocks = st.blocks.mapNotNull { b ->
                when (b) {
                    is NoteBlock.Text -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Block.Text(
                        when (b.kind) {
                            TextKind.H1 -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.H1
                            TextKind.H2 -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.H2
                            TextKind.H3 -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.H3
                            TextKind.Bullet -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.Bullet
                            TextKind.Check -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.Check
                            else -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.Paragraph
                        }, b.value.text, b.checked)
                    is NoteBlock.Image -> images[b.imageId]?.asAndroidBitmap()?.let { photo ->
                        com.anxdroid.tombonotes.core.present.NoteSnapshot.Block.Picture(
                            com.anxdroid.tombonotes.core.present.NoteImages.photo(photo, inks[NoteMarkup.annotationInkId(b.imageId)]))
                    }
                    is NoteBlock.Ink -> inks[b.inkId]?.let { com.anxdroid.tombonotes.core.present.NoteImages.ink(it) }
                        ?.let { com.anxdroid.tombonotes.core.present.NoteSnapshot.Block.Picture(it) }
                    is NoteBlock.Audio -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Block.Text(
                        com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.Paragraph, "🎤 Nota audio")
                    is NoteBlock.Place -> com.anxdroid.tombonotes.core.present.NoteSnapshot.Block.Text(
                        com.anxdroid.tombonotes.core.present.NoteSnapshot.Kind.Paragraph,
                        "📍 " + b.label.ifBlank { "Posizione" } + " (" + com.anxdroid.tombonotes.ui.common.formatCoords(b.lat, b.lon) + ")")
                }
            }
            com.anxdroid.tombonotes.core.present.NoteSnapshot(st.title, blocks)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Note audio
    // ---------------------------------------------------------------------------------------

    private var recorder: android.media.MediaRecorder? = null
    private var recordingFile: java.io.File? = null

    /** Clip audio decifrate in memoria (id → byte AAC/m4a). */
    private val audioCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    /**
     * Avvia la registrazione (AAC mono 48 kbps). Il file temporaneo sta nella cache privata dell'app e
     * viene cancellato appena l'audio è stato cifrato come allegato.
     */
    fun startRecording(context: android.content.Context) {
        if (recorder != null) return
        runCatching {
            val file = java.io.File(context.cacheDir, "rec-${UUID.randomUUID()}.m4a")
            @Suppress("DEPRECATION")
            val r = if (android.os.Build.VERSION.SDK_INT >= 31) android.media.MediaRecorder(context) else android.media.MediaRecorder()
            r.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44_100)
            r.setAudioEncodingBitRate(48_000)
            r.setOutputFile(file.absolutePath)
            r.prepare(); r.start()
            recorder = r; recordingFile = file
            _state.update { it.copy(recordingSince = System.currentTimeMillis()) }
        }.onFailure { toast("Impossibile registrare: ${it.message}") }
    }

    /** Ferma la registrazione e inserisce la nota audio nel punto del cursore. */
    fun stopRecording() {
        val r = recorder ?: return
        val file = recordingFile
        recorder = null; recordingFile = null
        _state.update { it.copy(recordingSince = null) }
        viewModelScope.launch {
            runCatching { r.stop() }.onFailure { toast("Registrazione troppo breve") }
            r.release()
            val bytes = file?.takeIf { it.exists() && it.length() > 0 }?.readBytes()
            file?.delete()
            if (bytes == null) return@launch
            val audioId = UUID.randomUUID().toString()
            audioCache[audioId] = bytes
            insertAfterFocused(NoteBlock.Audio(NoteBlocks.nextKey(), audioId))
            runCatching {
                val id = saveNow(force = true) ?: return@launch
                repo.putAttachment(id, NoteMarkup.audioFileName(audioId), bytes)
            }.onFailure { toast(it.message ?: "Errore salvataggio audio") }
        }
    }

    /** Inserisce nel punto del cursore la posizione (mappa con puntatore). */
    fun insertPlace(lat: Double, lon: Double, label: String = "") {
        insertAfterFocused(NoteBlock.Place(NoteBlocks.nextKey(), lat, lon, label))
        viewModelScope.launch { saveNow(force = true) }
    }

    /** Byte della clip (cache in memoria, altrimenti decifrata dall'allegato). */
    suspend fun loadAudio(audioId: String): ByteArray? = audioCache[audioId] ?: run {
        val id = _state.value.noteId ?: return null
        repo.readAttachment(id, NoteMarkup.audioFileName(audioId))?.also { audioCache[audioId] = it }
    }

    // ---------------------------------------------------------------------------------------
    // Immagini e allegati
    // ---------------------------------------------------------------------------------------

    fun insertImage(resolver: ContentResolver, uri: Uri) = viewModelScope.launch {
        runCatching {
            val imageId = UUID.randomUUID().toString()
            val bytes = withContext(Dispatchers.Default) { com.anxdroid.tombonotes.core.media.ImageCompress.jpeg(resolver, uri) }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            _images.update { it + (imageId to bmp) }
            insertAfterFocused(NoteBlock.Image(NoteBlocks.nextKey(), imageId))
            val id = saveNow(force = true) ?: return@launch
            repo.putAttachment(id, "${NotesRepository.IMG_PREFIX}$imageId.jpg", bytes)
        }.onFailure { toast(it.message ?: "Impossibile inserire l'immagine") }
    }

    fun loadImage(imageId: String) {
        if (_images.value.containsKey(imageId)) return
        _images.update { it + (imageId to null) }
        val id = _state.value.noteId ?: return
        viewModelScope.launch {
            val bytes = runCatching { repo.readAttachment(id, "${NotesRepository.IMG_PREFIX}$imageId.jpg") }.getOrNull()
            val bmp = bytes?.let { withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
            if (bmp != null) _images.update { it + (imageId to bmp) } else _mediaErrors.update { it + imageId }
        }
    }

    fun attachFile(resolver: ContentResolver, uri: Uri) = viewModelScope.launch {
        runCatching {
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: "allegato"
            val bytes = withContext(Dispatchers.IO) { resolver.openInputStream(uri)!!.use { it.readBytes() } }
            if (bytes.size > MAX_ATTACHMENT) error("File troppo grande (max 100 MB)")
            val id = saveNow(force = true) ?: return@launch
            repo.putAttachment(id, name, bytes)
            toast("Allegato in caricamento: $name")
        }.onFailure { toast(it.message ?: "Impossibile allegare il file") }
    }

    /** Decifra l'allegato e lo scrive nella destinazione scelta dall'utente (SAF). */
    fun exportAttachment(resolver: ContentResolver, attachment: NoteAttachment, target: Uri) = viewModelScope.launch {
        runCatching {
            val id = _state.value.noteId ?: return@launch
            val bytes = repo.readAttachment(id, attachment.fileName) ?: error("Allegato non disponibile")
            withContext(Dispatchers.IO) { resolver.openOutputStream(target)!!.use { it.write(bytes) } }
            toast("Salvato")
        }.onFailure { toast(it.message ?: "Errore esportazione") }
    }

    fun deleteAttachment(attachment: NoteAttachment) = viewModelScope.launch {
        val id = _state.value.noteId ?: return@launch
        runCatching { repo.deleteAttachment(id, attachment) }.onFailure { toast("Richiede connessione al server") }
    }

    private fun insertAfterFocused(block: NoteBlock) {
        _state.update { s ->
            val blocks = s.blocks.toMutableList()
            val idx = s.focusedKey?.let { k -> blocks.indexOfFirst { it.key == k } }?.takeIf { it >= 0 } ?: (blocks.size - 1)
            val focused = blocks.getOrNull(idx)
            // Se la riga corrente è vuota, il disegno la sostituisce.
            if (focused is NoteBlock.Text && focused.value.text.isEmpty() && focused.kind == TextKind.Paragraph) {
                blocks[idx] = block
            } else {
                blocks.add(idx + 1, block)
            }
            val after = NoteBlocks.text(TextKind.Paragraph, "")
            val blockIdx = blocks.indexOf(block)
            if (blocks.getOrNull(blockIdx + 1) !is NoteBlock.Text) blocks.add(blockIdx + 1, after)
            s.copy(blocks = blocks)
        }
        changed()
    }

    // ---------------------------------------------------------------------------------------
    // Metadati
    // ---------------------------------------------------------------------------------------

    fun toggleFavorite() { _state.update { it.copy(favorite = !it.favorite) }; changed() }

    fun moveToFolder(folderId: String?) { _state.update { it.copy(folderId = folderId) }; changed() }

    fun trash() = viewModelScope.launch {
        saveNow()
        _state.value.noteId?.let { repo.trash(it) }
        _state.update { it.copy(closed = true) }
    }

    fun restore() = viewModelScope.launch {
        _state.value.noteId?.let { repo.restore(it) }
        _state.update { it.copy(closed = true) }
    }

    fun deleteForever() = viewModelScope.launch {
        _state.value.noteId?.let { repo.deleteForever(it) }
        _state.update { it.copy(closed = true) }
    }

    fun toast(msg: String) = _state.update { it.copy(message = msg) }
    fun consumeMessage() = _state.update { it.copy(message = null) }

    // ---------------------------------------------------------------------------------------
    // Salvataggio
    // ---------------------------------------------------------------------------------------

    private fun changed() {
        dirty = true
        if (!editedThisSession) {
            // Prima modifica della sessione: fotografa lo stato attuale (pre-modifica) nella time machine.
            _state.value.noteId?.takeUnless { it.startsWith("local-") }?.let { id ->
                appScope.launch { runCatching { history.record(id, "before-edit") } }
            }
        }
        editedThisSession = true
        autosaveJob?.cancel()
        autosaveJob = viewModelScope.launch {
            delay(AUTOSAVE_DELAY_MS)
            saveNow()
        }
    }

    /** Salva subito (se ci sono modifiche o [force]). Restituisce l'id della nota. */
    suspend fun saveNow(force: Boolean = false): String? = saveMutex.withLock {
        val s = _state.value
        if (!s.editable || s.gated) return s.noteId
        if (!dirty && !force) return s.noteId
        val content = NoteBlocks.serialize(s.blocks)
        if (s.noteId == null && s.title.isBlank() && content.isBlank()) return null
        // Ciò che salviamo diventa la nuova base: l'eco dal database non va scambiato per una modifica remota.
        dbContent = content
        dbTitle = s.title.trim().ifEmpty { dbTitle }
        val id = try {
            repo.saveNote(NoteDraft(s.noteId, s.title, content, s.folderId, s.organizationId, s.collectionIds, s.favorite, s.locked))
        } catch (e: Exception) {
            toast(e.message ?: "Errore di salvataggio"); return s.noteId
        }
        dirty = false
        if (s.locked) auth.unlockNoteSession(id)
        _state.update { it.copy(noteId = id) }
        id
    }

    /** Uscita dall'editor: salva nello scope di processo (sopravvive al ViewModel). */
    fun onExit() {
        autosaveJob?.cancel()
        presenceJob?.cancel(); heartbeatJob?.cancel(); heartbeatJob = null
        appScope.launch { runCatching { repo.clearPresence() } }
        val wasEdited = editedThisSession
        appScope.launch {
            if (dirty) saveNow()
            // Fine sessione di modifica: nuova versione nella time machine (se il contenuto è cambiato).
            val id = _state.value.noteId
            if (wasEdited && id != null) {
                delay(2_500) // lascia partire il push della nota
                runCatching { history.record(id, "save") }
            }
        }
    }

    private var editedThisSession = false

    suspend fun loadHistory(): Pair<com.anxdroid.tombonotes.data.repository.HistoryFile, List<com.anxdroid.tombonotes.data.repository.ServerAuditEvent>>? {
        val id = _state.value.noteId ?: return null
        saveNow()
        val file = runCatching { history.load(id) }.getOrDefault(com.anxdroid.tombonotes.data.repository.HistoryFile())
        return file to history.serverEvents(id)
    }

    fun decodeInk(bytes: ByteArray) = runCatching { InkDocument.decode(bytes) }.getOrNull()
    fun inkBytes(file: com.anxdroid.tombonotes.data.repository.HistoryFile, v: com.anxdroid.tombonotes.data.repository.NoteVersion, inkId: String) =
        history.inkBytes(file, v, inkId)

    // ---------------------------------------------------------------------------------------
    // Time machine
    // ---------------------------------------------------------------------------------------

    /** Ripristina una versione: il contenuto attuale viene prima salvato come versione "restore". */
    fun restoreVersion(file: com.anxdroid.tombonotes.data.repository.HistoryFile, version: com.anxdroid.tombonotes.data.repository.NoteVersion) = viewModelScope.launch {
        val id = saveNow(force = true) ?: return@launch
        runCatching { history.record(id, "before-restore") }
        for (inkId in version.inks.keys) {
            history.inkBytes(file, version, inkId)?.let { bytes ->
                repo.putAttachment(id, NoteMarkup.inkFileName(inkId), bytes)
                runCatching { InkDocument.decode(bytes) }.getOrNull()?.let { doc -> _inks.update { it + (inkId to doc) } }
            }
        }
        _state.update { it.copy(title = version.title, blocks = NoteBlocks.parse(version.content)) }
        changed()
        saveNow(force = true)
        editedThisSession = true
        toast("Versione del ${version.timestamp.take(16).replace('T', ' ')} ripristinata")
    }

    private fun releaseRecorder() {
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null; recordingFile?.delete(); recordingFile = null
    }

    override fun onCleared() {
        if (com.anxdroid.tombonotes.core.notify.OpenNoteTracker.noteId == _state.value.noteId) com.anxdroid.tombonotes.core.notify.OpenNoteTracker.noteId = null
        releaseRecorder()
        onExit()
        super.onCleared()
    }

    private companion object {
        const val AUTOSAVE_DELAY_MS = 1200L
        const val FAST_ENTER_MS = 700L
        const val MAX_IMAGE_SIDE = 2048
        const val MAX_ATTACHMENT = 100 * 1024 * 1024
    }
}
