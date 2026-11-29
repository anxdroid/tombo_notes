package com.anxdroid.tombonotes.data.repository

import android.content.Context
import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoManager
import com.anxdroid.tombonotes.core.crypto.SymmetricCryptoKey
import com.anxdroid.tombonotes.core.ink.InkDocument
import com.anxdroid.tombonotes.core.session.VaultSession
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.local.db.CipherEntity
import com.anxdroid.tombonotes.data.local.db.CollectionEntity
import com.anxdroid.tombonotes.data.local.db.DatabaseProvider
import com.anxdroid.tombonotes.data.local.db.FolderEntity
import com.anxdroid.tombonotes.data.local.db.OrganizationEntity
import com.anxdroid.tombonotes.data.local.db.PendingAttachmentEntity
import com.anxdroid.tombonotes.data.local.db.PendingOp
import com.anxdroid.tombonotes.data.remote.ApiProvider
import com.anxdroid.tombonotes.data.remote.dto.Attachment2
import com.anxdroid.tombonotes.data.remote.dto.AttachmentUploadRequest
import com.anxdroid.tombonotes.data.remote.dto.CipherCreateRequest
import com.anxdroid.tombonotes.data.remote.dto.CipherDto
import com.anxdroid.tombonotes.data.remote.dto.CipherRequest
import com.anxdroid.tombonotes.data.remote.dto.CipherShareRequest
import com.anxdroid.tombonotes.data.remote.dto.CollectionIdsRequest
import com.anxdroid.tombonotes.data.remote.dto.FieldDto
import com.anxdroid.tombonotes.data.remote.dto.FolderRequest
import com.anxdroid.tombonotes.di.ApplicationScope
import com.anxdroid.tombonotes.domain.Folder
import com.anxdroid.tombonotes.domain.Note
import com.anxdroid.tombonotes.domain.NoteAttachment
import com.anxdroid.tombonotes.domain.NoteCollection
import com.anxdroid.tombonotes.domain.NoteMarkup
import com.anxdroid.tombonotes.domain.Organization
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import retrofit2.HttpException
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class NoteDraft(
    val id: String?,
    val title: String,
    val content: String,
    val folderId: String?,
    val organizationId: String?,
    val collectionIds: List<String>,
    val favorite: Boolean,
    val locked: Boolean,
)

data class SyncStatus(
    val syncing: Boolean = false,
    val lastSync: Instant? = null,
    val error: String? = null,
)

class OfflineOperationException(message: String) : Exception(message)

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class NotesRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val crypto: BitwardenCryptoManager,
    private val session: VaultSession,
    private val databases: DatabaseProvider,
    private val apiProvider: ApiProvider,
    private val store: AccountStore,
    private val notifications: com.anxdroid.tombonotes.data.remote.NotificationsClient,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    /**
     * Ultima versione nota dal server (titolo, contenuto) per nota: è la "base" del merge a tre vie
     * quando la stessa nota viene modificata su più dispositivi contemporaneamente.
     */
    private val serverBase = ConcurrentHashMap<String, Pair<String, String>>()

    /** Modifiche arrivate da altri dispositivi/utenti che cambiano davvero la nota (per le notifiche). */
    private val _remoteChanges = MutableSharedFlow<RemoteChange>(extraBufferCapacity = 32)
    val remoteChanges: SharedFlow<RemoteChange> = _remoteChanges.asSharedFlow()

    private fun emitChange(before: Note?, after: Note?) {
        val a = after ?: return
        if (a.title == com.anxdroid.tombonotes.domain.Presence.TITLE) return
        val kind = when {
            before == null -> RemoteChange.Kind.Created
            before.deleted == null && a.deleted != null -> RemoteChange.Kind.Trashed
            before.deleted != null && a.deleted == null -> RemoteChange.Kind.Restored
            before.title != a.title || before.content != a.content -> RemoteChange.Kind.Edited
            else -> return // solo allegati tecnici (storico, presenza) o metadati: nessuna notifica
        }
        _remoteChanges.tryEmit(RemoteChange(a.id, a.title, kind, shared = a.organizationId != null, locked = a.locked))
    }

    private val _remoteMerges = MutableSharedFlow<Pair<String, Int>>(extraBufferCapacity = 16)
    /** (noteId, conflitti) emesso quando una modifica remota è stata fusa con modifiche locali. */
    val remoteMerges: SharedFlow<Pair<String, Int>> = _remoteMerges.asSharedFlow()

    init {
        appScope.launch {
            notifications.events.collect { event ->
                if (!session.isUnlocked) return@collect
                runCatching {
                    when (event) {
                        is com.anxdroid.tombonotes.data.remote.ServerEvent.CipherChanged -> onRemoteCipherChanged(event.id)
                        is com.anxdroid.tombonotes.data.remote.ServerEvent.CipherDeleted -> onRemoteCipherDeleted(event.id)
                        com.anxdroid.tombonotes.data.remote.ServerEvent.FullSync -> sync()
                    }
                }
            }
        }
    }
    private val json get() = apiProvider.json
    private val api get() = apiProvider.api

    private val syncMutex = Mutex()
    private var pushJob: Job? = null

    private val _syncStatus = MutableStateFlow(SyncStatus())
    val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    /** Emesso quando una nota creata offline ottiene l'id definitivo dal server (old → new). */
    private val _idChanges = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 16)
    val idChanges: SharedFlow<Pair<String, String>> = _idChanges.asSharedFlow()

    /** Cache delle note decifrate, invalidata per (revisione, stato pending). Azzerata al lock. */
    private val decryptCache = ConcurrentHashMap<String, Pair<String, Note>>()

    private val attachmentCacheDir get() = File(context.cacheDir, "att").apply { mkdirs() }
    private val pendingDir get() = File(context.filesDir, "pending_att").apply { mkdirs() }

    // ---------------------------------------------------------------------------------------
    // Osservazione
    // ---------------------------------------------------------------------------------------

    /** Tutti i Secure Note decifrati, incluse le note tecniche di presenza. */
    private val allDecrypted: StateFlow<List<Note>> = databases.db
        .flatMapLatest { db ->
            if (db == null) flowOf(emptyList())
            else combine(db.dao().observeCiphers(), db.dao().observePendingAttachments()) { ciphers, pendingAtt ->
                val byCipher = pendingAtt.groupBy { it.cipherId }
                ciphers.mapNotNull { decryptNote(it, byCipher[it.id].orEmpty()) }
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    val notes: StateFlow<List<Note>> = allDecrypted
        .map { list -> list.filter { it.title != com.anxdroid.tombonotes.domain.Presence.TITLE } }
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    /** Presenze degli ALTRI dispositivi (dalle note tecniche "__tombo_presence"). */
    val presence: StateFlow<List<com.anxdroid.tombonotes.domain.Presence>> = allDecrypted
        .map { list ->
            val me = runCatching { store.deviceId() }.getOrNull()
            list.filter { it.title == com.anxdroid.tombonotes.domain.Presence.TITLE && !it.isTrashed }
                .mapNotNull { n -> runCatching { json.decodeFromString<com.anxdroid.tombonotes.domain.Presence>(n.content) }.getOrNull() }
                .filter { it.deviceId != me }
        }
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    // ---------------------------------------------------------------------------------------
    // Presenza (chi sta modificando cosa)
    // ---------------------------------------------------------------------------------------

    private val presenceMutex = Mutex()
    /** (id del cipher di presenza di questo dispositivo, organizzazione in cui si trova). */
    @Volatile private var myPresence: Pair<String, String?>? = null

    /**
     * Pubblica la presenza di questo dispositivo su una nota: una nota tecnica cifrata per
     * dispositivo, nello stesso owner (personale o organizzazione + collezioni) della nota, così la
     * vedono solo i collaboratori. Gli altri la ricevono in tempo reale tramite le notifiche push.
     */
    suspend fun publishPresence(noteId: String, block: Int, excerpt: String) = presenceMutex.withLock {
        withContext(Dispatchers.IO) {
            val note = note(noteId) ?: return@withContext
            if (noteId.startsWith("local-")) return@withContext
            val account = store.current() ?: return@withContext
            val payload = com.anxdroid.tombonotes.domain.Presence(
                deviceId = store.deviceId(), userId = session.userId, name = account.email,
                device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                noteId = noteId, block = block, excerpt = excerpt.take(60), ts = System.currentTimeMillis(),
            )
            val owner = session.keyFor(note.organizationId)
            val request = CipherRequest(
                encryptedFor = session.userId,
                organizationId = note.organizationId,
                name = crypto.encryptString(com.anxdroid.tombonotes.domain.Presence.TITLE, owner),
                notes = crypto.encryptString(json.encodeToString(com.anxdroid.tombonotes.domain.Presence.serializer(), payload), owner),
            )
            val current = myPresence
            runCatching {
                if (current != null && current.second == note.organizationId) {
                    api.updateCipher(current.first, request)
                } else {
                    current?.let { runCatching { api.deletePermanently(it.first) } }
                    val created = if (note.organizationId != null) api.createOrgCipher(CipherCreateRequest(request, note.collectionIds))
                        else api.createCipher(request)
                    myPresence = created.id to note.organizationId
                }
            }.onFailure { myPresence = null }
        }
    }

    /** Rimuove la presenza di questo dispositivo (uscita dall'editor, blocco, background). */
    suspend fun clearPresence() = presenceMutex.withLock {
        withContext(Dispatchers.IO) {
            myPresence?.let { runCatching { api.deletePermanently(it.first) } }
            myPresence = null
        }
    }

    /** Pulizia delle presenze rimaste da sessioni precedenti di questo dispositivo (crash, kill). */
    private suspend fun cleanupOwnStalePresence() {
        val me = store.deviceId()
        val dao = databases.requireDao()
        allDecrypted.value.filter { it.title == com.anxdroid.tombonotes.domain.Presence.TITLE }.forEach { n ->
            val p = runCatching { json.decodeFromString<com.anxdroid.tombonotes.domain.Presence>(n.content) }.getOrNull()
            if (p != null && p.deviceId == me && n.id != myPresence?.first) {
                runCatching { api.deletePermanently(n.id) }
                dao.deleteCipher(n.id)
            }
        }
    }

    val folders: StateFlow<List<Folder>> = databases.db
        .flatMapLatest { db -> db?.dao()?.observeFolders() ?: flowOf(emptyList()) }
        .map { list ->
            if (!session.isUnlocked) emptyList()
            else list.mapNotNull { f ->
                crypto.decryptStringOrNull(f.encName, session.requireUserKey())?.let { Folder(f.id, it.trim('/')) }
            }.sortedBy { it.path.lowercase() }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    val organizations: StateFlow<List<Organization>> = databases.db
        .flatMapLatest { db -> db?.dao()?.observeOrganizations() ?: flowOf(emptyList()) }
        .map { list -> list.filter { it.enabled }.map { Organization(it.id, it.name, canManage = it.type == 0 || it.type == 1) }.sortedBy { it.name.lowercase() } }
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    val collections: StateFlow<List<NoteCollection>> = databases.db
        .flatMapLatest { db ->
            if (db == null) flowOf(emptyList())
            else combine(db.dao().observeCollections(), db.dao().observeOrganizations()) { cols, orgs ->
                val orgNames = orgs.associate { it.id to it.name }
                cols.mapNotNull { c ->
                    if (!session.hasOrgKey(c.organizationId)) return@mapNotNull null
                    val name = crypto.decryptStringOrNull(c.encName, session.keyFor(c.organizationId)) ?: return@mapNotNull null
                    NoteCollection(c.id, c.organizationId, orgNames[c.organizationId] ?: "", name.trim('/'), c.readOnly)
                }.sortedBy { it.path.lowercase() }
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    fun observeNote(id: String): Flow<Note?> = notes.map { list -> list.firstOrNull { it.id == id } }

    fun note(id: String): Note? = notes.value.firstOrNull { it.id == id }

    // ---------------------------------------------------------------------------------------
    // Ciclo di vita
    // ---------------------------------------------------------------------------------------

    /** Decifra (RSA) le chiavi delle organizzazioni salvate in cache. */
    suspend fun loadOrganizationKeys() = withContext(Dispatchers.Default) {
        val orgs = databases.requireDao().organizations()
        applyOrganizationKeys(orgs)
    }

    private fun applyOrganizationKeys(orgs: List<OrganizationEntity>) {
        val privateKey = runCatching { session.requirePrivateKey() }.getOrNull() ?: return
        val keys = orgs.mapNotNull { o ->
            val enc = o.encKey ?: return@mapNotNull null
            runCatching { o.id to crypto.decryptOrganizationKey(enc, privateKey) }.getOrNull()
        }.toMap()
        session.setOrganizationKeys(keys)
    }

    fun onLock() {
        pushJob?.cancel()
        notifications.stop()
        decryptCache.clear()
        serverBase.clear()
        _syncStatus.value = SyncStatus()
    }

    fun clearLocalFiles() {
        attachmentCacheDir.deleteRecursively()
        pendingDir.deleteRecursively()
        File(context.cacheDir, "export").deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------
    // Sync
    // ---------------------------------------------------------------------------------------

    suspend fun sync(): Result<Unit> = syncMutex.withLock {
        if (!session.isUnlocked) return Result.failure(IllegalStateException("Vault bloccato"))
        _syncStatus.value = _syncStatus.value.copy(syncing = true, error = null)
        val result = runCatching {
            withContext(Dispatchers.IO) {
                apiProvider.ensureFreshToken()
                pushPendingLocked()
                val response = api.sync()
                val dao = databases.requireDao()

                // Chiavi aggiornate (es. rotazione della user key da un altro client).
                response.profile.key?.let { store.updateProtectedUserKey(it) }
                response.profile.privateKey?.let { store.updateEncPrivateKey(it) }

                val orgs = response.profile.organizations.map { OrganizationEntity(it.id, it.name, it.key, it.enabled, it.type) }
                applyOrganizationKeys(orgs)

                val ciphers = response.ciphers.filter { it.type == SECURE_NOTE }.map { it.toEntity() }
                dao.replaceFromSync(
                    ciphers = ciphers,
                    folders = response.folders.map { FolderEntity(it.id, it.name, it.revisionDate) },
                    collections = response.collections.map { CollectionEntity(it.id, it.organizationId, it.name, it.readOnly) },
                    orgs = orgs,
                )
                pruneAttachmentCache(ciphers)
                runCatching { cleanupOwnStalePresence() }
                Unit
            }
        }
        _syncStatus.value = SyncStatus(
            syncing = false,
            lastSync = if (result.isSuccess) Instant.now() else _syncStatus.value.lastSync,
            error = result.exceptionOrNull()?.let(::describe),
        )
        result
    }

    /** Push con debounce: più modifiche ravvicinate producono una sola revisione sul server. */
    fun schedulePush(delayMs: Long = 1500) {
        pushJob?.cancel()
        pushJob = appScope.launch {
            delay(delayMs)
            syncMutex.withLock {
                runCatching { withContext(Dispatchers.IO) { pushPendingLocked() } }
                    .onFailure { e -> _syncStatus.value = _syncStatus.value.copy(error = describe(e)) }
            }
        }
    }

    private suspend fun pushPendingLocked() {
        if (!session.isUnlocked) return
        val dao = databases.requireDao()
        for (entity in dao.pendingCiphers()) {
            try {
                pushCipher(entity)
            } catch (e: HttpException) {
                if (e.code() == 400 && e.errorText().contains("out of date", ignoreCase = true)) {
                    resolveConflict(entity)
                } else if (e.code() == 404 && entity.pendingOp != PendingOp.UPSERT) {
                    dao.deleteCipher(entity.id)
                } else throw e
            }
        }
        for (att in dao.allPendingAttachments()) {
            val owner = dao.cipher(att.cipherId) ?: run { dropPending(att); continue }
            if (owner.isLocal) continue
            uploadPendingAttachment(att)
        }
    }

    private suspend fun pushCipher(e: CipherEntity) {
        val dao = databases.requireDao()
        val dto = json.decodeFromString<CipherDto>(e.json)
        when (e.pendingOp) {
            PendingOp.UPSERT, PendingOp.SOFT_DELETE -> {
                var server = if (e.isLocal) {
                    val req = dto.toRequest(lastKnown = null)
                    val created = if (dto.organizationId != null) {
                        api.createOrgCipher(CipherCreateRequest(req, dto.collectionIds))
                    } else api.createCipher(req)
                    // Server che ignorano `cipher.key` (Vaultwarden molto vecchi): ri-cifra con la chiave owner.
                    val fixed = if (dto.key != null && created.key == null) reencryptWithoutItemKey(created.id, dto) else created
                    dao.deleteCipher(e.id)
                    dao.reassignPendingAttachments(e.id, fixed.id)
                    _idChanges.tryEmit(e.id to fixed.id)
                    fixed
                } else {
                    api.updateCipher(e.id, dto.toRequest(lastKnown = e.serverRevisionDate))
                }
                if (e.pendingOp == PendingOp.SOFT_DELETE) {
                    api.softDelete(server.id)
                    server = api.getCipher(server.id)
                }
                dao.upsertCipher(server.toEntity())
            }
            PendingOp.RESTORE -> dao.upsertCipher(api.restore(e.id).toEntity())
            PendingOp.HARD_DELETE -> {
                if (!e.isLocal) api.deletePermanently(e.id)
                dao.deleteCipher(e.id)
                dao.pendingAttachments(e.id).forEach { dropPending(it) }
            }
        }
    }

    /**
     * Conflitto (nota modificata altrove): se conosciamo la base comune facciamo un merge a tre vie
     * e reinviamo il risultato; altrimenti la versione locale diventa una copia "(conflitto)".
     */
    private suspend fun resolveConflict(e: CipherEntity) {
        val dao = databases.requireDao()
        val server = api.getCipher(e.id)
        if (mergeWithServer(e, server)) return
        val local = decryptNote(e, emptyList()) ?: return
        dao.upsertCipher(server.toEntity())
        saveNote(
            NoteDraft(null, "${local.title} (conflitto)", local.content, local.folderId, local.organizationId,
                local.collectionIds, local.favorite, local.locked),
            push = false,
        )
    }

    /** Modifica arrivata in tempo reale da un altro dispositivo/utente. */
    private suspend fun onRemoteCipherChanged(id: String) = withContext(Dispatchers.IO) {
        val server = api.getCipher(id)
        if (server.type != SECURE_NOTE) return@withContext
        syncMutex.withLock {
            val dao = databases.requireDao()
            val local = dao.cipher(id)
            val before = local?.let { decryptNote(it, emptyList()) }
            emitChange(before, decryptNote(server.toEntity(), emptyList()))
            if (local == null || local.pendingOp == PendingOp.NONE) {
                dao.upsertCipher(server.toEntity())
            } else if (!mergeWithServer(local, server)) {
                dao.upsertCipher(server.toEntity()) // nessuna base nota: vince il server (raro)
            }
        }
    }

    private suspend fun onRemoteCipherDeleted(id: String) = withContext(Dispatchers.IO) {
        val dao = databases.requireDao()
        val local = dao.cipher(id) ?: return@withContext
        if (local.pendingOp == PendingOp.NONE) dao.deleteCipher(id)
        // Con modifiche locali non inviate la nota viene ricreata come nuova: nessuna perdita di testo.
        else dao.upsertCipher(local.copy(isLocal = true, pendingOp = PendingOp.UPSERT))
    }

    /**
     * Fonde le modifiche locali non ancora inviate con la nuova versione del server (diff3 per righe).
     * Restituisce false se manca la base comune.
     */
    private suspend fun mergeWithServer(local: CipherEntity, server: CipherDto): Boolean {
        val dao = databases.requireDao()
        val base = serverBase[local.id] ?: return false
        val localNote = decryptNote(local, dao.pendingAttachments(local.id)) ?: return false
        dao.upsertCipher(server.toEntity())
        val serverNote = decryptNote(server.toEntity(), emptyList()) ?: return false
        val merged = com.anxdroid.tombonotes.domain.TextMerge.merge3(base.second, localNote.content, serverNote.content)
        val title = if (localNote.title == base.first) serverNote.title else localNote.title
        saveNote(
            NoteDraft(local.id, title, merged.text, localNote.folderId, localNote.organizationId,
                localNote.collectionIds, localNote.favorite, localNote.locked),
            push = true,
        )
        _remoteMerges.tryEmit(local.id to merged.conflicts)
        return true
    }

    private suspend fun reencryptWithoutItemKey(serverId: String, dto: CipherDto): CipherDto {
        val owner = session.keyFor(dto.organizationId)
        val itemKey = crypto.resolveCipherKey(dto.key, owner)
        fun re(v: String?) = v?.let { crypto.encryptString(crypto.decryptString(it, itemKey), owner) }
        val plain = dto.copy(
            key = null,
            name = re(dto.name),
            notes = re(dto.notes),
            fields = dto.fields?.map { it.copy(name = re(it.name), value = re(it.value)) },
        )
        // Anche gli allegati in coda erano legati all'item key: ri-avvolgi chiave e nome.
        val dao = databases.requireDao()
        for (att in dao.pendingAttachments(dto.id)) {
            val attKey = crypto.unwrapKey(att.wrappedKey, itemKey)
            dao.upsertPendingAttachment(att.copy(
                wrappedKey = crypto.wrapKey(attKey, owner),
                encFileName = crypto.encryptString(att.fileName, owner),
            ))
        }
        val updated = api.updateCipher(serverId, plain.toRequest(lastKnown = null))
        return updated
    }

    // ---------------------------------------------------------------------------------------
    // CRUD note
    // ---------------------------------------------------------------------------------------

    /** Salva in locale (cifrato) e programma il push. Restituisce l'id (locale o server). */
    suspend fun saveNote(draft: NoteDraft, push: Boolean = true): String = withContext(Dispatchers.Default) {
        val dao = databases.requireDao()
        val existing = draft.id?.let { dao.cipher(it) }
        val oldDto = existing?.let { json.decodeFromString<CipherDto>(it.json) }
        val orgId = oldDto?.organizationId ?: draft.organizationId
        val owner = session.keyFor(orgId)

        val wrappedItemKey: String?
        val itemKey: SymmetricCryptoKey
        if (oldDto != null) {
            wrappedItemKey = oldDto.key
            itemKey = crypto.resolveCipherKey(oldDto.key, owner)
        } else {
            itemKey = crypto.generateSymmetricKey()
            wrappedItemKey = crypto.wrapKey(itemKey, owner)
        }

        val title = draft.title.trim().ifEmpty {
            NoteMarkup.preview(draft.content, 60).lineSequence().firstOrNull()?.trim()?.ifEmpty { null } ?: "Nota senza titolo"
        }
        val encNotes = draft.content.takeIf { it.isNotEmpty() }?.let { crypto.encryptString(it, itemKey) }
        if (encNotes != null && encNotes.length > MAX_ENCRYPTED_NOTES) {
            throw IllegalArgumentException("Testo troppo lungo per Vaultwarden (limite 10.000 caratteri cifrati): dividi la nota")
        }

        // Preserva i custom field non nostri, sostituisce il flag di blocco.
        val otherFields = oldDto?.fields.orEmpty().filter { f ->
            crypto.decryptStringOrNull(f.name, itemKey) != NoteMarkup.LOCK_FIELD
        }
        val fields = otherFields + if (draft.locked) listOf(
            FieldDto(type = FIELD_BOOLEAN, name = crypto.encryptString(NoteMarkup.LOCK_FIELD, itemKey), value = crypto.encryptString("true", itemKey))
        ) else emptyList()

        val now = Instant.now().toString()
        val id = existing?.id ?: "local-${UUID.randomUUID()}"
        val dto = (oldDto ?: CipherDto(
            id = id, type = SECURE_NOTE, revisionDate = now, creationDate = now,
            organizationId = orgId, collectionIds = draft.collectionIds,
        )).copy(
            name = crypto.encryptString(title, itemKey),
            notes = encNotes,
            fields = fields.ifEmpty { null },
            favorite = draft.favorite,
            folderId = draft.folderId,
            key = wrappedItemKey,
            revisionDate = now,
        )
        if (itemKey !== owner) itemKey.wipe()

        dao.upsertCipher(
            CipherEntity(
                id = id,
                organizationId = orgId,
                folderId = draft.folderId,
                favorite = draft.favorite,
                revisionDate = now,
                serverRevisionDate = existing?.serverRevisionDate,
                creationDate = dto.creationDate,
                deletedDate = dto.deletedDate,
                json = json.encodeToString(CipherDto.serializer(), dto),
                pendingOp = PendingOp.UPSERT,
                isLocal = existing?.isLocal ?: true,
            )
        )
        cleanupOrphanAttachments(id, draft.content)
        if (push) schedulePush()
        id
    }

    suspend fun setFavorite(id: String, favorite: Boolean) = mutate(id) { it.copy(favorite = favorite) }

    suspend fun moveToFolder(id: String, folderId: String?) = mutate(id) { it.copy(folderId = folderId) }

    private suspend fun mutate(id: String, change: (CipherDto) -> CipherDto) {
        val dao = databases.requireDao()
        val e = dao.cipher(id) ?: return
        val dto = change(json.decodeFromString<CipherDto>(e.json))
        dao.upsertCipher(e.copy(
            favorite = dto.favorite, folderId = dto.folderId,
            json = json.encodeToString(CipherDto.serializer(), dto),
            pendingOp = if (e.pendingOp == PendingOp.NONE) PendingOp.UPSERT else e.pendingOp,
        ))
        schedulePush()
    }

    /** Cestino (soft delete Bitwarden). */
    suspend fun trash(id: String) {
        val dao = databases.requireDao()
        val e = dao.cipher(id) ?: return
        val dto = json.decodeFromString<CipherDto>(e.json).copy(deletedDate = Instant.now().toString())
        dao.upsertCipher(e.copy(deletedDate = dto.deletedDate, json = json.encodeToString(CipherDto.serializer(), dto), pendingOp = PendingOp.SOFT_DELETE))
        schedulePush(0)
    }

    suspend fun restore(id: String) {
        val dao = databases.requireDao()
        val e = dao.cipher(id) ?: return
        val dto = json.decodeFromString<CipherDto>(e.json).copy(deletedDate = null)
        val op = if (e.isLocal) PendingOp.UPSERT else PendingOp.RESTORE
        dao.upsertCipher(e.copy(deletedDate = null, json = json.encodeToString(CipherDto.serializer(), dto), pendingOp = op))
        schedulePush(0)
    }

    suspend fun deleteForever(id: String) {
        val dao = databases.requireDao()
        val e = dao.cipher(id) ?: return
        dao.upsertCipher(e.copy(pendingOp = PendingOp.HARD_DELETE))
        schedulePush(0)
    }

    suspend fun emptyTrash() {
        notes.value.filter { it.isTrashed }.forEach { deleteForever(it.id) }
    }

    /**
     * Sposta una nota personale in un'organizzazione (condivisione) o cambia le collezioni di una
     * nota già condivisa. Operazione online: Bitwarden non consente di "de-condividere".
     */
    suspend fun assignToCollections(id: String, organizationId: String, collectionIds: List<String>) = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            pushPendingLocked()
            val dao = databases.requireDao()
            val e = dao.cipher(id) ?: throw IllegalArgumentException("Nota non trovata")
            if (e.isLocal) throw OfflineOperationException("Sincronizza la nota prima di condividerla")
            val dto = json.decodeFromString<CipherDto>(e.json)
            val updated = if (dto.organizationId == null) {
                val userKey = session.requireUserKey()
                val orgKey = session.keyFor(organizationId)
                val reencrypted = if (dto.key != null) {
                    // Con item key basta ri-avvolgerla: nomi, testo e allegati restano invariati.
                    val itemKey = crypto.resolveCipherKey(dto.key, userKey)
                    dto.copy(organizationId = organizationId, key = crypto.wrapKey(itemKey, orgKey)).also { itemKey.wipe() }
                } else {
                    if (!dto.attachments.isNullOrEmpty()) throw IllegalStateException("Nota legacy con allegati: non condivisibile da Tombo")
                    fun re(v: String?) = v?.let { crypto.encryptString(crypto.decryptString(it, userKey), orgKey) }
                    dto.copy(organizationId = organizationId, name = re(dto.name), notes = re(dto.notes),
                        fields = dto.fields?.map { it.copy(name = re(it.name), value = re(it.value)) })
                }
                val attachments2 = dto.attachments?.associate { it.id to Attachment2(it.fileName.orEmpty(), it.key) }
                api.shareCipher(id, CipherShareRequest(reencrypted.toRequest(e.serverRevisionDate).copy(attachments2 = attachments2), collectionIds))
            } else {
                if (dto.organizationId != organizationId) throw IllegalArgumentException("Impossibile spostare tra organizzazioni diverse")
                api.updateCollections(id, CollectionIdsRequest(collectionIds))
                api.getCipher(id)
            }
            dao.upsertCipher(updated.toEntity())
        }
    }

    // ---------------------------------------------------------------------------------------
    // Cartelle (personali; il separatore "/" crea la gerarchia)
    // ---------------------------------------------------------------------------------------

    suspend fun createFolder(path: String) = withContext(Dispatchers.IO) {
        val clean = path.split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
        require(clean.isNotEmpty()) { "Nome cartella vuoto" }
        val created = api.createFolder(FolderRequest(crypto.encryptString(clean, session.requireUserKey())))
        databases.requireDao().upsertFolder(FolderEntity(created.id, created.name, created.revisionDate))
    }

    /** Rinomina anche le sottocartelle (stesso prefisso), come fanno i client Bitwarden. */
    suspend fun renameFolder(folder: Folder, newPath: String) = withContext(Dispatchers.IO) {
        val clean = newPath.split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
        require(clean.isNotEmpty()) { "Nome cartella vuoto" }
        val key = session.requireUserKey()
        val dao = databases.requireDao()
        val affected = folders.value.filter { it.id == folder.id || it.path.startsWith(folder.path + "/") }
        for (f in affected) {
            val renamed = clean + f.path.removePrefix(folder.path)
            val updated = api.updateFolder(f.id, FolderRequest(crypto.encryptString(renamed, key)))
            dao.upsertFolder(FolderEntity(updated.id, updated.name, updated.revisionDate))
        }
    }

    suspend fun deleteFolder(folder: Folder) = withContext(Dispatchers.IO) {
        api.deleteFolder(folder.id)
        databases.requireDao().deleteFolder(folder.id)
        sync()
    }

    // ---------------------------------------------------------------------------------------
    // Allegati e disegni
    // ---------------------------------------------------------------------------------------

    suspend fun loadInk(noteId: String, inkId: String): InkDocument? =
        readAttachment(noteId, NoteMarkup.inkFileName(inkId))?.let { bytes ->
            withContext(Dispatchers.Default) { runCatching { InkDocument.decode(bytes) }.getOrNull() }
        }

    suspend fun saveInk(noteId: String, inkId: String, doc: InkDocument) =
        putAttachment(noteId, NoteMarkup.inkFileName(inkId), withContext(Dispatchers.Default) { doc.encode() })

    /** Restituisce i byte in chiaro dell'allegato (dalla coda locale, dalla cache cifrata o dal server). */
    suspend fun readAttachment(noteId: String, fileName: String): ByteArray? = withContext(Dispatchers.IO) {
        val dao = databases.requireDao()
        val e = dao.cipher(noteId) ?: return@withContext null
        val dto = json.decodeFromString<CipherDto>(e.json)
        val owner = session.keyFor(dto.organizationId)
        val itemKey = crypto.resolveCipherKey(dto.key, owner)

        dao.pendingAttachments(noteId).firstOrNull { it.fileName == fileName }?.let { p ->
            val attKey = crypto.unwrapKey(p.wrappedKey, itemKey)
            return@withContext crypto.decryptAttachment(File(p.encryptedPath).readBytes(), attKey)
        }

        val att = dto.attachments?.firstOrNull { crypto.decryptStringOrNull(it.fileName, itemKey) == fileName }
            ?: return@withContext null
        val cached = File(attachmentCacheDir, "${att.id}.bin")
        if (!cached.exists()) {
            val meta = api.getAttachment(dto.id, att.id)
            val url = meta.url ?: att.url ?: throw IOException("URL allegato mancante")
            val absolute = if (url.startsWith("http")) url else apiProvider.baseUrl!!.trimEnd('/') + "/" + url.trimStart('/')
            val tmp = File(attachmentCacheDir, "${att.id}.part")
            api.download(absolute).byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.renameTo(cached)
        }
        val attKey = att.key?.let { crypto.unwrapKey(it, itemKey) } ?: itemKey
        crypto.decryptAttachment(cached.readBytes(), attKey)
    }

    /**
     * Accoda un allegato (cifrato subito su disco con una chiave per-file) e ne programma l'upload.
     * Se esiste già un allegato con lo stesso nome (es. disegno modificato) verrà sostituito.
     */
    suspend fun putAttachment(noteId: String, fileName: String, plain: ByteArray) = withContext(Dispatchers.IO) {
        val dao = databases.requireDao()
        val e = dao.cipher(noteId) ?: throw IllegalArgumentException("Salva la nota prima di aggiungere allegati")
        val dto = json.decodeFromString<CipherDto>(e.json)
        val itemKey = crypto.resolveCipherKey(dto.key, session.keyFor(dto.organizationId))

        val previousPending = dao.pendingAttachments(noteId).firstOrNull { it.fileName == fileName }
        val replaces = previousPending?.replacesAttachmentId
            ?: dto.attachments?.firstOrNull { crypto.decryptStringOrNull(it.fileName, itemKey) == fileName }?.id
        previousPending?.let { dropPending(it) }

        val attKey = crypto.generateSymmetricKey()
        val encrypted = crypto.encryptAttachment(plain, attKey)
        val localName = UUID.randomUUID().toString()
        val file = File(pendingDir, "$localName.bin").apply { writeBytes(encrypted) }
        dao.upsertPendingAttachment(
            PendingAttachmentEntity(
                localName = localName,
                cipherId = noteId,
                fileName = fileName,
                encFileName = crypto.encryptString(fileName, itemKey),
                wrappedKey = crypto.wrapKey(attKey, itemKey),
                encryptedPath = file.absolutePath,
                encryptedSize = encrypted.size.toLong(),
                replacesAttachmentId = replaces,
            )
        )
        attKey.wipe()
        schedulePush(500)
    }

    suspend fun deleteAttachment(noteId: String, attachment: NoteAttachment) = withContext(Dispatchers.IO) {
        val dao = databases.requireDao()
        dao.pendingAttachments(noteId).firstOrNull { it.fileName == attachment.fileName }?.let { p ->
            dropPending(p)
            p.replacesAttachmentId?.let { api.deleteAttachment(noteId, it) }
        }
        attachment.id?.let { api.deleteAttachment(noteId, it) }
        if (dao.cipher(noteId)?.isLocal == false) refreshAttachmentsFromServer(noteId)
    }

    /**
     * Aggiorna la lista allegati dal server. Se la nota ha modifiche locali non inviate conserva il
     * JSON locale; in ogni caso aggiorna serverRevisionDate (gli allegati incrementano la revisione).
     */
    private suspend fun refreshAttachmentsFromServer(noteId: String) {
        val dao = databases.requireDao()
        val local = dao.cipher(noteId)
        val server = api.getCipher(noteId)
        if (local == null || local.pendingOp == PendingOp.NONE) {
            dao.upsertCipher(server.toEntity())
        } else {
            val merged = json.decodeFromString<CipherDto>(local.json).copy(attachments = server.attachments)
            dao.upsertCipher(local.copy(json = json.encodeToString(CipherDto.serializer(), merged), serverRevisionDate = server.revisionDate))
        }
    }

    private suspend fun uploadPendingAttachment(att: PendingAttachmentEntity) {
        val dao = databases.requireDao()
        val file = File(att.encryptedPath)
        if (!file.exists()) { dao.deletePendingAttachment(att.localName); return }
        val resp = api.createAttachment(att.cipherId, AttachmentUploadRequest(att.wrappedKey, att.encFileName, att.encryptedSize))
        val part = MultipartBody.Part.createFormData("data", att.encFileName, file.asRequestBody("application/octet-stream".toMediaType()))
        api.uploadAttachment(att.cipherId, resp.attachmentId, part)
        att.replacesAttachmentId?.let { old ->
            runCatching { api.deleteAttachment(att.cipherId, old) }
            File(attachmentCacheDir, "$old.bin").delete()
        }
        // Cache immediata del file cifrato: evita di riscaricarlo.
        file.copyTo(File(attachmentCacheDir, "${resp.attachmentId}.bin"), overwrite = true)
        dropPending(att)
        refreshAttachmentsFromServer(att.cipherId)
    }

    private suspend fun dropPending(att: PendingAttachmentEntity) {
        File(att.encryptedPath).delete()
        databases.requireDao().deletePendingAttachment(att.localName)
    }

    /** Disegni/immagini rimossi dal testo: elimina i relativi allegati (best effort). */
    private suspend fun cleanupOrphanAttachments(noteId: String, content: String) {
        val referenced = (NoteMarkup.INK.findAll(content) + NoteMarkup.IMG.findAll(content) + NoteMarkup.AUDIO.findAll(content))
            .map { it.groupValues[1] }.toSet()
        val note = note(noteId) ?: return
        val orphans = note.attachments.filter { a ->
            val id = a.fileName.substringBefore('.')
            val managed = a.fileName.endsWith(NoteMarkup.INK_EXT) || a.fileName.startsWith(IMG_PREFIX) ||
                a.fileName.startsWith(NoteMarkup.AUDIO_PREFIX)
            managed && id.removePrefix(IMG_PREFIX) !in referenced && id !in referenced &&
                id.removePrefix(NoteMarkup.AUDIO_PREFIX) !in referenced &&
                id.removePrefix(NoteMarkup.ANNOT_PREFIX) !in referenced
        }
        if (orphans.isEmpty()) return
        appScope.launch { orphans.forEach { runCatching { deleteAttachment(noteId, it) } } }
    }

    private fun pruneAttachmentCache(ciphers: List<CipherEntity>) {
        val live = ciphers.flatMap { c -> json.decodeFromString<CipherDto>(c.json).attachments.orEmpty().map { it.id } }.toSet()
        attachmentCacheDir.listFiles()?.forEach { f -> if (f.nameWithoutExtension !in live) f.delete() }
    }

    // ---------------------------------------------------------------------------------------
    // Decifratura / mapping
    // ---------------------------------------------------------------------------------------

    private fun decryptNote(e: CipherEntity, pendingAtt: List<PendingAttachmentEntity>): Note? {
        if (!session.isUnlocked) return null
        if (e.organizationId != null && !session.hasOrgKey(e.organizationId)) return null
        val stamp = "${e.revisionDate}|${e.pendingOp}|${e.deletedDate}|${e.favorite}|${e.folderId}|${pendingAtt.joinToString { it.localName }}|${e.json.hashCode()}"
        decryptCache[e.id]?.takeIf { it.first == stamp }?.let { return it.second }

        val note = runCatching {
            val dto = json.decodeFromString<CipherDto>(e.json)
            if (dto.type != SECURE_NOTE) return null
            val owner = session.keyFor(dto.organizationId)
            val key = crypto.resolveCipherKey(dto.key, owner)
            try {
                val locked = dto.fields.orEmpty().any {
                    crypto.decryptStringOrNull(it.name, key) == NoteMarkup.LOCK_FIELD &&
                        crypto.decryptStringOrNull(it.value, key) == "true"
                }
                val pendingNames = pendingAtt.map { it.fileName }.toSet()
                val serverAtt = dto.attachments.orEmpty().mapNotNull { a ->
                    val name = crypto.decryptStringOrNull(a.fileName, key) ?: return@mapNotNull null
                    if (name in pendingNames) null else NoteAttachment(a.id, name, a.size?.toLongOrNull() ?: 0, pending = false)
                }
                val localAtt = pendingAtt.map { NoteAttachment(null, it.fileName, it.encryptedSize, pending = true) }
                Note(
                    id = e.id,
                    organizationId = dto.organizationId,
                    folderId = dto.folderId,
                    collectionIds = dto.collectionIds,
                    title = crypto.decryptStringOrNull(dto.name, key) ?: "⚠ Impossibile decifrare",
                    content = crypto.decryptStringOrNull(dto.notes, key).orEmpty(),
                    favorite = dto.favorite,
                    locked = locked,
                    created = parseInstant(dto.creationDate) ?: parseInstant(dto.revisionDate) ?: Instant.EPOCH,
                    modified = parseInstant(dto.revisionDate) ?: Instant.EPOCH,
                    deleted = parseInstant(dto.deletedDate),
                    attachments = serverAtt + localAtt,
                    editable = dto.edit,
                    pendingSync = e.pendingOp != PendingOp.NONE || pendingAtt.isNotEmpty(),
                )
            } finally {
                if (key !== owner) key.wipe()
            }
        }.getOrNull() ?: return null
        decryptCache[e.id] = stamp to note
        if (e.pendingOp == PendingOp.NONE) serverBase[e.id] = note.title to note.content
        return note
    }

    private fun CipherDto.toEntity() = CipherEntity(
        id = id,
        organizationId = organizationId,
        folderId = folderId,
        favorite = favorite,
        revisionDate = revisionDate,
        serverRevisionDate = revisionDate,
        creationDate = creationDate,
        deletedDate = deletedDate,
        json = json.encodeToString(CipherDto.serializer(), this),
        pendingOp = PendingOp.NONE,
        isLocal = false,
    )

    private fun CipherDto.toRequest(lastKnown: String?) = CipherRequest(
        encryptedFor = session.userId,
        type = SECURE_NOTE,
        organizationId = organizationId,
        folderId = folderId,
        name = name ?: "",
        notes = notes,
        favorite = favorite,
        reprompt = reprompt,
        key = key,
        fields = fields,
        lastKnownRevisionDate = lastKnown,
    )

    private fun HttpException.errorText(): String = runCatching { response()?.errorBody()?.string() }.getOrNull().orEmpty()

    private fun describe(e: Throwable): String = when (e) {
        is HttpException -> if (e.code() == 401) "Sessione scaduta: effettua di nuovo il login" else "Errore server (${e.code()})"
        is IOException -> "Offline: le modifiche verranno inviate alla prossima sincronizzazione"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun parseInstant(s: String?): Instant? = s?.let {
        runCatching { Instant.parse(it) }.getOrNull() ?: runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull()
    }

    companion object {
        const val SECURE_NOTE = 2
        const val FIELD_BOOLEAN = 2
        const val MAX_ENCRYPTED_NOTES = 10_000
        const val IMG_PREFIX = "img-"
    }
}

/** Modifica remota rilevante per l'utente (notifiche). */
data class RemoteChange(val noteId: String, val title: String, val kind: Kind, val shared: Boolean, val locked: Boolean) {
    enum class Kind { Created, Edited, Trashed, Restored }
}
