package com.anxdroid.tombonotes.data.repository

import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoManager
import com.anxdroid.tombonotes.core.session.VaultSession
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.remote.ApiProvider
import com.anxdroid.tombonotes.data.remote.dto.CollectionAccess
import com.anxdroid.tombonotes.data.remote.dto.CollectionCreateRequest
import com.anxdroid.tombonotes.data.remote.dto.ConfirmRequest
import com.anxdroid.tombonotes.data.remote.dto.InviteRequest
import com.anxdroid.tombonotes.data.remote.dto.OrganizationCreateRequest
import com.anxdroid.tombonotes.data.remote.dto.OrganizationKeysRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Base64
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

data class OrgMember(
    val orgUserId: String,
    val userId: String?,
    val email: String,
    val name: String?,
    val status: MemberStatus,
    val role: Int,
)

enum class MemberStatus { Invited, Accepted, Confirmed, Revoked;
    companion object {
        fun of(code: Int) = when (code) { 0 -> Invited; 1 -> Accepted; 2 -> Confirmed; else -> Revoked }
    }
}

/** Esito della condivisione con un utente. */
sealed interface ShareUserResult {
    /** Già membro confermato: accesso alla collezione concesso. */
    data object Granted : ShareUserResult
    /** Invitato: vedrà la nota dopo aver accettato l'invito ed essere stato confermato. */
    data object Invited : ShareUserResult
    /** Ha accettato: va confermato (scambio chiave RSA). Verificare l'impronta prima di confermare. */
    data class NeedsConfirmation(val member: OrgMember, val fingerprint: String) : ShareUserResult
}

/**
 * Condivisione con altri utenti. Bitwarden/Vaultwarden non hanno la condivisione di un singolo
 * cipher tra utenti: si passa sempre da Organizzazione → Collezione → membri.
 *
 * Flusso "condividi con utente":
 *  1. organizzazione (esistente o creata al volo con le sue chiavi RSA);
 *  2. collezione (esistente o nuova);
 *  3. invito per email con accesso alla sola collezione (lettura o scrittura);
 *  4. conferma del membro: la org key viene cifrata RSA-OAEP con la chiave pubblica del destinatario;
 *  5. la nota viene spostata nella collezione ([NotesRepository.assignToCollections]).
 */
@Singleton
class ShareRepository @Inject constructor(
    private val crypto: BitwardenCryptoManager,
    private val session: VaultSession,
    private val apiProvider: ApiProvider,
    private val store: AccountStore,
    private val notes: NotesRepository,
) {
    private val api get() = apiProvider.api

    /** Crea un'organizzazione personale (piano Free di Vaultwarden) con una prima collezione. */
    suspend fun createOrganization(name: String, firstCollection: String): String = withContext(Dispatchers.Default) {
        val email = store.current()?.email ?: error("Nessun account")
        val myPublicKey = crypto.derivePublicKey(session.requirePrivateKey())
        val orgKey = crypto.generateSymmetricKey()
        val (orgPublic, orgPrivate) = crypto.generateRsaKeyPair()
        val b64 = Base64.getEncoder()
        try {
            val request = OrganizationCreateRequest(
                name = name.trim(),
                billingEmail = email,
                collectionName = crypto.encryptString(firstCollection.trim(), orgKey),
                key = crypto.rsaEncrypt(orgKey.toBytes(), myPublicKey),
                keys = OrganizationKeysRequest(
                    publicKey = b64.encodeToString(orgPublic),
                    encryptedPrivateKey = crypto.encryptBytes(orgPrivate, orgKey).serialize(),
                ),
            )
            val created = withContext(Dispatchers.IO) { api.createOrganization(request) }
            notes.sync()
            created.id
        } finally {
            orgKey.wipe()
            orgPrivate.fill(0)
        }
    }

    suspend fun createCollection(organizationId: String, path: String): String = withContext(Dispatchers.IO) {
        val orgKey = session.keyFor(organizationId)
        val clean = path.split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
        require(clean.isNotEmpty()) { "Nome collezione vuoto" }
        val created = api.createCollection(organizationId, CollectionCreateRequest(name = crypto.encryptString(clean, orgKey)))
        notes.sync()
        created.id
    }

    suspend fun members(organizationId: String): List<OrgMember> = withContext(Dispatchers.IO) {
        api.organizationUsers(organizationId).data.map {
            OrgMember(it.id, it.userId, it.email.orEmpty(), it.name, MemberStatus.of(it.status), it.type)
        }.sortedBy { it.email }
    }

    /** Condivide la collezione con un utente (per email), invitandolo se non è ancora membro. */
    suspend fun shareCollectionWithUser(
        organizationId: String,
        collectionId: String,
        email: String,
        readOnly: Boolean,
    ): ShareUserResult = withContext(Dispatchers.IO) {
        val target = email.trim().lowercase(Locale.ROOT)
        require(target.contains('@')) { "Email non valida" }
        val existing = members(organizationId).firstOrNull { it.email.equals(target, ignoreCase = true) }
        if (existing == null) {
            api.inviteUsers(organizationId, InviteRequest(
                emails = listOf(target),
                collections = listOf(CollectionAccess(collectionId, readOnly = readOnly)),
            ))
            // Vaultwarden senza SMTP accetta automaticamente l'invito di utenti già registrati.
            val after = members(organizationId).firstOrNull { it.email.equals(target, ignoreCase = true) }
            return@withContext if (after?.status == MemberStatus.Accepted) needsConfirmation(after) else ShareUserResult.Invited
        }
        grantCollection(organizationId, collectionId, existing.orgUserId, readOnly)
        when (existing.status) {
            MemberStatus.Accepted -> needsConfirmation(existing)
            MemberStatus.Invited -> ShareUserResult.Invited
            else -> ShareUserResult.Granted
        }
    }

    suspend fun fingerprintOf(member: OrgMember): String = withContext(Dispatchers.IO) {
        val userId = member.userId ?: error("Utente non ancora registrato")
        crypto.publicKeyFingerprint(Base64.getDecoder().decode(api.userPublicKey(userId).publicKey))
    }

    /**
     * Conferma un membro: cifra la org key con la sua chiave pubblica (RSA-OAEP SHA-1, type 4 come
     * i client ufficiali). Il chiamante deve aver verificato l'impronta con il destinatario
     * (protezione da un server che sostituisce la chiave pubblica).
     */
    suspend fun confirmMember(organizationId: String, member: OrgMember) = withContext(Dispatchers.IO) {
        val userId = member.userId ?: error("Utente non ancora registrato")
        val publicKey = Base64.getDecoder().decode(api.userPublicKey(userId).publicKey)
        val orgKey = session.keyFor(organizationId)
        api.confirmUser(organizationId, member.orgUserId, ConfirmRequest(crypto.rsaEncrypt(orgKey.toBytes(), publicKey)))
    }

    private suspend fun grantCollection(orgId: String, collectionId: String, orgUserId: String, readOnly: Boolean) {
        val current = api.collectionUsers(orgId, collectionId).filter { it.id != orgUserId }
        api.updateCollectionUsers(orgId, collectionId, current + CollectionAccess(orgUserId, readOnly = readOnly))
    }

    private suspend fun needsConfirmation(member: OrgMember) =
        ShareUserResult.NeedsConfirmation(member, runCatching { fingerprintOf(member) }.getOrDefault("?"))
}
