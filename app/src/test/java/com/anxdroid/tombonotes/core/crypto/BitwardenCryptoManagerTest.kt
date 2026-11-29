package com.anxdroid.tombonotes.core.crypto

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class BitwardenCryptoManagerTest {

    private val crypto = BitwardenCryptoManager { _, _, _, _, _, _ -> error("Argon2 not available on JVM") }

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun hkdfExpand_matchesRfc5869TestCase1() {
        val prk = hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        val okm = crypto.hkdfExpand(prk, info, 42)
        assertArrayEquals(
            hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            okm,
        )
    }

    @Test
    fun pbkdf2_matchesRfc7914Vector() {
        val dk = crypto.pbkdf2Sha256("passwd".toByteArray(), "salt".toByteArray(), 1, 64)
        assertArrayEquals(
            hex(
                "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc" +
                    "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783"
            ),
            dk,
        )
    }

    @Test
    fun pbkdf2_manualMatchesPlatform() {
        val pw = "correct horse battery staple"
        val salt = "user@example.com".toByteArray()
        val platform = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pw.toCharArray(), salt, 5000, 256)).encoded
        assertArrayEquals(platform, crypto.pbkdf2Sha256(pw.toByteArray(), salt, 5000, 32))
    }

    @Test
    fun masterKey_normalizesEmail() = runTest {
        val kdf = KdfConfig.Pbkdf2Sha256(5000)
        val a = crypto.deriveMasterKey("pw".toCharArray(), "  User@Example.COM ", kdf)
        val b = crypto.deriveMasterKey("pw".toCharArray(), "user@example.com", kdf)
        assertArrayEquals(a, b)
    }

    @Test
    fun fullLoginChain_roundTrip() = runTest {
        val password = "hunter2".toCharArray()
        val masterKey = crypto.deriveMasterKey(password, "a@b.c", KdfConfig.Pbkdf2Sha256(5000))
        val stretched = crypto.stretchMasterKey(masterKey)

        // Simula la creazione account lato client: user key casuale protetta dalla stretched key.
        val userKey = crypto.generateSymmetricKey()
        val protectedKey = crypto.encryptBytes(userKey.toBytes(), stretched).serialize()
        assertEquals('2', protectedKey[0])

        val decrypted = crypto.decryptUserKey(protectedKey, stretched)
        assertArrayEquals(userKey.toBytes(), decrypted.toBytes())

        val hash = crypto.hashMasterPassword(masterKey, password)
        assertEquals(32, Base64.getDecoder().decode(hash).size)
        assertNotEquals(hash, crypto.hashMasterPassword(masterKey, password, HashPurpose.LocalAuthorization))
    }

    @Test
    fun string_roundTrip_andTamperDetection() {
        val key = crypto.generateSymmetricKey()
        val enc = crypto.encryptString("# Titolo\n- [ ] item ✓", key)
        assertEquals("# Titolo\n- [ ] item ✓", crypto.decryptString(enc, key))

        val parsed = EncString.parse(enc) as EncString.AesCbc256HmacSha256
        parsed.data[0] = (parsed.data[0].toInt() xor 1).toByte()
        assertThrows(BitwardenCryptoException::class.java) { crypto.decryptString(parsed.serialize(), key) }

        assertThrows(BitwardenCryptoException::class.java) {
            crypto.decryptString(enc, crypto.generateSymmetricKey())
        }
    }

    @Test
    fun legacyType0_rejectedWithMacKey() {
        val key = crypto.generateSymmetricKey()
        val enc = crypto.encryptBytes("x".toByteArray(), key)
        val downgraded = EncString.AesCbc256(enc.iv, enc.data).serialize()
        assertThrows(BitwardenCryptoException::class.java) { crypto.decryptString(downgraded, key) }
    }

    @Test
    fun organizationKey_rsaOaepSha1AndSha256() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val userKey = crypto.generateSymmetricKey()
        val encPrivate = crypto.encryptBytes(kp.private.encoded, userKey).serialize()
        val privateDer = crypto.decryptPrivateKey(encPrivate, userKey)

        for (sha256 in listOf(false, true)) {
            val orgKey = crypto.generateSymmetricKey()
            val encOrgKey = crypto.rsaEncrypt(orgKey.toBytes(), kp.public.encoded, oaepSha256 = sha256)
            assertEquals(if (sha256) '3' else '4', encOrgKey[0])
            assertArrayEquals(orgKey.toBytes(), crypto.decryptOrganizationKey(encOrgKey, privateDer).toBytes())
        }
    }

    @Test
    fun cipherItemKey_andAttachment_roundTrip() {
        val userKey = crypto.generateSymmetricKey()
        val itemKey = crypto.generateSymmetricKey()
        val wrapped = crypto.wrapKey(itemKey, userKey)

        val resolved = crypto.resolveCipherKey(wrapped, userKey)
        assertArrayEquals(itemKey.toBytes(), resolved.toBytes())
        assertEquals(userKey, crypto.resolveCipherKey(null, userKey))

        val file = ByteArray(10_000) { it.toByte() }
        val encFile = crypto.encryptAttachment(file, resolved)
        assertEquals(2, encFile[0].toInt())
        assertArrayEquals(file, crypto.decryptAttachment(encFile, resolved))
    }

    @Test
    fun encString_parsesAllTypes() {
        assertEquals(2, EncString.parse("2.AAAA|AAAA|AAAA").type)
        assertEquals(0, EncString.parse("0.AAAA|AAAA").type)
        assertEquals(4, EncString.parse("4.AAAA").type)
        assertEquals(6, EncString.parse("6.AAAA|AAAA").type)
        assertEquals(2, EncString.parse("AAAA|AAAA|AAAA").type) // legacy senza prefisso
        assertThrows(BitwardenCryptoException::class.java) { EncString.parse("9.AAAA") }
        assertThrows(BitwardenCryptoException::class.java) { EncString.parse("2.AAAA|AAAA") }
    }

    @Test
    fun kdfConfig_fromPrelogin() {
        assertEquals(KdfConfig.Pbkdf2Sha256(600_000), KdfConfig.fromPrelogin(0, 600_000, null, null))
        assertEquals(KdfConfig.Argon2id(3, 64, 4), KdfConfig.fromPrelogin(1, 3, 64, 4))
        assertThrows(BitwardenCryptoException::class.java) { KdfConfig.fromPrelogin(7, 1, null, null) }
    }
}
