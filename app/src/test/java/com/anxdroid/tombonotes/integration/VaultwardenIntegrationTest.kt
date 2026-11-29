package com.anxdroid.tombonotes.integration

import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoManager
import com.anxdroid.tombonotes.core.crypto.KdfConfig
import com.anxdroid.tombonotes.core.crypto.SymmetricCryptoKey
import com.anxdroid.tombonotes.data.remote.VaultwardenApi
import com.anxdroid.tombonotes.data.remote.dto.CipherDto
import com.anxdroid.tombonotes.data.remote.dto.CipherRequest
import com.anxdroid.tombonotes.data.remote.dto.CipherShareRequest
import com.anxdroid.tombonotes.data.remote.dto.CollectionCreateRequest
import com.anxdroid.tombonotes.data.remote.dto.FieldDto
import com.anxdroid.tombonotes.data.remote.dto.OrganizationCreateRequest
import com.anxdroid.tombonotes.data.remote.dto.OrganizationKeysRequest
import com.anxdroid.tombonotes.data.remote.dto.PreloginRequest
import com.anxdroid.tombonotes.data.remote.dto.AttachmentUploadRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Test end-to-end contro un Vaultwarden reale (es. container locale). Saltato se TOMBO_VW_URL non è
 * impostata. Fasi (TOMBO_VW_PHASE):
 *  - "create": registra un account, login, crea note/cartella/organizzazione con la crittografia Tombo;
 *  - "verify": login e decifratura di tutte le note, incluse quelle create da un client ufficiale (bw CLI).
 */
class VaultwardenIntegrationTest {

    private val baseUrl = System.getenv("TOMBO_VW_URL")
    private val email = System.getenv("TOMBO_VW_EMAIL") ?: "tombo-test@example.com"
    private val password = System.getenv("TOMBO_VW_PASSWORD") ?: "Tombo-Test-Password-123!"
    private val phase = System.getenv("TOMBO_VW_PHASE") ?: "create"
    private val out = System.getenv("TOMBO_VW_OUT")

    /** Argon2id via BouncyCastle (solo test JVM; in app si usa argon2kt nativo). */
    private val crypto = BitwardenCryptoManager { password, salt, iterations, memoryKiB, parallelism, outputLength ->
        val params = org.bouncycastle.crypto.params.Argon2Parameters.Builder(org.bouncycastle.crypto.params.Argon2Parameters.ARGON2_id)
            .withVersion(org.bouncycastle.crypto.params.Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt).withIterations(iterations).withMemoryAsKB(memoryKiB).withParallelism(parallelism).build()
        ByteArray(outputLength).also { out ->
            org.bouncycastle.crypto.generators.Argon2BytesGenerator().apply { init(params) }.generateBytes(password, out)
        }
    }
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true; coerceInputValues = true }

    @Serializable
    data class RegisterKeys(val publicKey: String, val encryptedPrivateKey: String)

    @Serializable
    data class RegisterRequest(
        val email: String, val name: String, val masterPasswordHash: String, val masterPasswordHint: String? = null,
        val key: String, val kdf: Int = 0, val kdfIterations: Int, val kdfMemory: Int? = null, val kdfParallelism: Int? = null,
        val keys: RegisterKeys,
    )

    interface RegisterApi {
        @POST("identity/accounts/register")
        suspend fun register(@Body body: RegisterRequest)
    }

    private var token: String? = null
    /** User id (claim "sub" del JWT): richiesto come encryptedFor da Vaultwarden 1.35+. */
    private var me: String? = null

    private fun retrofit(): Retrofit {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request().newBuilder().header("Device-Type", "0").header("Bitwarden-Client-Name", "mobile")
                .header("Bitwarden-Client-Version", "2025.1.0")
            token?.let { r.header("Authorization", "Bearer $it") }
            chain.proceed(r.build())
        }.build()
        return Retrofit.Builder().baseUrl(baseUrl!!.trimEnd('/') + "/").client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType())).build()
    }

    @Test
    fun endToEnd() = runTest {
        assumeTrue("TOMBO_VW_URL non impostata", baseUrl != null)
        val api = retrofit().create(VaultwardenApi::class.java)
        if (phase == "create") {
            register()
        }
        // --- Login identico ad AuthRepository ---------------------------------------------
        val pre = api.prelogin(PreloginRequest(email))
        val kdf = KdfConfig.fromPrelogin(pre.kdf, pre.kdfIterations, pre.kdfMemory, pre.kdfParallelism)
        println("LIVE: KDF=$kdf")
        val masterKey = crypto.deriveMasterKey(password.toCharArray(), email, kdf)
        val hash = crypto.hashMasterPassword(masterKey, password.toCharArray())
        val tokenResp = try { api.token(mapOf(
            "grant_type" to "password", "username" to email, "password" to hash, "scope" to "api offline_access",
            "client_id" to "mobile", "deviceType" to "0", "deviceIdentifier" to UUID.randomUUID().toString(), "deviceName" to "tombo-test",
        ), Base64.getUrlEncoder().withoutPadding().encodeToString(email.toByteArray())) } catch (e: retrofit2.HttpException) {
            println("LIVE: token error ${e.code()}: ${e.response()?.errorBody()?.string()}")
            throw e
        }
        token = tokenResp.accessToken
        me = json.parseToJsonElement(String(Base64.getUrlDecoder().decode(tokenResp.accessToken.split('.')[1].let { it.padEnd((it.length + 3) / 4 * 4, '=') })))
            .let { (it as kotlinx.serialization.json.JsonObject)["sub"].toString().trim('"') }
        assertNotNull(tokenResp.refreshToken)
        val stretched = crypto.stretchMasterKey(masterKey)
        val userKey = crypto.decryptUserKey(tokenResp.key!!, stretched)
        val privateKey = crypto.decryptPrivateKey(tokenResp.privateKey!!, userKey)

        // Refresh token
        val refreshed = api.refresh(refreshToken = tokenResp.refreshToken!!)
        token = refreshed.accessToken

        when (phase) {
            "create" -> createData(api, userKey, privateKey)
            "live" -> liveCheck(api, userKey, privateKey)
            "coedit" -> coEdit(api, userKey, privateKey)
            "presence" -> presenceSim(api, userKey, privateKey)
            "dumpink" -> dumpInk(api, userKey, privateKey)
            else -> verifyData(api, userKey, privateKey)
        }
    }

    private suspend fun register() {
        // TOMBO_VW_KDF=argon2 → account Argon2id (verifica incrociata con bw CLI e argon2kt su device).
        val kdf: KdfConfig = if (System.getenv("TOMBO_VW_KDF") == "argon2") KdfConfig.Argon2id(3, 64, 4) else KdfConfig.Pbkdf2Sha256(600_000)
        val masterKey = crypto.deriveMasterKey(password.toCharArray(), email, kdf)
        val stretched = crypto.stretchMasterKey(masterKey)
        val userKey = crypto.generateSymmetricKey()
        val (pub, priv) = crypto.generateRsaKeyPair()
        val req = RegisterRequest(
            email = email, name = "Tombo Test",
            masterPasswordHash = crypto.hashMasterPassword(masterKey, password.toCharArray()),
            key = crypto.encryptBytes(userKey.toBytes(), stretched).serialize(),
            kdf = if (kdf is KdfConfig.Argon2id) 1 else 0,
            kdfIterations = when (kdf) { is KdfConfig.Argon2id -> kdf.iterations; is KdfConfig.Pbkdf2Sha256 -> kdf.iterations },
            kdfMemory = (kdf as? KdfConfig.Argon2id)?.memoryMiB,
            kdfParallelism = (kdf as? KdfConfig.Argon2id)?.parallelism,
            keys = RegisterKeys(Base64.getEncoder().encodeToString(pub), crypto.encryptBytes(priv, userKey).serialize()),
        )
        retrofit().create(RegisterApi::class.java).register(req)
    }

    private suspend fun createData(api: VaultwardenApi, userKey: SymmetricCryptoKey, privateKey: ByteArray) {
        // Cartella con sottocartella
        val folder = api.createFolder(com.anxdroid.tombonotes.data.remote.dto.FolderRequest(crypto.encryptString("Lavoro/Progetti", userKey)))

        // Nota personale con item key, checklist, flag di blocco e disegno allegato
        val itemKey = crypto.generateSymmetricKey()
        val inkId = UUID.randomUUID().toString()
        val note = CipherRequest(encryptedFor = me,
            folderId = folder.id,
            name = crypto.encryptString("Nota da Tombo", itemKey),
            notes = crypto.encryptString("# Titolo\n- [ ] latte\n- [x] pane\n[[ink:$inkId]]", itemKey),
            key = crypto.wrapKey(itemKey, userKey),
            fields = listOf(FieldDto(2, crypto.encryptString("tombo.locked", itemKey), crypto.encryptString("true", itemKey))),
        )
        val created = api.createCipher(note)
        assertNotNull("Il server deve conservare cipher.key", created.key)

        // Allegato (contenuto fittizio: qui si verifica il formato EncArrayBuffer e il ciclo upload/download)
        val attKey = crypto.generateSymmetricKey()
        val plain = "TINK-test-$inkId".toByteArray()
        val enc = crypto.encryptAttachment(plain, attKey)
        val encName = crypto.encryptString("$inkId.tink", itemKey)
        val upload = api.createAttachment(created.id, AttachmentUploadRequest(crypto.wrapKey(attKey, itemKey), encName, enc.size.toLong()))
        api.uploadAttachment(created.id, upload.attachmentId,
            MultipartBody.Part.createFormData("data", encName, enc.toRequestBody("application/octet-stream".toMediaType())))
        val meta = api.getAttachment(created.id, upload.attachmentId)
        // Il server costruisce l'URL dal suo DOMAIN (es. 10.0.2.2 per l'emulatore): riportalo sull'host del test.
        val path = meta.url!!.substringAfter("/attachments/")
        val downloaded = api.download(baseUrl!!.trimEnd('/') + "/attachments/" + path).bytes()
        assertEquals(String(plain), String(crypto.decryptAttachment(downloaded, crypto.unwrapKey(meta.key!!, itemKey))))

        // Organizzazione + collezione + condivisione (stesso flusso di ShareRepository)
        val orgKey = crypto.generateSymmetricKey()
        val (orgPub, orgPriv) = crypto.generateRsaKeyPair()
        val org = api.createOrganization(OrganizationCreateRequest(
            name = "Famiglia", billingEmail = email,
            collectionName = crypto.encryptString("Ricette", orgKey),
            key = crypto.rsaEncrypt(orgKey.toBytes(), crypto.derivePublicKey(privateKey)),
            keys = OrganizationKeysRequest(Base64.getEncoder().encodeToString(orgPub), crypto.encryptBytes(orgPriv, orgKey).serialize()),
        ))
        val col = api.createCollection(org.id, CollectionCreateRequest(name = crypto.encryptString("Ricette/Dolci", orgKey)))

        val sharedItemKey = crypto.generateSymmetricKey()
        val personal = api.createCipher(CipherRequest(encryptedFor = me,
            name = crypto.encryptString("Tiramisù condiviso", sharedItemKey),
            notes = crypto.encryptString("mascarpone, uova, caffè", sharedItemKey),
            key = crypto.wrapKey(sharedItemKey, userKey),
        ))
        val shared = api.shareCipher(personal.id, CipherShareRequest(
            CipherRequest(encryptedFor = me, organizationId = org.id, name = personal.name!!, notes = personal.notes,
                key = crypto.wrapKey(sharedItemKey, orgKey), lastKnownRevisionDate = personal.revisionDate),
            listOf(col.id),
        ))
        assertEquals(org.id, shared.organizationId)

        // Soft delete + restore
        val trash = api.createCipher(CipherRequest(encryptedFor = me, name = crypto.encryptString("Da cestinare", userKey)))
        api.softDelete(trash.id)

        out?.let { File(it).writeText("ok") }
        verifyData(api, userKey, privateKey)
    }

    private suspend fun verifyData(api: VaultwardenApi, userKey: SymmetricCryptoKey, privateKey: ByteArray) {
        val sync = api.sync()
        val orgKeys = sync.profile.organizations.associate { it.id to crypto.decryptOrganizationKey(it.key!!, privateKey) }
        val notes = sync.ciphers.filter { it.type == 2 }.associate { c -> decrypt(c, userKey, orgKeys) }
        println("Note decifrate: $notes")
        assertTrue(notes.containsKey("Nota da Tombo"))
        assertTrue(notes["Nota da Tombo"]!!.contains("- [x] pane"))
        assertEquals("mascarpone, uova, caffè", notes["Tiramisù condiviso"])
        assertTrue(sync.ciphers.first { decrypt(it, userKey, orgKeys).first == "Da cestinare" }.deletedDate != null)
        val folders = sync.folders.map { crypto.decryptString(it.name, userKey) }
        assertTrue("Lavoro/Progetti" in folders)
        val cols = sync.collections.map { crypto.decryptString(it.name, orgKeys.getValue(it.organizationId)) }
        assertTrue("Ricette/Dolci" in cols)
        if (phase == "verify") {
            // Nota creata dalla CLI ufficiale Bitwarden
            assertEquals("Creata con bw CLI ✓", notes["Nota da Bitwarden CLI"])
        }
    }

    /**
     * Server reale dell'utente: sola lettura di tutto il vault + giro completo su UNA nota temporanea
     * (creata, riletta, con allegato, cestinata ed eliminata definitivamente: nessun residuo).
     */
    private suspend fun liveCheck(api: VaultwardenApi, userKey: SymmetricCryptoKey, privateKey: ByteArray) {
        val sync = api.sync()
        val orgKeys = sync.profile.organizations.mapNotNull { o -> o.key?.let { o.id to crypto.decryptOrganizationKey(it, privateKey) } }.toMap()
        val notes = sync.ciphers.filter { it.type == 2 }
        var ok = 0
        val failed = mutableListOf<String>()
        for (c in notes) {
            runCatching { decrypt(c, userKey, orgKeys) }.onSuccess { ok++ }.onFailure { failed += c.id }
        }
        val folders = sync.folders.count { runCatching { crypto.decryptString(it.name, userKey) }.isSuccess }
        val cols = sync.collections.count { c -> orgKeys[c.organizationId]?.let { runCatching { crypto.decryptString(c.name, it) }.isSuccess } == true }
        println("LIVE: ciphers=${sync.ciphers.size} secureNotes=${notes.size} decifrate=$ok fallite=${failed.size} cartelle=$folders/${sync.folders.size} org=${orgKeys.size} collezioni=$cols/${sync.collections.size}")
        assertTrue("Note non decifrabili: $failed", failed.isEmpty())

        // Giro completo su una nota temporanea
        val itemKey = crypto.generateSymmetricKey()
        val marker = "Tombo test ${UUID.randomUUID()}"
        val created = try { api.createCipher(CipherRequest(encryptedFor = me,
            name = crypto.encryptString(marker, itemKey),
            notes = crypto.encryptString("- [ ] voce\n[[ink:00000000-0000-0000-0000-000000000000]]", itemKey),
            key = crypto.wrapKey(itemKey, userKey),
        )) } catch (e: retrofit2.HttpException) {
            println("LIVE: create error ${e.code()}: ${e.response()?.errorBody()?.string()}")
            throw e
        }
        try {
            val back = api.getCipher(created.id)
            assertEquals(marker, decrypt(back, userKey, orgKeys).first)
            val attKey = crypto.generateSymmetricKey()
            val enc = crypto.encryptAttachment("contenuto di prova".toByteArray(), attKey)
            val encName = crypto.encryptString("prova.tink", itemKey)
            val up = api.createAttachment(created.id, AttachmentUploadRequest(crypto.wrapKey(attKey, itemKey), encName, enc.size.toLong()))
            api.uploadAttachment(created.id, up.attachmentId,
                MultipartBody.Part.createFormData("data", encName, enc.toRequestBody("application/octet-stream".toMediaType())))
            val meta = api.getAttachment(created.id, up.attachmentId)
            val url = meta.url!!.let { if (it.startsWith("http")) it else baseUrl!!.trimEnd('/') + "/" + it.trimStart('/') }
            val plain = crypto.decryptAttachment(api.download(url).bytes(), crypto.unwrapKey(meta.key!!, itemKey))
            assertEquals("contenuto di prova", String(plain))
            api.softDelete(created.id)
            println("LIVE: nota temporanea creata, riletta, allegato ok, cestinata")
        } finally {
            api.deletePermanently(created.id)
            println("LIVE: nota temporanea eliminata definitivamente")
        }
    }

    /**
     * Simula un secondo dispositivo che modifica la stessa nota (titolo in TOMBO_VW_NOTE) mentre
     * l'utente la sta editando sul telefono: aggiunge una riga ogni 10 s, rispettando la revisione.
     */
    private suspend fun coEdit(api: VaultwardenApi, userKey: SymmetricCryptoKey, privateKey: ByteArray) {
        val title = System.getenv("TOMBO_VW_NOTE") ?: error("TOMBO_VW_NOTE non impostata")
        val rounds = System.getenv("TOMBO_VW_ROUNDS")?.toIntOrNull() ?: 3
        val orgKeys = api.sync().profile.organizations.mapNotNull { o -> o.key?.let { o.id to crypto.decryptOrganizationKey(it, privateKey) } }.toMap()
        repeat(rounds) { round ->
            val c = api.sync().ciphers.first { it.type == 2 && it.deletedDate == null && runCatching { decrypt(it, userKey, orgKeys).first }.getOrNull() == title }
            val owner = c.organizationId?.let { orgKeys.getValue(it) } ?: userKey
            val key = crypto.resolveCipherKey(c.key, owner)
            val notes = c.notes?.let { crypto.decryptString(it, key) }.orEmpty()
            val line = "Riga dal secondo dispositivo #${round + 1} (${java.time.LocalTime.now().withNano(0)})"
            val updated = api.updateCipher(c.id, CipherRequest(encryptedFor = me,
                organizationId = c.organizationId, folderId = c.folderId, name = c.name!!,
                notes = crypto.encryptString(notes + "\n" + line, key), favorite = c.favorite, key = c.key,
                fields = c.fields, lastKnownRevisionDate = c.revisionDate))
            println("COEDIT: aggiunta '$line' (rev ${updated.revisionDate})")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Thread.sleep(10_000) } // tempo reale (runTest usa tempo virtuale)
        }
    }

    /** Simula un collaboratore presente sulla nota TOMBO_VW_NOTE che si sposta di riga ogni 10 s. */
    private suspend fun presenceSim(api: VaultwardenApi, userKey: SymmetricCryptoKey, privateKey: ByteArray) {
        val title = System.getenv("TOMBO_VW_NOTE") ?: error("TOMBO_VW_NOTE non impostata")
        val sync = api.sync()
        val orgKeys = sync.profile.organizations.mapNotNull { o -> o.key?.let { o.id to crypto.decryptOrganizationKey(it, privateKey) } }.toMap()
        val note = sync.ciphers.first { it.type == 2 && it.deletedDate == null && runCatching { decrypt(it, userKey, orgKeys).first }.getOrNull() == title }
        val owner = note.organizationId?.let { orgKeys.getValue(it) } ?: userKey
        fun payload(block: Int) = com.anxdroid.tombonotes.domain.Presence(
            deviceId = "sim-pc-ufficio", userId = "sim", name = "collega@example.com", device = "PC dell'ufficio",
            noteId = note.id, block = block, ts = System.currentTimeMillis())
        fun req(block: Int) = CipherRequest(encryptedFor = me, organizationId = note.organizationId,
            name = crypto.encryptString(com.anxdroid.tombonotes.domain.Presence.TITLE, owner),
            notes = crypto.encryptString(json.encodeToString(com.anxdroid.tombonotes.domain.Presence.serializer(), payload(block)), owner))
        val created = api.createCipher(req(1))
        try {
            for (block in listOf(1, 3, 5, 2)) {
                api.updateCipher(created.id, req(block))
                println("PRESENCE: simulato su blocco $block")
                // Presenze pubblicate dagli altri dispositivi (es. il telefono)
                api.sync().ciphers.filter { it.type == 2 && it.id != created.id }.forEach { c ->
                    val (t, body) = runCatching { decrypt(c, userKey, orgKeys) }.getOrNull() ?: return@forEach
                    if (t == com.anxdroid.tombonotes.domain.Presence.TITLE) println("PRESENCE: visto altro dispositivo -> $body")
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Thread.sleep(10_000) }
            }
        } finally {
            api.deletePermanently(created.id)
            println("PRESENCE: presenza simulata rimossa")
        }
    }

    /** Scarica e decifra fino a 5 allegati .tink in TOMBO_VW_OUT (cartella): serve a studiare il formato. */
    private suspend fun dumpInk(api: VaultwardenApi, userKey: SymmetricCryptoKey, privateKey: ByteArray) {
        val dir = File(out ?: error("TOMBO_VW_OUT non impostata")).apply { mkdirs() }
        val sync = api.sync()
        val orgKeys = sync.profile.organizations.mapNotNull { o -> o.key?.let { o.id to crypto.decryptOrganizationKey(it, privateKey) } }.toMap()
        var n = 0
        for (c in sync.ciphers.filter { it.type == 2 && it.deletedDate == null }) {
            val owner = c.organizationId?.let { orgKeys[it] } ?: userKey
            val key = crypto.resolveCipherKey(c.key, owner)
            for (a in c.attachments.orEmpty()) {
                val name = crypto.decryptStringOrNull(a.fileName, key) ?: continue
                if (!name.endsWith(".tink") || n >= 5) continue
                val meta = api.getAttachment(c.id, a.id)
                val path = meta.url!!.substringAfter("/attachments/")
                val bytes = api.download(baseUrl!!.trimEnd('/') + "/attachments/" + path).bytes()
                val plain = crypto.decryptAttachment(bytes, crypto.unwrapKey(meta.key!!, key))
                File(dir, name).writeBytes(plain)
                println("DUMP: $name ${plain.size} byte")
                n++
            }
        }
    }

    private fun decrypt(c: CipherDto, userKey: SymmetricCryptoKey, orgKeys: Map<String, SymmetricCryptoKey>): Pair<String, String> {
        val owner = c.organizationId?.let { orgKeys.getValue(it) } ?: userKey
        val key = crypto.resolveCipherKey(c.key, owner)
        return crypto.decryptString(c.name!!, key) to (c.notes?.let { crypto.decryptString(it, key) } ?: "")
    }
}
