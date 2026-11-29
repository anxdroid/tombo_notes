package com.anxdroid.tombonotes.core.crypto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Implementazione del protocollo crittografico client-side di Bitwarden/Vaultwarden.
 *
 * Gerarchia delle chiavi:
 * ```
 * master password + email ──KDF(PBKDF2 | Argon2id)──▶ Master Key (32B)
 *   ├─ PBKDF2(masterKey, salt=password, 1)  ──▶ masterPasswordHash (login)
 *   └─ HKDF-Expand("enc"/"mac")             ──▶ Stretched Master Key (32+32B)
 *          └─ decrypt(profile.key, type 2)  ──▶ User Key (64B)
 *                ├─ decrypt(profile.privateKey) ──▶ RSA private key (PKCS#8)
 *                │      └─ RSA-OAEP(organization.key) ──▶ Org Key (64B)
 *                └─ (cipher.key opzionale) ──▶ Item Key ──▶ name / notes / fields / attachments
 * ```
 *
 * Tutti i metodi sono puri (nessuno stato): la custodia delle chiavi in memoria spetta
 * a un `VaultSession` separato, che deve azzerarle al lock.
 */
@Singleton
class BitwardenCryptoManager @Inject constructor(
    private val argon2: Argon2idHasher,
) {
    private val random = SecureRandom()

    // ---------------------------------------------------------------------------------------
    // KDF / autenticazione
    // ---------------------------------------------------------------------------------------

    /**
     * Deriva la Master Key (32 byte). Operazione CPU/memory-bound: gira su [Dispatchers.Default].
     * L'array [password] NON viene azzerato: è responsabilità del chiamante.
     */
    suspend fun deriveMasterKey(password: CharArray, email: String, kdf: KdfConfig): ByteArray =
        withContext(Dispatchers.Default) {
            val salt = normalizeEmail(email).toByteArray(Charsets.UTF_8)
            when (kdf) {
                is KdfConfig.Pbkdf2Sha256 -> {
                    // Su Android "PBKDF2WithHmacSHA256" codifica i char in UTF-8 (come i client Bitwarden).
                    val spec = PBEKeySpec(password, salt, kdf.iterations, 256)
                    try {
                        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
                    } finally {
                        spec.clearPassword()
                    }
                }

                is KdfConfig.Argon2id -> {
                    val pwBytes = password.toUtf8Bytes()
                    try {
                        argon2.hash(
                            password = pwBytes,
                            salt = sha256(salt), // Bitwarden usa SHA-256(email) come salt Argon2
                            iterations = kdf.iterations,
                            memoryKiB = kdf.memoryMiB * 1024,
                            parallelism = kdf.parallelism,
                            outputLength = 32,
                        )
                    } finally {
                        pwBytes.fill(0)
                    }
                }
            }
        }

    /**
     * Hash della master password da inviare a `/identity/connect/token` (campo `password`).
     * PBKDF2-SHA256(password = masterKey, salt = masterPassword, iterations = purpose.iterations).
     */
    fun hashMasterPassword(
        masterKey: ByteArray,
        password: CharArray,
        purpose: HashPurpose = HashPurpose.ServerAuthorization,
    ): String {
        val pwBytes = password.toUtf8Bytes()
        try {
            val hash = pbkdf2Sha256(masterKey, pwBytes, purpose.iterations, 32)
            return Base64.getEncoder().encodeToString(hash)
        } finally {
            pwBytes.fill(0)
        }
    }

    /** Stretched Master Key: HKDF-Expand(PRK = masterKey, info = "enc" | "mac", L = 32). */
    fun stretchMasterKey(masterKey: ByteArray): SymmetricCryptoKey {
        require(masterKey.size == 32) { "Master key must be 32 bytes" }
        val enc = hkdfExpand(masterKey, "enc".toByteArray(), 32)
        val mac = hkdfExpand(masterKey, "mac".toByteArray(), 32)
        return SymmetricCryptoKey(enc, mac).also { enc.fill(0); mac.fill(0) }
    }

    /**
     * Decifra la Protected Symmetric Key (`Key` nella risposta del token / `profile.key` di /sync)
     * ottenendo la User Key a 64 byte.
     *
     * @param stretchedMasterKey usata per EncString type 2 (caso standard).
     * @param legacyMasterKey    Master Key grezza, necessaria solo per account molto vecchi (type 0).
     */
    fun decryptUserKey(
        protectedSymmetricKey: String,
        stretchedMasterKey: SymmetricCryptoKey,
        legacyMasterKey: ByteArray? = null,
    ): SymmetricCryptoKey {
        val enc = EncString.parse(protectedSymmetricKey)
        val raw = when (enc) {
            is EncString.AesCbc256HmacSha256 -> decryptBytes(enc, stretchedMasterKey)
            is EncString.AesCbc256 -> {
                val mk = legacyMasterKey ?: throw BitwardenCryptoException("Legacy user key requires raw master key")
                decryptBytes(enc, SymmetricCryptoKey(mk, null))
            }
            is EncString.Rsa -> throw BitwardenCryptoException("User key cannot be RSA-encrypted")
        }
        try {
            if (raw.size != 64) throw BitwardenCryptoException("Unexpected user key length ${raw.size}")
            return SymmetricCryptoKey.fromBytes(raw)
        } finally {
            raw.fill(0)
        }
    }

    /** Decifra `profile.privateKey` → chiave privata RSA in formato PKCS#8 DER. */
    fun decryptPrivateKey(encryptedPrivateKey: String, userKey: SymmetricCryptoKey): ByteArray =
        decryptBytes(EncString.parse(encryptedPrivateKey), userKey)

    /** Decifra la chiave di un'organizzazione (`profile.organizations[].key`, tipicamente type 4). */
    fun decryptOrganizationKey(encryptedOrgKey: String, privateKeyPkcs8: ByteArray): SymmetricCryptoKey {
        val enc = EncString.parse(encryptedOrgKey) as? EncString.Rsa
            ?: throw BitwardenCryptoException("Organization key must be RSA-encrypted")
        val raw = rsaDecrypt(enc, loadPrivateKey(privateKeyPkcs8))
        try {
            return SymmetricCryptoKey.fromBytes(raw)
        } finally {
            raw.fill(0)
        }
    }

    /**
     * Risolve la chiave effettiva di un cipher: se `cipher.key` è presente (item key, client ≥ 2024)
     * va decifrata con la chiave dell'owner (user o org); altrimenti si usa direttamente quest'ultima.
     */
    fun resolveCipherKey(cipherKey: String?, ownerKey: SymmetricCryptoKey): SymmetricCryptoKey {
        if (cipherKey.isNullOrBlank()) return ownerKey
        val raw = decryptBytes(EncString.parse(cipherKey), ownerKey)
        try {
            return SymmetricCryptoKey.fromBytes(raw)
        } finally {
            raw.fill(0)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Cifratura simmetrica (EncString type 2)
    // ---------------------------------------------------------------------------------------

    fun encryptString(plaintext: String, key: SymmetricCryptoKey): String =
        encryptBytes(plaintext.toByteArray(Charsets.UTF_8), key).serialize()

    fun decryptString(encString: String, key: SymmetricCryptoKey): String {
        val bytes = decryptBytes(EncString.parse(encString), key)
        try {
            return String(bytes, Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
    }

    /** Variante tollerante per il sync: un singolo campo corrotto non deve bloccare l'intero vault. */
    fun decryptStringOrNull(encString: String?, key: SymmetricCryptoKey): String? =
        encString?.let { runCatching { decryptString(it, key) }.getOrNull() }

    fun encryptBytes(plaintext: ByteArray, key: SymmetricCryptoKey): EncString.AesCbc256HmacSha256 {
        val macKey = key.macKey ?: throw BitwardenCryptoException("Refusing to encrypt without MAC key")
        val iv = randomBytes(16)
        val data = aesCbc(Cipher.ENCRYPT_MODE, key.encKey, iv, plaintext)
        val mac = hmacSha256(macKey, iv, data)
        return EncString.AesCbc256HmacSha256(iv, data, mac)
    }

    fun decryptBytes(enc: EncString, key: SymmetricCryptoKey): ByteArray = when (enc) {
        is EncString.AesCbc256HmacSha256 -> {
            val macKey = key.macKey ?: throw BitwardenCryptoException("Key has no MAC component")
            val expected = hmacSha256(macKey, enc.iv, enc.data)
            // Encrypt-then-MAC: verifica a tempo costante PRIMA di decifrare (no padding oracle).
            if (!MessageDigest.isEqual(expected, enc.mac)) throw BitwardenCryptoException("MAC verification failed")
            aesCbc(Cipher.DECRYPT_MODE, key.encKey, enc.iv, enc.data)
        }
        is EncString.AesCbc256 -> {
            if (key.macKey != null) throw BitwardenCryptoException("Unauthenticated EncString rejected for MAC key")
            aesCbc(Cipher.DECRYPT_MODE, key.encKey, enc.iv, enc.data)
        }
        is EncString.Rsa -> throw BitwardenCryptoException("Use RSA APIs for type ${enc.type}")
    }

    // ---------------------------------------------------------------------------------------
    // Allegati (EncArrayBuffer: [type=2][iv 16][mac 32][ciphertext])
    // ---------------------------------------------------------------------------------------

    /** Genera una nuova chiave simmetrica casuale da 64 byte (item key / attachment key). */
    fun generateSymmetricKey(): SymmetricCryptoKey {
        val raw = randomBytes(64)
        return SymmetricCryptoKey.fromBytes(raw).also { raw.fill(0) }
    }

    fun encryptAttachment(fileBytes: ByteArray, attachmentKey: SymmetricCryptoKey): ByteArray {
        val enc = encryptBytes(fileBytes, attachmentKey)
        return ByteBuffer.allocate(1 + 16 + 32 + enc.data.size)
            .put(2.toByte()).put(enc.iv).put(enc.mac).put(enc.data)
            .array()
    }

    fun decryptAttachment(encryptedFile: ByteArray, attachmentKey: SymmetricCryptoKey): ByteArray {
        if (encryptedFile.size < 1 + 16 + 32 + 16) throw BitwardenCryptoException("Attachment too short")
        if (encryptedFile[0].toInt() != 2) throw BitwardenCryptoException("Unsupported attachment type ${encryptedFile[0]}")
        val enc = EncString.AesCbc256HmacSha256(
            iv = encryptedFile.copyOfRange(1, 17),
            mac = encryptedFile.copyOfRange(17, 49),
            data = encryptedFile.copyOfRange(49, encryptedFile.size),
        )
        return decryptBytes(enc, attachmentKey)
    }

    /** Chiave per-allegato cifrata con la chiave del cipher (campo `key` di POST /attachment/v2). */
    fun wrapKey(keyToWrap: SymmetricCryptoKey, wrappingKey: SymmetricCryptoKey): String {
        val raw = keyToWrap.toBytes()
        try {
            return encryptBytes(raw, wrappingKey).serialize()
        } finally {
            raw.fill(0)
        }
    }

    fun unwrapKey(wrapped: String, wrappingKey: SymmetricCryptoKey): SymmetricCryptoKey =
        resolveCipherKey(wrapped, wrappingKey)

    // ---------------------------------------------------------------------------------------
    // RSA
    // ---------------------------------------------------------------------------------------

    /** Cifra con la chiave pubblica di un altro utente (es. conferma membro di un'organizzazione). */
    fun rsaEncrypt(plaintext: ByteArray, publicKeySpki: ByteArray, oaepSha256: Boolean = false): String {
        val pub: PublicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(publicKeySpki))
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
        cipher.init(Cipher.ENCRYPT_MODE, pub, oaepSpec(oaepSha256))
        return EncString.Rsa(if (oaepSha256) 3 else 4, cipher.doFinal(plaintext)).serialize()
    }

    /** Chiave pubblica SPKI derivata dalla privata PKCS#8 (CRT contiene modulo ed esponente pubblico). */
    fun derivePublicKey(privateKeyPkcs8: ByteArray): ByteArray {
        val priv = loadPrivateKey(privateKeyPkcs8) as? java.security.interfaces.RSAPrivateCrtKey
            ?: throw BitwardenCryptoException("Private key is not RSA CRT")
        val spec = java.security.spec.RSAPublicKeySpec(priv.modulus, priv.publicExponent)
        return KeyFactory.getInstance("RSA").generatePublic(spec).encoded
    }

    /** Nuova coppia RSA-2048 (chiavi di organizzazione): restituisce (SPKI, PKCS#8). */
    fun generateRsaKeyPair(): Pair<ByteArray, ByteArray> {
        val kp = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048, random) }.generateKeyPair()
        return kp.public.encoded to kp.private.encoded
    }

    /** Impronta leggibile di una chiave pubblica, da confrontare a voce prima di confermare un membro. */
    fun publicKeyFingerprint(publicKeySpki: ByteArray): String =
        sha256(publicKeySpki).take(10).chunked(2).joinToString("-") { pair -> pair.joinToString("") { "%02x".format(it) } }

    private fun rsaDecrypt(enc: EncString.Rsa, privateKey: PrivateKey): ByteArray = try {
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
        cipher.init(Cipher.DECRYPT_MODE, privateKey, oaepSpec(enc.oaepSha256))
        cipher.doFinal(enc.data)
    } catch (e: GeneralSecurityException) {
        throw BitwardenCryptoException("RSA decryption failed", e)
    }

    private fun loadPrivateKey(pkcs8: ByteArray): PrivateKey = try {
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
    } catch (e: GeneralSecurityException) {
        throw BitwardenCryptoException("Invalid RSA private key", e)
    }

    // OAEP esplicito: su Android "OAEPWithSHA-256AndMGF1Padding" userebbe MGF1-SHA1, incompatibile con WebCrypto.
    private fun oaepSpec(sha256: Boolean): OAEPParameterSpec =
        if (sha256) OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
        else OAEPParameterSpec("SHA-1", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)

    // ---------------------------------------------------------------------------------------
    // Primitive
    // ---------------------------------------------------------------------------------------

    private fun aesCbc(mode: Int, key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray = try {
        if (iv.size != 16) throw BitwardenCryptoException("IV must be 16 bytes")
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        cipher.doFinal(input)
    } catch (e: GeneralSecurityException) {
        throw BitwardenCryptoException("AES operation failed", e)
    }

    internal fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach(mac::update)
        return mac.doFinal()
    }

    /** RFC 5869 §2.3 (solo Expand: Bitwarden usa la master key direttamente come PRK). */
    internal fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * 32)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val n = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, out, offset, n)
            offset += n
            counter++
        }
        previous.fill(0)
        return out
    }

    /** PBKDF2-HMAC-SHA256 su password binaria (serve per l'hash della master key, non rappresentabile come char[]). */
    internal fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "HmacSHA256")) }
        val hLen = mac.macLength
        val blocks = (length + hLen - 1) / hLen
        val out = ByteArray(length)
        val u = ByteArray(hLen)
        val t = ByteArray(hLen)
        for (block in 1..blocks) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            mac.doFinal(u, 0)
            u.copyInto(t)
            repeat(iterations - 1) {
                mac.update(u)
                mac.doFinal(u, 0)
                for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
            }
            val offset = (block - 1) * hLen
            System.arraycopy(t, 0, out, offset, minOf(hLen, length - offset))
        }
        u.fill(0); t.fill(0)
        return out
    }

    private fun sha256(input: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(input)

    private fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)

    private fun normalizeEmail(email: String) = email.trim().lowercase(Locale.ROOT)

    private fun CharArray.toUtf8Bytes(): ByteArray {
        val buffer = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(this))
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        if (buffer.hasArray()) buffer.array().fill(0)
        return bytes
    }
}
