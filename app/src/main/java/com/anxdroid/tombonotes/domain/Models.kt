package com.anxdroid.tombonotes.domain

import java.time.Instant

data class Note(
    val id: String,
    val organizationId: String?,
    val folderId: String?,
    val collectionIds: List<String>,
    val title: String,
    val content: String,
    val favorite: Boolean,
    val locked: Boolean,
    val created: Instant,
    val modified: Instant,
    val deleted: Instant?,
    val attachments: List<NoteAttachment>,
    val editable: Boolean,
    val pendingSync: Boolean,
) {
    val isShared get() = organizationId != null
    val isTrashed get() = deleted != null
    val hasDrawing get() = content.contains("[[ink:")
    val firstDrawingId: String? get() = NoteMarkup.INK.find(content)?.groupValues?.get(1)
}

data class NoteAttachment(
    /** Id server, null se ancora in coda di upload. */
    val id: String?,
    val fileName: String,
    val size: Long,
    val pending: Boolean,
)

data class Folder(val id: String, val path: String) {
    val name: String get() = path.substringAfterLast('/')
    val parentPath: String? get() = path.substringBeforeLast('/', "").ifEmpty { null }
}

data class Organization(val id: String, val name: String, val canManage: Boolean = false)

data class NoteCollection(
    val id: String,
    val organizationId: String,
    val organizationName: String,
    val path: String,
    val readOnly: Boolean,
) {
    val name: String get() = path.substringAfterLast('/')
}

/** Nodo dell'albero nel drawer (cartelle e collezioni supportano il separatore "/"). */
data class TreeNode<T>(
    val segment: String,
    val fullPath: String,
    val item: T?,
    val children: List<TreeNode<T>>,
)

fun <T> buildTree(items: List<T>, path: (T) -> String): List<TreeNode<T>> {
    data class Mutable(val segment: String, val fullPath: String, var item: T? = null, val children: MutableMap<String, Mutable> = sortedMapOf(String.CASE_INSENSITIVE_ORDER))

    val root = Mutable("", "")
    for (item in items) {
        val parts = path(item).split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) continue
        var node = root
        parts.forEachIndexed { i, part ->
            val full = parts.take(i + 1).joinToString("/")
            node = node.children.getOrPut(part) { Mutable(part, full) }
        }
        node.item = item
    }

    fun Mutable.freeze(): TreeNode<T> = TreeNode(segment, fullPath, item, children.values.map { it.freeze() })
    return root.children.values.map { it.freeze() }
}

/** Filtro attivo nella schermata principale. */
sealed interface NoteFilter {
    data object All : NoteFilter
    data object Favorites : NoteFilter
    data object Locked : NoteFilter
    data object Shared : NoteFilter
    data object Trash : NoteFilter
    data object Unfiled : NoteFilter
    /** Include le sottocartelle (path con prefisso "<path>/"). */
    data class InFolder(val path: String, val folderId: String?) : NoteFilter
    data class InCollection(val organizationId: String, val path: String, val collectionId: String?) : NoteFilter
}

/** Marcatori custom dentro `cipher.notes` (Markdown). */
object NoteMarkup {
    val INK = Regex("""\[\[ink:([A-Za-z0-9-]+)]]""")
    val IMG = Regex("""\[\[img:([A-Za-z0-9-]+)]]""")
    /** Nota audio nel punto del testo: allegato "audio-<id>.m4a". */
    val AUDIO = Regex("""\[\[audio:([A-Za-z0-9-]+)]]""")
    /** Posizione nel punto del testo: `[[geo:lat,lon]]` oppure `[[geo:lat,lon|etichetta]]` (mappa con puntatore). */
    val GEO = Regex("""\[\[geo:(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)(?:\|([^\]]*))?]]""")
    fun geoMarkup(lat: Double, lon: Double, label: String = "") =
        "[[geo:" + String.format(java.util.Locale.US, "%.6f,%.6f", lat, lon) +
            (label.replace(Regex("[\\[\\]|\n]+"), " ").trim().takeIf { it.isNotEmpty() }?.let { "|$it" } ?: "") + "]]"
    const val AUDIO_PREFIX = "audio-"
    fun audioFileName(id: String) = "$AUDIO_PREFIX$id.m4a"
    const val INK_EXT = ".tink"
    /** Nome del custom field Bitwarden che marca la nota come bloccata (biometria richiesta). */
    const val LOCK_FIELD = "tombo.locked"

    fun inkFileName(id: String) = "$id$INK_EXT"

    /** Annotazione a penna sopra una foto: livello vettoriale separato, l'immagine originale non cambia. */
    const val ANNOT_PREFIX = "annot-"
    fun annotationInkId(imageId: String) = "$ANNOT_PREFIX$imageId"

    /** Anteprima testuale per elenco/griglia: rimuove la sintassi Markdown. */
    fun preview(content: String, maxChars: Int = 280): String = content.lineSequence()
        .map { line ->
            line.replace(INK, "✎").replace(IMG, "🖼").replace(AUDIO, "🎤").replace(GEO, "📍")
                .replace(Regex("""^#{1,6}\s+"""), "")
                .replace(Regex("""^\s*- \[ ] """), "☐ ")
                .replace(Regex("""^\s*- \[[xX]] """), "☑ ")
                .replace(Regex("""^\s*[-*] """), "• ")
                .replace("**", "").replace("~~", "")
                .replace(Regex("""(?<!\*)\*(?!\*)"""), "")
        }
        .filter { it.isNotBlank() }
        .joinToString("\n")
        .take(maxChars)
}

/**
 * Presenza di un collaboratore su una nota (stile SharePoint/Office): chi, da quale dispositivo,
 * su quale riga (indice di blocco) e quando è stato visto l'ultima volta.
 */
@kotlinx.serialization.Serializable
data class Presence(
    val deviceId: String,
    val userId: String? = null,
    val name: String,
    val device: String,
    val noteId: String,
    val block: Int,
    val excerpt: String = "",
    val ts: Long,
) {
    val isFresh: Boolean get() = System.currentTimeMillis() - ts < STALE_MS
    val initials: String get() = name.substringBefore('@').split('.', '_', '-', ' ').filter { it.isNotBlank() }
        .take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }
    /** Colore stabile per utente (ARGB). */
    val colorArgb: Int get() = PALETTE[((userId ?: name).hashCode() and 0x7fffffff) % PALETTE.size]

    companion object {
        const val TITLE = "__tombo_presence"
        const val STALE_MS = 45_000L
        private val PALETTE = intArrayOf(
            0xFFE53935.toInt(), 0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFF8E24AA.toInt(),
            0xFFFB8C00.toInt(), 0xFF00897B.toInt(), 0xFFD81B60.toInt(), 0xFF3949AB.toInt(),
        )
    }
}
