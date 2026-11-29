package com.anxdroid.tombonotes.data.local

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.anxdroid.tombonotes.core.crypto.KdfConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.accountDataStore by preferencesDataStore(name = "account")

/**
 * Stato persistente dell'account. Contiene solo dati pubblici o già cifrati E2E
 * (EncString): nessun segreto in chiaro tocca il disco.
 */
data class StoredAccount(
    val serverUrl: String,
    val customCaPem: String?,
    val email: String,
    val userId: String,
    val kdf: KdfConfig,
    val protectedUserKey: String,
    val encPrivateKey: String?,
    /** Refresh token cifrato con la User Key (EncString): sopravvive alle rotazioni del token. */
    val encRefreshToken: String?,
)

enum class ViewMode { List, Grid }
enum class SortOrder { Modified, Created, Title }

data class UiPrefs(
    val viewMode: ViewMode = ViewMode.Grid,
    val sortOrder: SortOrder = SortOrder.Modified,
    val autoLockMinutes: Int = 5,
    val fingerDrawing: Boolean = false,
    val biometricEnabled: Boolean = false,
    /** L'utente ha scelto "Non chiedere più" alla proposta di sblocco con impronta. */
    val biometricOfferDismissed: Boolean = false,
    /** Notifica le modifiche fatte su altri dispositivi o da collaboratori. */
    val changeNotifications: Boolean = true,
)

@Singleton
class AccountStore @Inject constructor(@ApplicationContext private val context: Context) {
    private val store get() = context.accountDataStore

    val account: Flow<StoredAccount?> = store.data.map { it.toAccount() }
    val prefs: Flow<UiPrefs> = store.data.map { p ->
        UiPrefs(
            viewMode = p[VIEW_MODE]?.let { runCatching { ViewMode.valueOf(it) }.getOrNull() } ?: ViewMode.Grid,
            sortOrder = p[SORT]?.let { runCatching { SortOrder.valueOf(it) }.getOrNull() } ?: SortOrder.Modified,
            autoLockMinutes = p[AUTO_LOCK] ?: 5,
            fingerDrawing = p[FINGER_DRAWING] ?: false,
            biometricEnabled = p[BIOMETRIC] ?: false,
            biometricOfferDismissed = p[BIOMETRIC_OFFER_DISMISSED] ?: false,
            changeNotifications = p[CHANGE_NOTIFICATIONS] ?: true,
        )
    }

    suspend fun current(): StoredAccount? = account.first()
    suspend fun currentPrefs(): UiPrefs = prefs.first()

    /** Ultimi server, email e CA usati (conservati anche dopo il logout per comodità). */
    suspend fun lastServer(): Triple<String?, String?, String?> = store.data.first().let { Triple(it[SERVER], it[EMAIL], it[CA_PEM]) }

    suspend fun save(account: StoredAccount) = store.edit { p ->
        p[SERVER] = account.serverUrl
        if (account.customCaPem != null) p[CA_PEM] = account.customCaPem else p.remove(CA_PEM)
        p[EMAIL] = account.email
        p[USER_ID] = account.userId
        when (val k = account.kdf) {
            is KdfConfig.Pbkdf2Sha256 -> { p[KDF] = 0; p[KDF_IT] = k.iterations; p.remove(KDF_MEM); p.remove(KDF_PAR) }
            is KdfConfig.Argon2id -> { p[KDF] = 1; p[KDF_IT] = k.iterations; p[KDF_MEM] = k.memoryMiB; p[KDF_PAR] = k.parallelism }
        }
        p[USER_KEY] = account.protectedUserKey
        account.encPrivateKey?.let { p[PRIVATE_KEY] = it }
        account.encRefreshToken?.let { p[REFRESH] = it }
        p[LOGGED_IN] = true
    }

    suspend fun updateEncPrivateKey(value: String) = store.edit { it[PRIVATE_KEY] = value }
    suspend fun updateProtectedUserKey(value: String) = store.edit { it[USER_KEY] = value }
    suspend fun updateEncRefreshToken(value: String) = store.edit { it[REFRESH] = value }

    suspend fun deviceId(): String {
        store.data.first()[DEVICE_ID]?.let { return it }
        val id = UUID.randomUUID().toString()
        store.edit { it[DEVICE_ID] = id }
        return id
    }

    suspend fun setViewMode(v: ViewMode) = store.edit { it[VIEW_MODE] = v.name }
    suspend fun setSortOrder(v: SortOrder) = store.edit { it[SORT] = v.name }
    suspend fun setAutoLockMinutes(v: Int) = store.edit { it[AUTO_LOCK] = v }
    suspend fun setFingerDrawing(v: Boolean) = store.edit { it[FINGER_DRAWING] = v }
    suspend fun setBiometricEnabled(v: Boolean) = store.edit { it[BIOMETRIC] = v }
    suspend fun setBiometricOfferDismissed(v: Boolean) = store.edit { it[BIOMETRIC_OFFER_DISMISSED] = v }
    suspend fun setChangeNotifications(v: Boolean) = store.edit { it[CHANGE_NOTIFICATIONS] = v }

    /** Logout: conserva server/email (comodità al prossimo login) e il deviceId. */
    suspend fun clearAccount() = store.edit { p ->
        listOf(USER_ID, KDF, KDF_IT, KDF_MEM, KDF_PAR, USER_KEY, PRIVATE_KEY, REFRESH, LOGGED_IN, BIOMETRIC)
            .forEach { p.remove(it) }
    }

    private fun Preferences.toAccount(): StoredAccount? {
        if (this[LOGGED_IN] != true) return null
        val kdf = when (this[KDF]) {
            1 -> KdfConfig.Argon2id(this[KDF_IT] ?: return null, this[KDF_MEM] ?: return null, this[KDF_PAR] ?: return null)
            else -> KdfConfig.Pbkdf2Sha256(this[KDF_IT] ?: return null)
        }
        return StoredAccount(
            serverUrl = this[SERVER] ?: return null,
            customCaPem = this[CA_PEM],
            email = this[EMAIL] ?: return null,
            userId = this[USER_ID] ?: return null,
            kdf = kdf,
            protectedUserKey = this[USER_KEY] ?: return null,
            encPrivateKey = this[PRIVATE_KEY],
            encRefreshToken = this[REFRESH],
        )
    }

    private companion object {
        val SERVER = stringPreferencesKey("server_url")
        val CA_PEM = stringPreferencesKey("custom_ca_pem")
        val EMAIL = stringPreferencesKey("email")
        val USER_ID = stringPreferencesKey("user_id")
        val KDF = intPreferencesKey("kdf")
        val KDF_IT = intPreferencesKey("kdf_iterations")
        val KDF_MEM = intPreferencesKey("kdf_memory")
        val KDF_PAR = intPreferencesKey("kdf_parallelism")
        val USER_KEY = stringPreferencesKey("protected_user_key")
        val PRIVATE_KEY = stringPreferencesKey("enc_private_key")
        val REFRESH = stringPreferencesKey("enc_refresh_token")
        val LOGGED_IN = booleanPreferencesKey("logged_in")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val VIEW_MODE = stringPreferencesKey("view_mode")
        val SORT = stringPreferencesKey("sort_order")
        val AUTO_LOCK = intPreferencesKey("auto_lock_minutes")
        val FINGER_DRAWING = booleanPreferencesKey("finger_drawing")
        val BIOMETRIC = booleanPreferencesKey("biometric_enabled")
        val BIOMETRIC_OFFER_DISMISSED = booleanPreferencesKey("biometric_offer_dismissed")
        val CHANGE_NOTIFICATIONS = booleanPreferencesKey("change_notifications")
    }
}
