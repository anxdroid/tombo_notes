package com.anxdroid.tombonotes.core.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.anxdroid.tombonotes.core.crypto.SymmetricCryptoKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Segreti custoditi dietro biometria. Chiamare [wipe] dopo l'uso. */
class VaultSecrets(
    val userId: String,
    val stretchedMasterKey: SymmetricCryptoKey,
    val refreshToken: CharArray,
) {
    fun wipe() {
        stretchedMasterKey.wipe()
        refreshToken.fill('\u0000')
    }

    override fun toString() = "VaultSecrets(userId=$userId, ****)"
}

data class PromptTexts(
    val title: String,
    val subtitle: String? = null,
    val negativeButton: String,
)

enum class BiometricAvailability { Available, NoneEnrolled, NoHardware, Unavailable, SecurityUpdateRequired }

sealed class BiometricVaultException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Nuova impronta/volto registrato o blocco schermo rimosso: serve di nuovo la master password. */
    class KeyInvalidated(cause: Throwable? = null) : BiometricVaultException("Biometric key invalidated", cause)
    class NotEnrolled : BiometricVaultException("Biometric unlock not enrolled")
    class UserCanceled : BiometricVaultException("Authentication canceled")
    class AuthError(val code: Int, message: String) : BiometricVaultException(message)
    class CorruptedBlob(cause: Throwable? = null) : BiometricVaultException("Encrypted vault blob is corrupted", cause)
}

/**
 * Protegge Stretched Master Key + refresh token con una chiave AES-256-GCM dell'Android Keystore
 * (StrongBox se disponibile) utilizzabile solo dopo autenticazione BIOMETRIC_STRONG per singola
 * operazione (timeout 0 → obbligo di CryptoObject: la biometria sblocca davvero la chiave, non
 * è un semplice controllo UI).
 *
 * Formato del blob su disco (`noBackupFilesDir/vault_biometric.bin`):
 * ```
 * [version:1][ivLen:1][iv][ciphertext+tag]
 * plaintext = [userId:UTF][encKey:32][macKey:32][refreshTokenLen:int][refreshToken:UTF-8]
 * ```
 * AAD = "tombo-vault-v1" lega il ciphertext a questo formato.
 *
 * Nota sulla rotazione del refresh token: con timeout 0 ogni nuova cifratura richiede un prompt.
 * Vaultwarden non ruota il refresh token di default; se il server lo ruota, chiamare [enroll]
 * di nuovo (o conservare il token aggiornato cifrato con la User Key nella cache Room).
 */
@Singleton
class BiometricVaultKeyManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) } }
    private val blobFile get() = AtomicFile(File(context.noBackupFilesDir, BLOB_FILE))

    fun availability(): BiometricAvailability =
        when (BiometricManager.from(context).canAuthenticate(BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> BiometricAvailability.Available
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> BiometricAvailability.NoneEnrolled
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> BiometricAvailability.NoHardware
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> BiometricAvailability.SecurityUpdateRequired
            else -> BiometricAvailability.Unavailable
        }

    fun isEnrolled(): Boolean = blobFile.baseFile.exists() && keyStore.containsAlias(KEY_ALIAS)

    /**
     * Abilita lo sblocco biometrico (dopo un login con master password riuscito).
     * Crea una chiave Keystore nuova, mostra il prompt e scrive il blob cifrato.
     */
    suspend fun enroll(activity: FragmentActivity, secrets: VaultSecrets, texts: PromptTexts) {
        disable()
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, createKey()) }
        val authed = authenticate(activity, cipher, texts)
        val plaintext = serialize(secrets)
        try {
            authed.updateAAD(AAD)
            val ciphertext = authed.doFinal(plaintext)
            writeBlob(authed.iv, ciphertext)
        } finally {
            plaintext.fill(0)
        }
    }

    /** Sblocca il vault: richiede biometria e restituisce i segreti in chiaro (in RAM). */
    suspend fun unlock(activity: FragmentActivity, texts: PromptTexts): VaultSecrets {
        val (iv, ciphertext) = readBlob()
        val cipher = decryptCipher(iv)
        val authed = authenticate(activity, cipher, texts)
        val plaintext = try {
            authed.updateAAD(AAD)
            authed.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw BiometricVaultException.CorruptedBlob(e)
        }
        try {
            return deserialize(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    /**
     * Ri-autenticazione per le note con flag "Blocca nota". Usa un CryptoObject sulla stessa chiave
     * (decifratura del blob) così l'esito è garantito dal TEE e non aggirabile via UI/hooking.
     * I segreti decifrati vengono azzerati immediatamente.
     */
    suspend fun confirmUserPresence(activity: FragmentActivity, texts: PromptTexts): Boolean = try {
        unlock(activity, texts).wipe()
        true
    } catch (e: BiometricVaultException.UserCanceled) {
        false
    }

    /** Disattiva lo sblocco biometrico (logout, cambio master password, opt-out). */
    suspend fun disable() = withContext(Dispatchers.IO) {
        blobFile.delete()
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    // ---------------------------------------------------------------------------------------

    private fun createKey(): SecretKey {
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true) // IV generato dal Keystore
            .setUserAuthenticationRequired(true)
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                } else {
                    // Android 10: -1 = autenticazione biometrica (classe forte) richiesta a ogni uso via CryptoObject.
                    @Suppress("DEPRECATION")
                    setUserAuthenticationValidityDurationSeconds(-1)
                }
            }
            .setInvalidatedByBiometricEnrollment(true)
            .apply {
                // API 28+: chiave utilizzabile solo a dispositivo sbloccato; StrongBox se presente.
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    setUnlockedDeviceRequired(true)
                    setIsStrongBoxBacked(strongBox)
                }
            }
            .build()

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        if (android.os.Build.VERSION.SDK_INT < 28) {
            generator.init(spec(strongBox = false)) // Android 8: TEE (StrongBox non esiste)
            return generator.generateKey()
        }
        return try {
            generator.init(spec(strongBox = true))
            generator.generateKey()
        } catch (e: java.security.GeneralSecurityException) {
            // StrongBoxUnavailableException (API 28) o altri errori del chip: ripiega sul TEE.
            generator.init(spec(strongBox = false))
            generator.generateKey()
        } catch (e: java.security.ProviderException) {
            generator.init(spec(strongBox = false))
            generator.generateKey()
        }
    }

    private suspend fun decryptCipher(iv: ByteArray): Cipher = try {
        val key = keyStore.getKey(KEY_ALIAS, null) as? SecretKey ?: throw BiometricVaultException.NotEnrolled()
        Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv)) }
    } catch (e: KeyPermanentlyInvalidatedException) {
        disable()
        throw BiometricVaultException.KeyInvalidated(e)
    } catch (e: UnrecoverableKeyException) {
        disable()
        throw BiometricVaultException.KeyInvalidated(e)
    }

    private suspend fun authenticate(activity: FragmentActivity, cipher: Cipher, texts: PromptTexts): Cipher =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val prompt = BiometricPrompt(
                    activity,
                    ContextCompat.getMainExecutor(activity),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            val c = result.cryptoObject?.cipher
                            if (c == null) {
                                cont.resumeWithException(BiometricVaultException.AuthError(-1, "Missing CryptoObject"))
                            } else {
                                cont.resume(c)
                            }
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (!cont.isActive) return
                            val error = when (errorCode) {
                                BiometricPrompt.ERROR_USER_CANCELED,
                                BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                                BiometricPrompt.ERROR_CANCELED -> BiometricVaultException.UserCanceled()
                                else -> BiometricVaultException.AuthError(errorCode, errString.toString())
                            }
                            cont.resumeWithException(error)
                        }
                        // onAuthenticationFailed: tentativo non riconosciuto, il prompt resta aperto.
                    },
                )
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle(texts.title)
                    .apply { texts.subtitle?.let(::setSubtitle) }
                    .setNegativeButtonText(texts.negativeButton)
                    .setAllowedAuthenticators(BIOMETRIC_STRONG)
                    .setConfirmationRequired(false)
                    .build()
                prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
                cont.invokeOnCancellation { prompt.cancelAuthentication() }
            }
        }

    private suspend fun writeBlob(iv: ByteArray, ciphertext: ByteArray) = withContext(Dispatchers.IO) {
        val file = blobFile
        val out = file.startWrite()
        try {
            DataOutputStream(out).apply {
                writeByte(BLOB_VERSION)
                writeByte(iv.size)
                write(iv)
                write(ciphertext)
                flush()
            }
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private suspend fun readBlob(): Pair<ByteArray, ByteArray> = withContext(Dispatchers.IO) {
        val file = blobFile
        if (!file.baseFile.exists()) throw BiometricVaultException.NotEnrolled()
        try {
            val bytes = file.readFully()
            if (bytes.size < 2 || bytes[0].toInt() != BLOB_VERSION) throw BiometricVaultException.CorruptedBlob()
            val ivLen = bytes[1].toInt() and 0xFF
            if (ivLen != GCM_IV_BYTES || bytes.size < 2 + ivLen + GCM_TAG_BITS / 8) throw BiometricVaultException.CorruptedBlob()
            bytes.copyOfRange(2, 2 + ivLen) to bytes.copyOfRange(2 + ivLen, bytes.size)
        } catch (e: java.io.IOException) {
            throw BiometricVaultException.CorruptedBlob(e)
        }
    }

    private fun serialize(s: VaultSecrets): ByteArray {
        val token = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(s.refreshToken))
        val tokenBytes = ByteArray(token.remaining()).also { token.get(it) }
        val keyBytes = s.stretchedMasterKey.toBytes()
        val buffer = ByteArrayOutputStream()
        try {
            DataOutputStream(buffer).apply {
                writeUTF(s.userId)
                write(keyBytes)
                writeInt(tokenBytes.size)
                write(tokenBytes)
                flush()
            }
            return buffer.toByteArray()
        } finally {
            tokenBytes.fill(0)
            keyBytes.fill(0)
            if (token.hasArray()) token.array().fill(0)
        }
    }

    private fun deserialize(plaintext: ByteArray): VaultSecrets = try {
        DataInputStream(plaintext.inputStream()).run {
            val userId = readUTF()
            val keyBytes = ByteArray(64).also(::readFully)
            val tokenLen = readInt()
            if (tokenLen !in 1..16_384) throw BiometricVaultException.CorruptedBlob()
            val tokenBytes = ByteArray(tokenLen).also(::readFully)
            val chars = Charsets.UTF_8.decode(java.nio.ByteBuffer.wrap(tokenBytes))
            val token = CharArray(chars.remaining()).also { chars.get(it) }
            if (chars.hasArray()) chars.array().fill('\u0000')
            val key = SymmetricCryptoKey.fromBytes(keyBytes)
            keyBytes.fill(0)
            tokenBytes.fill(0)
            VaultSecrets(userId, key, token)
        }
    } catch (e: java.io.IOException) {
        throw BiometricVaultException.CorruptedBlob(e)
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "tombo_vault_biometric_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val GCM_IV_BYTES = 12
        const val BLOB_FILE = "vault_biometric.bin"
        const val BLOB_VERSION = 1
        val AAD = "tombo-vault-v1".toByteArray()
    }
}
