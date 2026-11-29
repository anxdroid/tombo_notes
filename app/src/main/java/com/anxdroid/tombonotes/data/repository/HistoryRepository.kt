package com.anxdroid.tombonotes.data.repository

import android.os.Build
import com.anxdroid.tombonotes.BuildConfig
import com.anxdroid.tombonotes.core.session.VaultSession
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.remote.ApiProvider
import com.anxdroid.tombonotes.domain.NoteMarkup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class NoteVersion(
    val id: String,
    val timestamp: String,
    val userId: String?,
    val userEmail: String?,
    val device: String,
    val appVersion: String,
    /** IP locali del dispositivo al momento del salvataggio (l'IP pubblico lo conosce solo il server). */
    val ips: List<String>,
    /** save | merge | restore | edit-session */
    val reason: String,
    val title: String,
    val content: String,
    /** inkId → sha256 del file .tink in quella versione (i byte sono in [HistoryFile.blobs]). */
    val inks: Map<String, String> = emptyMap(),
)

@Serializable
data class HistoryFile(
    val v: Int = 1,
    val entries: List<NoteVersion> = emptyList(),
    /** sha256 → .tink in Base64 (deduplicati tra versioni). */
    val blobs: Map<String, String> = emptyMap(),
)

/** Evento registrato da Vaultwarden (solo note di organizzazione con eventi abilitati). */
data class ServerAuditEvent(val date: String, val type: Int, val ip: String?, val userId: String?, val device: Int?)

/**
 * Time machine delle note: versioni complete (testo + disegni) con metadati di chi/quando/dove,
 * salvate come allegato cifrato della nota stessa, quindi sincronizzate e protette E2E.
 */
@Singleton
class HistoryRepository @Inject constructor(
    private val notes: NotesRepository,
    private val session: VaultSession,
    private val store: AccountStore,
    private val apiProvider: ApiProvider,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()

    suspend fun load(noteId: String): HistoryFile = withContext(Dispatchers.IO) {
        notes.readAttachment(noteId, FILE_NAME)?.let { runCatching { json.decodeFromString<HistoryFile>(String(it)) }.getOrNull() }
            ?: HistoryFile()
    }

    /**
     * Registra una versione se il contenuto è cambiato rispetto all'ultima. Rilegge lo storico più
     * recente (anche se scritto da un altro dispositivo) e unisce le voci per id prima di salvarlo.
     */
    suspend fun record(noteId: String, reason: String): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val note = notes.note(noteId) ?: return@withContext false
            val current = load(noteId)
            val inkIds = NoteMarkup.INK.findAll(note.content).map { it.groupValues[1] }.toList() +
                NoteMarkup.IMG.findAll(note.content).map { NoteMarkup.annotationInkId(it.groupValues[1]) }.toList()
            val blobs = current.blobs.toMutableMap()
            val inkHashes = inkIds.mapNotNull { inkId ->
                val bytes = notes.readAttachment(noteId, NoteMarkup.inkFileName(inkId)) ?: return@mapNotNull null
                val sha = sha256(bytes)
                blobs.putIfAbsent(sha, Base64.getEncoder().encodeToString(bytes))
                inkId to sha
            }.toMap()
            val last = current.entries.maxByOrNull { it.timestamp }
            if (last != null && last.title == note.title && last.content == note.content && last.inks == inkHashes) return@withContext false

            val account = store.current()
            val entry = NoteVersion(
                id = UUID.randomUUID().toString(),
                timestamp = Instant.now().toString(),
                userId = session.userId,
                userEmail = account?.email,
                device = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})",
                appVersion = BuildConfig.VERSION_NAME,
                ips = localIps(),
                reason = reason,
                title = note.title,
                content = note.content,
                inks = inkHashes,
            )
            val entries = (current.entries + entry).distinctBy { it.id }.sortedBy { it.timestamp }.takeLast(MAX_VERSIONS)
            val referenced = entries.flatMap { it.inks.values }.toSet()
            val file = HistoryFile(entries = entries, blobs = blobs.filterKeys { it in referenced })
            notes.putAttachment(noteId, FILE_NAME, json.encodeToString(HistoryFile.serializer(), file).toByteArray())
            true
        }
    }

    /** Disegno di una certa versione (dai blob dello storico). */
    fun inkBytes(file: HistoryFile, version: NoteVersion, inkId: String): ByteArray? =
        version.inks[inkId]?.let { file.blobs[it] }?.let { Base64.getDecoder().decode(it) }

    /**
     * Eventi lato server (data, IP pubblico, utente, dispositivo) per le note di organizzazione:
     * richiede eventi abilitati su Vaultwarden (ORG_EVENTS_ENABLED) e permessi adeguati.
     */
    suspend fun serverEvents(noteId: String): List<ServerAuditEvent> = withContext(Dispatchers.IO) {
        val note = notes.note(noteId) ?: return@withContext emptyList()
        if (note.organizationId == null) return@withContext emptyList()
        runCatching {
            val client = apiProvider.okHttpClient()
            val url = apiProvider.baseUrl + "api/ciphers/$noteId/events?start=2000-01-01T00:00:00Z&end=${Instant.now()}"
            client.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val root = json.parseToJsonElement(resp.body.string()).jsonObject
                (root["data"] ?: root["Data"])?.jsonArray?.map { e ->
                    val o = e.jsonObject
                    ServerAuditEvent(
                        date = o.str("date") ?: "",
                        type = o.str("type")?.toIntOrNull() ?: 0,
                        ip = o.str("ipAddress"),
                        userId = o.str("actingUserId"),
                        device = o.str("device")?.toIntOrNull(),
                    )
                }.orEmpty()
            }
        }.getOrDefault(emptyList())
    }

    private fun JsonObject.str(k: String) = (this[k] ?: this[k.replaceFirstChar { it.uppercase() }])
        ?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }?.takeIf { it != "null" }

    private fun localIps(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress.orEmpty() }
    }.getOrDefault(emptyList())

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    companion object {
        const val FILE_NAME = "__tombo_history.json"
        const val MAX_VERSIONS = 100

        /** Nomi degli eventi Bitwarden più comuni per le note. */
        fun eventName(type: Int) = when (type) {
            1100 -> "Creata"; 1101 -> "Modificata"; 1102 -> "Eliminata definitivamente"
            1103 -> "Allegato aggiunto"; 1104 -> "Allegato eliminato"; 1105 -> "Spostata in organizzazione"
            1106 -> "Collezioni modificate"; 1107 -> "Visualizzata"; 1115 -> "Spostata nel cestino"; 1116 -> "Ripristinata"
            else -> "Evento $type"
        }
    }
}
