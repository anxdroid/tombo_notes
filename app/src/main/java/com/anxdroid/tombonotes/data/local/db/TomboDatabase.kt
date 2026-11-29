package com.anxdroid.tombonotes.data.local.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoManager
import com.anxdroid.tombonotes.core.crypto.SymmetricCryptoKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import javax.inject.Inject
import javax.inject.Singleton

/** Stato di sincronizzazione locale di un record. */
object PendingOp {
    const val NONE = 0
    const val UPSERT = 1      // creare/aggiornare sul server
    const val SOFT_DELETE = 2
    const val RESTORE = 3
    const val HARD_DELETE = 4
}

/**
 * Cipher così come arriva dal server (JSON con campi EncString): la cache è doppiamente
 * protetta, E2E a livello di campo + SQLCipher sull'intero file.
 */
@Entity(tableName = "ciphers", indices = [Index("folderId"), Index("organizationId")])
data class CipherEntity(
    @PrimaryKey val id: String,
    val organizationId: String?,
    val folderId: String?,
    val favorite: Boolean,
    val revisionDate: String,
    /** Ultima revisione nota dal server: inviata come lastKnownRevisionDate per rilevare conflitti. */
    val serverRevisionDate: String?,
    val creationDate: String?,
    val deletedDate: String?,
    val json: String,
    val pendingOp: Int = PendingOp.NONE,
    /** true se l'id è locale (nota creata offline, non ancora sul server). */
    val isLocal: Boolean = false,
)

@Entity(tableName = "folders")
data class FolderEntity(
    @PrimaryKey val id: String,
    val encName: String,
    val revisionDate: String?,
)

@Entity(tableName = "collections", indices = [Index("organizationId")])
data class CollectionEntity(
    @PrimaryKey val id: String,
    val organizationId: String,
    val encName: String,
    val readOnly: Boolean,
)

@Entity(tableName = "organizations")
data class OrganizationEntity(
    @PrimaryKey val id: String,
    val name: String,
    val encKey: String?,
    val enabled: Boolean,
    /** Ruolo dell'utente: 0 owner, 1 admin, 2 user, 3 manager. */
    val type: Int = 2,
)

/** Allegato in attesa di upload (es. disegno creato offline). Il file su disco è già cifrato. */
@Entity(tableName = "pending_attachments", indices = [Index("cipherId")])
data class PendingAttachmentEntity(
    @PrimaryKey val localName: String,
    val cipherId: String,
    /** Nome in chiaro (dentro SQLCipher) per risolvere i riferimenti [[ink:..]] / [[img:..]]. */
    val fileName: String,
    val encFileName: String,
    val wrappedKey: String,
    val encryptedPath: String,
    val encryptedSize: Long,
    /** Allegato server da eliminare dopo l'upload (sostituzione di un disegno modificato). */
    val replacesAttachmentId: String? = null,
)

@Dao
interface VaultDao {
    @Query("SELECT * FROM ciphers")
    fun observeCiphers(): Flow<List<CipherEntity>>

    @Query("SELECT * FROM ciphers WHERE id = :id")
    suspend fun cipher(id: String): CipherEntity?

    @Query("SELECT * FROM ciphers WHERE pendingOp != 0")
    suspend fun pendingCiphers(): List<CipherEntity>

    @Upsert
    suspend fun upsertCipher(c: CipherEntity)

    @Query("DELETE FROM ciphers WHERE id = :id")
    suspend fun deleteCipher(id: String)

    @Query("DELETE FROM ciphers WHERE pendingOp = 0")
    suspend fun deleteSyncedCiphers()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCiphers(list: List<CipherEntity>)

    @Query("SELECT * FROM folders")
    fun observeFolders(): Flow<List<FolderEntity>>

    @Upsert
    suspend fun upsertFolder(f: FolderEntity)

    @Query("DELETE FROM folders WHERE id = :id")
    suspend fun deleteFolder(id: String)

    @Query("SELECT * FROM collections")
    fun observeCollections(): Flow<List<CollectionEntity>>

    @Query("SELECT * FROM organizations")
    suspend fun organizations(): List<OrganizationEntity>

    @Query("SELECT * FROM organizations")
    fun observeOrganizations(): Flow<List<OrganizationEntity>>

    @Query("SELECT * FROM pending_attachments WHERE cipherId = :cipherId")
    suspend fun pendingAttachments(cipherId: String): List<PendingAttachmentEntity>

    @Query("SELECT * FROM pending_attachments")
    fun observePendingAttachments(): Flow<List<PendingAttachmentEntity>>

    @Query("SELECT * FROM pending_attachments")
    suspend fun allPendingAttachments(): List<PendingAttachmentEntity>

    @Upsert
    suspend fun upsertPendingAttachment(a: PendingAttachmentEntity)

    @Query("DELETE FROM pending_attachments WHERE localName = :localName")
    suspend fun deletePendingAttachment(localName: String)

    @Query("UPDATE pending_attachments SET cipherId = :newId WHERE cipherId = :oldId")
    suspend fun reassignPendingAttachments(oldId: String, newId: String)

    @Transaction
    suspend fun replaceFromSync(
        ciphers: List<CipherEntity>,
        folders: List<FolderEntity>,
        collections: List<CollectionEntity>,
        orgs: List<OrganizationEntity>,
    ) {
        val pendingIds = pendingCiphers().map { it.id }.toSet()
        deleteSyncedCiphers()
        insertCiphers(ciphers.filter { it.id !in pendingIds })
        clearFolders(); insertFolders(folders)
        clearCollections(); insertCollections(collections)
        clearOrganizations(); insertOrganizations(orgs)
    }

    @Query("DELETE FROM folders") suspend fun clearFolders()
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertFolders(list: List<FolderEntity>)
    @Query("DELETE FROM collections") suspend fun clearCollections()
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertCollections(list: List<CollectionEntity>)
    @Query("DELETE FROM organizations") suspend fun clearOrganizations()
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertOrganizations(list: List<OrganizationEntity>)
}

@Database(
    entities = [CipherEntity::class, FolderEntity::class, CollectionEntity::class, OrganizationEntity::class, PendingAttachmentEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class TomboDatabase : RoomDatabase() {
    abstract fun dao(): VaultDao
}

/**
 * Apre il DB SQLCipher per l'utente corrente. La passphrase è una raw key derivata dalla User Key
 * (HKDF-Expand info="tombo-room-db-v1"): il DB è leggibile solo a vault sbloccato e non richiede
 * altri segreti su disco. Formato raw `x'<hex>'` → nessun PBKDF2 interno di SQLCipher all'apertura.
 */
@Singleton
class DatabaseProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val crypto: BitwardenCryptoManager,
) {
    private val _db = MutableStateFlow<TomboDatabase?>(null)
    val db: StateFlow<TomboDatabase?> = _db.asStateFlow()

    fun requireDao(): VaultDao = _db.value?.dao() ?: throw IllegalStateException("Database not open")

    @Synchronized
    fun open(userId: String, userKey: SymmetricCryptoKey) {
        if (_db.value != null) return
        System.loadLibrary("sqlcipher")
        val raw = crypto.hkdfExpand(userKey.encKey, "tombo-room-db-v1".toByteArray(), 32)
        val passphrase = ("x'" + raw.joinToString("") { "%02x".format(it) } + "'").toByteArray()
        raw.fill(0)
        val database = Room.databaseBuilder(context, TomboDatabase::class.java, dbName(userId))
            .openHelperFactory(SupportOpenHelperFactory(passphrase))
            .fallbackToDestructiveMigration(dropAllTables = true) // è una cache: si ricostruisce col sync
            .build()
        // Nota: la factory conserva il riferimento e apre il DB in modo lazy: non azzerare `passphrase` qui.
        _db.value = database
    }

    @Synchronized
    fun close() {
        _db.value?.close()
        _db.value = null
    }

    fun delete(userId: String) {
        close()
        context.deleteDatabase(dbName(userId))
    }

    private fun dbName(userId: String) = "tombo-$userId.db"
}
