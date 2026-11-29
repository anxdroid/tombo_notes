package com.anxdroid.tombonotes.core.crypto

import java.util.Base64

/** Errore crittografico generico: non includere mai materiale sensibile nel messaggio. */
class BitwardenCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Parametri KDF restituiti da `POST /identity/accounts/prelogin`. */
sealed interface KdfConfig {
    /** kdf == 0 */
    data class Pbkdf2Sha256(val iterations: Int) : KdfConfig {
        init { require(iterations >= 5_000) { "PBKDF2 iterations too low: $iterations" } }
    }

    /** kdf == 1. [memoryMiB] è espresso in MiB come nell'API Bitwarden. */
    data class Argon2id(val iterations: Int, val memoryMiB: Int, val parallelism: Int) : KdfConfig {
        init {
            require(iterations >= 2) { "Argon2 iterations too low" }
            require(memoryMiB in 16..1024) { "Argon2 memory out of range" }
            require(parallelism in 1..16) { "Argon2 parallelism out of range" }
        }
    }

    companion object {
        fun fromPrelogin(kdf: Int, iterations: Int, memory: Int?, parallelism: Int?): KdfConfig = when (kdf) {
            0 -> Pbkdf2Sha256(iterations)
            1 -> Argon2id(
                iterations = iterations,
                memoryMiB = requireNotNull(memory) { "Argon2id requires kdfMemory" },
                parallelism = requireNotNull(parallelism) { "Argon2id requires kdfParallelism" },
            )
            else -> throw BitwardenCryptoException("Unsupported KDF type $kdf")
        }
    }
}

/**
 * Chiave simmetrica Bitwarden: 32 byte di chiave AES + 32 byte di chiave HMAC
 * (formato `AesCbc256_HmacSha256_B64`). [macKey] è null solo per le chiavi legacy type 0.
 *
 * Chiamare [wipe] appena la chiave non serve più.
 */
class SymmetricCryptoKey(encKey: ByteArray, macKey: ByteArray?) {
    val encKey: ByteArray = encKey.copyOf()
    val macKey: ByteArray? = macKey?.copyOf()

    init {
        require(this.encKey.size == 32) { "encKey must be 32 bytes" }
        require(this.macKey == null || this.macKey.size == 32) { "macKey must be 32 bytes" }
    }

    /** Serializzazione a 64 byte (enc || mac), come la user key decifrata di Bitwarden. */
    fun toBytes(): ByteArray = macKey?.let { encKey + it } ?: encKey.copyOf()

    fun wipe() {
        encKey.fill(0)
        macKey?.fill(0)
    }

    override fun toString(): String = "SymmetricCryptoKey(****)"

    companion object {
        fun fromBytes(bytes: ByteArray): SymmetricCryptoKey = when (bytes.size) {
            64 -> SymmetricCryptoKey(bytes.copyOfRange(0, 32), bytes.copyOfRange(32, 64))
            32 -> SymmetricCryptoKey(bytes, null)
            else -> throw BitwardenCryptoException("Invalid symmetric key length ${bytes.size}")
        }
    }
}

/**
 * Rappresentazione di una "EncString" Bitwarden: `"<type>.<b64>|<b64>|<b64>"`.
 *
 * Tipi supportati:
 * - 0 AesCbc256_B64                       (legacy, senza MAC: solo lettura)
 * - 2 AesCbc256_HmacSha256_B64            (`iv|data|mac`)
 * - 3 Rsa2048_OaepSha256_B64
 * - 4 Rsa2048_OaepSha1_B64                (chiavi di organizzazione)
 * - 5 Rsa2048_OaepSha256_HmacSha256_B64   (deprecato, il MAC viene ignorato)
 * - 6 Rsa2048_OaepSha1_HmacSha256_B64     (deprecato, il MAC viene ignorato)
 */
sealed interface EncString {
    val type: Int

    data class AesCbc256(val iv: ByteArray, val data: ByteArray) : EncString {
        override val type = 0
    }

    data class AesCbc256HmacSha256(val iv: ByteArray, val data: ByteArray, val mac: ByteArray) : EncString {
        override val type = 2
    }

    data class Rsa(override val type: Int, val data: ByteArray) : EncString {
        val oaepSha256: Boolean get() = type == 3 || type == 5
    }

    fun serialize(): String {
        val b64 = Base64.getEncoder()
        return when (this) {
            is AesCbc256 -> "0.${b64.encodeToString(iv)}|${b64.encodeToString(data)}"
            is AesCbc256HmacSha256 ->
                "2.${b64.encodeToString(iv)}|${b64.encodeToString(data)}|${b64.encodeToString(mac)}"
            is Rsa -> "$type.${b64.encodeToString(data)}"
        }
    }

    companion object {
        fun parse(value: String): EncString {
            val dot = value.indexOf('.')
            // Formato legacy senza prefisso: "iv|data[|mac]"
            val (type, body) = if (dot in 1..2) {
                (value.substring(0, dot).toIntOrNull()
                    ?: throw BitwardenCryptoException("Invalid EncString type")) to value.substring(dot + 1)
            } else {
                val parts = value.split('|')
                (if (parts.size == 3) 2 else 0) to value
            }
            val parts = body.split('|')
            val dec = Base64.getDecoder()
            try {
                return when (type) {
                    0 -> {
                        if (parts.size != 2) throw BitwardenCryptoException("Malformed type 0 EncString")
                        AesCbc256(dec.decode(parts[0]), dec.decode(parts[1]))
                    }
                    2 -> {
                        if (parts.size != 3) throw BitwardenCryptoException("Malformed type 2 EncString")
                        AesCbc256HmacSha256(dec.decode(parts[0]), dec.decode(parts[1]), dec.decode(parts[2]))
                    }
                    3, 4 -> {
                        if (parts.size != 1) throw BitwardenCryptoException("Malformed RSA EncString")
                        Rsa(type, dec.decode(parts[0]))
                    }
                    5, 6 -> {
                        if (parts.size != 2) throw BitwardenCryptoException("Malformed RSA+MAC EncString")
                        Rsa(type, dec.decode(parts[0]))
                    }
                    else -> throw BitwardenCryptoException("Unsupported EncString type $type")
                }
            } catch (e: IllegalArgumentException) {
                throw BitwardenCryptoException("Invalid base64 in EncString", e)
            }
        }
    }
}

/** Scopo dell'hash della master password (iterazioni PBKDF2 aggiuntive, come nei client ufficiali). */
enum class HashPurpose(val iterations: Int) {
    /** Inviato al server come `password` in /identity/connect/token. */
    ServerAuthorization(1),
    /** Conservabile in locale per verificare offline la master password. */
    LocalAuthorization(2),
}
