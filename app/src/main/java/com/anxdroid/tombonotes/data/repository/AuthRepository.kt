package com.anxdroid.tombonotes.data.repository

import android.content.Context
import android.os.Build
import androidx.fragment.app.FragmentActivity
import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoException
import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoManager
import com.anxdroid.tombonotes.core.crypto.KdfConfig
import com.anxdroid.tombonotes.core.crypto.SymmetricCryptoKey
import com.anxdroid.tombonotes.core.security.BiometricVaultException
import com.anxdroid.tombonotes.core.security.BiometricVaultKeyManager
import com.anxdroid.tombonotes.core.security.PromptTexts
import com.anxdroid.tombonotes.core.security.VaultSecrets
import com.anxdroid.tombonotes.core.session.VaultSession
import com.anxdroid.tombonotes.core.session.VaultState
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.local.StoredAccount
import com.anxdroid.tombonotes.data.local.db.DatabaseProvider
import com.anxdroid.tombonotes.data.remote.ApiProvider
import com.anxdroid.tombonotes.data.remote.ServerConfigException
import com.anxdroid.tombonotes.data.remote.TokenManager
import com.anxdroid.tombonotes.data.remote.dto.PreloginRequest
import com.anxdroid.tombonotes.data.remote.dto.TokenErrorResponse
import com.anxdroid.tombonotes.data.remote.dto.TwoFactorEmailRequest
import com.anxdroid.tombonotes.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import java.io.IOException
import java.util.Base64
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLException

sealed interface LoginResult {
    data object Success : LoginResult
    /** Provider: 0 = app Authenticator (TOTP), 1 = email. */
    data class TwoFactorRequired(val providers: List<Int>) : LoginResult
    data class Error(val message: String) : LoginResult
}

/** Twofactor providers supportati in UI. */
object TwoFactorProvider {
    const val AUTHENTICATOR = 0
    const val EMAIL = 1
}

@Singleton
class AuthRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val crypto: BitwardenCryptoManager,
    private val session: VaultSession,
    private val store: AccountStore,
    private val apiProvider: ApiProvider,
    private val tokens: TokenManager,
    private val databases: DatabaseProvider,
    private val biometric: BiometricVaultKeyManager,
    private val notes: NotesRepository,
    private val notifications: com.anxdroid.tombonotes.data.remote.NotificationsClient,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    /** Stato intermedio tra password e codice 2FA, per non ripetere il KDF (Argon2 è costoso). */
    private class PendingLogin(
        val serverUrl: String, val caPem: String?, val email: String,
        val kdf: KdfConfig, val masterKey: ByteArray, val passwordHash: String,
    )

    @Volatile private var pending: PendingLogin? = null

    /** true = mostrare la proposta "Sblocca con l'impronta" (dopo un accesso con master password). */
    private val _offerBiometric = kotlinx.coroutines.flow.MutableStateFlow(false)
    val offerBiometric: kotlinx.coroutines.flow.StateFlow<Boolean> = _offerBiometric

    private suspend fun maybeOfferBiometric() {
        _offerBiometric.value = biometric.availability() == com.anxdroid.tombonotes.core.security.BiometricAvailability.Available &&
            !(store.currentPrefs().biometricEnabled && biometric.isEnrolled()) &&
            !store.currentPrefs().biometricOfferDismissed
    }

    suspend fun dismissBiometricOffer(forever: Boolean) {
        _offerBiometric.value = false
        if (forever) store.setBiometricOfferDismissed(true)
    }

    /** Note con "Blocca nota" già sbloccate in questa sessione (azzerate al lock del vault). */
    private val unlockedNotes: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    suspend fun initialize() {
        val account = store.current()
        if (account == null) {
            session.setState(VaultState.NoAccount)
        } else {
            runCatching { apiProvider.configure(account.serverUrl, account.customCaPem) }
            session.setState(VaultState.Locked)
        }
    }

    suspend fun lastServerAndEmail(): Triple<String?, String?, String?> = store.lastServer()

    // ---------------------------------------------------------------------------------------
    // Login
    // ---------------------------------------------------------------------------------------

    suspend fun login(
        serverUrl: String,
        email: String,
        password: CharArray,
        customCaPem: String?,
    ): LoginResult = try {
        clearPending()
        apiProvider.configure(serverUrl, customCaPem)
        val normalizedEmail = email.trim().lowercase()
        val pre = apiProvider.api.prelogin(PreloginRequest(normalizedEmail))
        val kdf = KdfConfig.fromPrelogin(pre.kdf, pre.kdfIterations, pre.kdfMemory, pre.kdfParallelism)
        val masterKey = crypto.deriveMasterKey(password, normalizedEmail, kdf)
        val hash = crypto.hashMasterPassword(masterKey, password)
        pending = PendingLogin(apiProvider.baseUrl!!, customCaPem, normalizedEmail, kdf, masterKey, hash)
        requestToken(twoFactorCode = null, provider = null, remember = false)
    } catch (e: Exception) {
        clearPending()
        LoginResult.Error(e.userMessage())
    } finally {
        password.fill('\u0000')
    }

    suspend fun submitTwoFactor(code: String, provider: Int, remember: Boolean): LoginResult = try {
        requestToken(code.trim().replace(" ", ""), provider, remember)
    } catch (e: Exception) {
        LoginResult.Error(e.userMessage())
    }

    suspend fun sendTwoFactorEmail(): Result<Unit> = runCatching {
        val p = pending ?: error("Nessun login in corso")
        apiProvider.api.sendEmailLogin(TwoFactorEmailRequest(p.email, p.passwordHash))
    }

    fun cancelLogin() = clearPending()

    private suspend fun requestToken(twoFactorCode: String?, provider: Int?, remember: Boolean): LoginResult {
        val p = pending ?: return LoginResult.Error("Nessun login in corso")
        val fields = buildMap {
            put("grant_type", "password")
            put("username", p.email)
            put("password", p.passwordHash)
            put("scope", "api offline_access")
            put("client_id", "mobile")
            put("deviceType", "0")
            put("deviceIdentifier", store.deviceId())
            put("deviceName", "Tombo Notes (${Build.MODEL})")
            if (twoFactorCode != null && provider != null) {
                put("twoFactorToken", twoFactorCode)
                put("twoFactorProvider", provider.toString())
                put("twoFactorRemember", if (remember) "1" else "0")
            }
        }
        val authEmail = Base64.getUrlEncoder().withoutPadding().encodeToString(p.email.toByteArray())
        val response = try {
            apiProvider.api.token(fields, authEmail)
        } catch (e: HttpException) {
            val body = e.response()?.errorBody()?.string().orEmpty()
            val err = runCatching { apiProvider.json.decodeFromString<TokenErrorResponse>(body) }.getOrNull()
            val providers = err?.twoFactorProviders?.mapNotNull { it.toIntOrNull() }
            if (!providers.isNullOrEmpty()) return LoginResult.TwoFactorRequired(providers)
            val msg = err?.errorModel?.message ?: err?.errorDescription
            return LoginResult.Error(msg ?: if (e.code() == 400) "Credenziali non valide" else "Errore server (${e.code()})")
        }

        tokens.set(response)
        val stretched = crypto.stretchMasterKey(p.masterKey)
        val protectedKey = response.key ?: return LoginResult.Error("Il server non ha restituito la chiave dell'account")
        val userKey = crypto.decryptUserKey(protectedKey, stretched, p.masterKey)
        val privateKey = response.privateKey?.let { crypto.decryptPrivateKey(it, userKey) }
        val userId = jwtSubject(response.accessToken) ?: return LoginResult.Error("Token non valido")
        val refresh = response.refreshToken ?: return LoginResult.Error("Il server non ha restituito un refresh token")

        // Cambio utente sullo stesso device: elimina la cache del precedente.
        store.current()?.takeIf { it.userId != userId }?.let { old ->
            databases.delete(old.userId)
            biometric.disable()
            store.setBiometricEnabled(false)
        }

        store.save(
            StoredAccount(
                serverUrl = p.serverUrl,
                customCaPem = p.caPem,
                email = p.email,
                userId = userId,
                kdf = p.kdf,
                protectedUserKey = protectedKey,
                encPrivateKey = response.privateKey,
                encRefreshToken = crypto.encryptString(refresh, userKey),
            )
        )
        clearPending()
        finishUnlock(userId, userKey, stretched, privateKey, refresh)
        maybeOfferBiometric()
        return LoginResult.Success
    }

    // ---------------------------------------------------------------------------------------
    // Sblocco
    // ---------------------------------------------------------------------------------------

    /** Sblocco offline: la verifica della password è il MAC della Protected Symmetric Key. */
    suspend fun unlockWithPassword(password: CharArray): Result<Unit> = runCatching {
        val account = store.current() ?: error("Nessun account")
        val masterKey = crypto.deriveMasterKey(password, account.email, account.kdf)
        try {
            val stretched = crypto.stretchMasterKey(masterKey)
            val userKey = try {
                crypto.decryptUserKey(account.protectedUserKey, stretched, masterKey)
            } catch (e: BitwardenCryptoException) {
                stretched.wipe()
                throw IllegalArgumentException("Master password errata")
            }
            unlockFromKeys(account, userKey, stretched, fallbackRefresh = null)
            maybeOfferBiometric()
        } finally {
            masterKey.fill(0)
            password.fill('\u0000')
        }
    }

    suspend fun unlockWithBiometric(activity: FragmentActivity): Result<Unit> = runCatching {
        val account = store.current() ?: error("Nessun account")
        val secrets = try {
            biometric.unlock(activity, PromptTexts("Sblocca Tombo Notes", account.email, "Usa master password"))
        } catch (e: BiometricVaultException.KeyInvalidated) {
            store.setBiometricEnabled(false)
            throw IllegalStateException("Biometria modificata: inserisci la master password e riattiva lo sblocco biometrico")
        }
        try {
            if (secrets.userId != account.userId) error("Dati biometrici di un altro account")
            val stretched = SymmetricCryptoKey(secrets.stretchedMasterKey.encKey, secrets.stretchedMasterKey.macKey)
            val userKey = crypto.decryptUserKey(account.protectedUserKey, stretched)
            unlockFromKeys(account, userKey, stretched, fallbackRefresh = String(secrets.refreshToken))
        } finally {
            secrets.wipe()
        }
    }

    fun isBiometricEnrolled() = biometric.isEnrolled()
    fun biometricAvailability() = biometric.availability()

    suspend fun enableBiometric(activity: FragmentActivity): Result<Unit> = runCatching {
        val userId = session.userId ?: error("Vault bloccato")
        val stretched = session.stretchedMasterKey() ?: error("Sblocca con la master password per attivare la biometria")
        val refresh = tokens.refreshToken ?: error("Sessione non valida")
        val secrets = VaultSecrets(userId, SymmetricCryptoKey(stretched.encKey, stretched.macKey), refresh.toCharArray())
        try {
            biometric.enroll(activity, secrets, PromptTexts("Attiva sblocco con impronta", "Appoggia il dito sul sensore", "Annulla"))
            store.setBiometricEnabled(true)
            _offerBiometric.value = false
        } finally {
            secrets.wipe()
        }
    }

    suspend fun disableBiometric() {
        biometric.disable()
        store.setBiometricEnabled(false)
    }

    // ---------------------------------------------------------------------------------------
    // "Blocca nota"
    // ---------------------------------------------------------------------------------------

    fun isNoteUnlocked(noteId: String) = noteId in unlockedNotes

    suspend fun unlockNoteWithBiometric(activity: FragmentActivity, noteId: String): Boolean {
        val ok = runCatching {
            biometric.confirmUserPresence(activity, PromptTexts("Apri nota bloccata", null, "Annulla"))
        }.getOrDefault(false)
        if (ok) unlockedNotes += noteId
        return ok
    }

    suspend fun unlockNoteWithPassword(noteId: String, password: CharArray): Boolean {
        val ok = verifyMasterPassword(password)
        if (ok) unlockedNotes += noteId
        return ok
    }

    /** La nota è stata appena bloccata dall'utente che la sta modificando: resta aperta fino al lock. */
    fun unlockNoteSession(noteId: String) {
        unlockedNotes += noteId
    }

    fun relockNote(noteId: String) {
        unlockedNotes -= noteId
    }

    suspend fun verifyMasterPassword(password: CharArray): Boolean {
        val account = store.current() ?: return false
        val masterKey = crypto.deriveMasterKey(password, account.email, account.kdf)
        password.fill('\u0000')
        return try {
            val stretched = crypto.stretchMasterKey(masterKey)
            crypto.decryptUserKey(account.protectedUserKey, stretched, masterKey).wipe()
            stretched.wipe()
            true
        } catch (e: BitwardenCryptoException) {
            false
        } finally {
            masterKey.fill(0)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Lock / logout
    // ---------------------------------------------------------------------------------------

    fun lock() {
        if (session.state.value != VaultState.Unlocked) return
        notes.onLock()
        unlockedNotes.clear()
        tokens.onRefreshTokenRotated = null
        tokens.clear()
        databases.close()
        session.lock(hasAccount = true)
    }

    suspend fun logout() {
        // Best effort: invia le modifiche pendenti prima di cancellare la cache.
        if (session.isUnlocked) runCatching { notes.sync() }
        val account = store.current()
        notes.onLock()
        unlockedNotes.clear()
        tokens.clear()
        account?.let { databases.delete(it.userId) }
        notes.clearLocalFiles()
        biometric.disable()
        store.clearAccount()
        session.lock(hasAccount = false)
    }

    // ---------------------------------------------------------------------------------------

    private suspend fun unlockFromKeys(
        account: StoredAccount,
        userKey: SymmetricCryptoKey,
        stretched: SymmetricCryptoKey,
        fallbackRefresh: String?,
    ) {
        apiProvider.configure(account.serverUrl, account.customCaPem)
        val privateKey = account.encPrivateKey?.let { crypto.decryptPrivateKey(it, userKey) }
        val refresh = account.encRefreshToken?.let { crypto.decryptStringOrNull(it, userKey) } ?: fallbackRefresh
        finishUnlock(account.userId, userKey, stretched, privateKey, refresh)
    }

    private suspend fun finishUnlock(
        userId: String,
        userKey: SymmetricCryptoKey,
        stretched: SymmetricCryptoKey,
        privateKey: ByteArray?,
        refreshToken: String?,
    ) {
        session.unlock(userId, userKey, stretched, privateKey)
        refreshToken?.let(tokens::setRefreshToken)
        tokens.onRefreshTokenRotated = { rotated ->
            runCatching { store.updateEncRefreshToken(crypto.encryptString(rotated, session.requireUserKey())) }
        }
        databases.open(userId, userKey)
        notes.loadOrganizationKeys()
        session.markUnlocked()
        appScope.launch { notes.sync() }
        notifications.start(appScope, store.deviceId()) // modifiche in tempo reale dagli altri dispositivi
    }

    private fun clearPending() {
        pending?.masterKey?.fill(0)
        pending = null
    }

    private fun jwtSubject(jwt: String): String? = runCatching {
        val payload = jwt.split('.')[1]
        val json = String(Base64.getUrlDecoder().decode(payload.padEnd((payload.length + 3) / 4 * 4, '=')))
        apiProvider.json.parseToJsonElement(json).jsonObject["sub"]?.jsonPrimitive?.content
    }.getOrNull()

    private fun Exception.userMessage(): String = when (this) {
        is ServerConfigException -> message ?: "Configurazione server non valida"
        is SSLException -> when {
            generateSequence(this as Throwable) { it.cause }.any {
                it is java.security.cert.CertificateNotYetValidException || it is java.security.cert.CertificateExpiredException ||
                    it.message?.contains("not yet valid", true) == true || it.message?.contains("expired", true) == true
            } -> "Certificato del server scaduto o non ancora valido: controlla che data e ora del dispositivo siano corrette (Data e ora automatiche)."
            else -> "Errore TLS: certificato del server non attendibile. Importa la CA del server, oppure controlla data e ora del dispositivo."
        }
        is java.net.SocketTimeoutException, is java.net.ConnectException ->
            "Server non raggiungibile. Se è sulla rete locale, consenti a Tombo l'accesso ai dispositivi nelle vicinanze/rete locale (Impostazioni app → Autorizzazioni)."
        is IOException -> "Server non raggiungibile: ${message ?: javaClass.simpleName}"
        is HttpException -> "Errore server (${code()})"
        is BitwardenCryptoException -> "Errore crittografico: master password errata o dati corrotti"
        else -> message ?: javaClass.simpleName
    }
}
