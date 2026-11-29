package com.anxdroid.tombonotes.ui.main

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoManager
import com.anxdroid.tombonotes.core.ink.InkDocument
import com.anxdroid.tombonotes.core.security.BiometricAvailability
import com.anxdroid.tombonotes.core.session.VaultSession
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.local.SortOrder
import com.anxdroid.tombonotes.data.local.UiPrefs
import com.anxdroid.tombonotes.data.local.ViewMode
import com.anxdroid.tombonotes.data.repository.AuthRepository
import com.anxdroid.tombonotes.data.repository.NotesRepository
import com.anxdroid.tombonotes.data.repository.SyncStatus
import com.anxdroid.tombonotes.domain.Folder
import com.anxdroid.tombonotes.domain.Note
import com.anxdroid.tombonotes.domain.NoteCollection
import com.anxdroid.tombonotes.domain.NoteFilter
import com.anxdroid.tombonotes.domain.NoteMarkup
import com.anxdroid.tombonotes.domain.Organization
import com.anxdroid.tombonotes.domain.TreeNode
import com.anxdroid.tombonotes.domain.buildTree
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.Normalizer
import javax.inject.Inject

data class DrawerData(
    val folderTree: List<TreeNode<Folder>> = emptyList(),
    /** Per organizzazione: albero delle collezioni. */
    val collectionTrees: List<Pair<Organization, List<TreeNode<NoteCollection>>>> = emptyList(),
    val counts: Map<NoteFilter, Int> = emptyMap(),
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class MainViewModel @Inject constructor(
    private val repo: NotesRepository,
    private val auth: AuthRepository,
    private val store: AccountStore,
    private val session: VaultSession,
    private val crypto: BitwardenCryptoManager,
) : ViewModel() {

    private val _filter = MutableStateFlow<NoteFilter>(NoteFilter.All)
    val filter: StateFlow<NoteFilter> = _filter.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    val prefs: StateFlow<UiPrefs> = store.prefs.stateIn(viewModelScope, SharingStarted.Eagerly, UiPrefs())
    val sync: StateFlow<SyncStatus> = repo.syncStatus
    val folders: StateFlow<List<Folder>> = repo.folders
    val email = store.account.map { it?.email.orEmpty() }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /**
     * Anteprime dei disegni per la griglia: id disegno → (versione della nota, documento).
     * La versione (data modifica + allegati) fa ricaricare l'anteprima quando il disegno cambia.
     */
    private val _thumbs = MutableStateFlow<Map<String, Pair<String, InkDocument?>>>(emptyMap())
    val thumbs: StateFlow<Map<String, Pair<String, InkDocument?>>> = _thumbs.asStateFlow()

    private fun thumbVersion(n: Note) = "${n.modified}|" + n.attachments.joinToString(",") { it.id ?: "p:${it.fileName}:${it.size}" }

    val drawer: StateFlow<DrawerData> = combine(repo.notes, repo.folders, repo.collections, repo.organizations) { notes, folders, cols, orgs ->
        val live = notes.filter { !it.isTrashed }
        DrawerData(
            folderTree = buildTree(folders) { it.path },
            collectionTrees = orgs.map { o -> o to buildTree(cols.filter { it.organizationId == o.id }) { it.path } },
            counts = mapOf(
                NoteFilter.All to live.size,
                NoteFilter.Favorites to live.count { it.favorite },
                NoteFilter.Locked to live.count { it.locked },
                NoteFilter.Shared to live.count { it.isShared },
                NoteFilter.Unfiled to live.count { it.folderId == null && !it.isShared },
                NoteFilter.Trash to notes.count { it.isTrashed },
            ),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, DrawerData())

    val visibleNotes: StateFlow<List<Note>> = combine(
        repo.notes, repo.folders, repo.collections, _filter, _query.debounce(120), prefs,
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val notes = values[0] as List<Note>
        @Suppress("UNCHECKED_CAST")
        val folders = values[1] as List<Folder>
        @Suppress("UNCHECKED_CAST")
        val cols = values[2] as List<NoteCollection>
        val filter = values[3] as NoteFilter
        val q = values[4] as String
        val p = values[5] as UiPrefs
        filterAndSort(notes, folders, cols, filter, q, p.sortOrder)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private fun filterAndSort(
        notes: List<Note>, folders: List<Folder>, cols: List<NoteCollection>,
        filter: NoteFilter, query: String, sort: SortOrder,
    ): List<Note> {
        val byFilter = notes.filter { n ->
            when (filter) {
                NoteFilter.Trash -> n.isTrashed
                else -> !n.isTrashed && when (filter) {
                    NoteFilter.All -> true
                    NoteFilter.Favorites -> n.favorite
                    NoteFilter.Locked -> n.locked
                    NoteFilter.Shared -> n.isShared
                    NoteFilter.Unfiled -> n.folderId == null && !n.isShared
                    is NoteFilter.InFolder -> {
                        val ids = folders.filter { it.path == filter.path || it.path.startsWith(filter.path + "/") }.map { it.id }.toSet()
                        n.folderId in ids
                    }
                    is NoteFilter.InCollection -> {
                        val ids = cols.filter { it.organizationId == filter.organizationId && (it.path == filter.path || it.path.startsWith(filter.path + "/")) }.map { it.id }.toSet()
                        n.collectionIds.any { it in ids }
                    }
                    NoteFilter.Trash -> false
                }
            }
        }
        // Ricerca full-text istantanea in memoria (testo decifrato), senza accenti e case-insensitive.
        // Il contenuto delle note bloccate non viene indicizzato: solo il titolo.
        val terms = normalize(query).split(' ').filter { it.isNotBlank() }
        val searched = if (terms.isEmpty()) byFilter else byFilter.filter { n ->
            val hay = normalize(if (n.locked && !auth.isNoteUnlocked(n.id)) n.title else n.title + " " + n.content)
            terms.all { hay.contains(it) }
        }
        return when (sort) {
            SortOrder.Modified -> searched.sortedByDescending { it.modified }
            SortOrder.Created -> searched.sortedByDescending { it.created }
            SortOrder.Title -> searched.sortedBy { it.title.lowercase() }
        }
    }

    private fun normalize(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    fun isContentHidden(n: Note) = n.locked && !auth.isNoteUnlocked(n.id)

    fun setFilter(f: NoteFilter) { _filter.value = f }
    fun setQuery(q: String) { _query.value = q }
    fun setViewMode(v: ViewMode) = viewModelScope.launch { store.setViewMode(v) }
    fun setSort(s: SortOrder) = viewModelScope.launch { store.setSortOrder(s) }
    fun setAutoLock(minutes: Int) = viewModelScope.launch { store.setAutoLockMinutes(minutes) }
    fun setChangeNotifications(v: Boolean) = viewModelScope.launch { store.setChangeNotifications(v) }

    fun refresh() = viewModelScope.launch { repo.sync() }

    fun loadThumb(note: Note) {
        val inkId = note.firstDrawingId ?: return
        if (isContentHidden(note)) return
        val version = thumbVersion(note)
        val current = _thumbs.value[inkId]
        if (current?.first == version) return
        // Mantiene la vecchia anteprima mentre carica la nuova (niente sfarfallio).
        _thumbs.update { it + (inkId to (version to current?.second)) }
        viewModelScope.launch {
            val doc = runCatching { repo.loadInk(note.id, inkId) }.getOrNull() ?: current?.second
            _thumbs.update { m -> if (m[inkId]?.first == version) m + (inkId to (version to doc)) else m }
        }
    }

    fun toggleFavorite(n: Note) = viewModelScope.launch { repo.setFavorite(n.id, !n.favorite) }
    fun trash(n: Note) = viewModelScope.launch { repo.trash(n.id) }
    fun restore(n: Note) = viewModelScope.launch { repo.restore(n.id) }
    fun deleteForever(n: Note) = viewModelScope.launch { repo.deleteForever(n.id) }
    fun emptyTrash() = viewModelScope.launch { repo.emptyTrash() }
    fun moveToFolder(n: Note, folderId: String?) = viewModelScope.launch { repo.moveToFolder(n.id, folderId) }

    fun createFolder(path: String) = op("Cartella creata") { repo.createFolder(path) }
    fun renameFolder(f: Folder, newPath: String) = op("Cartella rinominata") { repo.renameFolder(f, newPath) }
    fun deleteFolder(f: Folder) = op("Cartella eliminata") {
        repo.deleteFolder(f)
        if ((_filter.value as? NoteFilter.InFolder)?.folderId == f.id) _filter.value = NoteFilter.All
    }

    // Sicurezza
    fun biometricAvailable() = auth.biometricAvailability() == BiometricAvailability.Available
    fun biometricEnrolled() = auth.isBiometricEnrolled()
    fun enableBiometric(activity: FragmentActivity) = op("Sblocco biometrico attivato") { auth.enableBiometric(activity).getOrThrow() }
    fun disableBiometric() = op("Sblocco biometrico disattivato") { auth.disableBiometric() }
    fun lock() = auth.lock()
    fun logout() = viewModelScope.launch { auth.logout() }

    /** Impronta della propria chiave pubblica (da comunicare a chi ti condivide note). */
    fun myFingerprint(): String? = runCatching {
        crypto.publicKeyFingerprint(crypto.derivePublicKey(session.requirePrivateKey()))
    }.getOrNull()

    fun consumeMessage() { _message.value = null }

    private fun op(success: String, block: suspend () -> Unit) = viewModelScope.launch {
        runCatching { block() }
            .onSuccess { _message.value = success }
            .onFailure { _message.value = it.message ?: "Operazione non riuscita (serve connessione)" }
    }

    companion object {
        fun previewOf(n: Note) = NoteMarkup.preview(n.content)
    }
}
