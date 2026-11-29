@file:OptIn(ExperimentalSerializationApi::class)

package com.anxdroid.tombonotes.data.remote.dto

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

// Vaultwarden risponde in camelCase (≥1.27); @JsonNames copre le varianti PascalCase storiche.

@Serializable
data class PreloginRequest(val email: String)

@Serializable
data class PreloginResponse(
    @JsonNames("Kdf") val kdf: Int = 0,
    @JsonNames("KdfIterations") val kdfIterations: Int = 600_000,
    @JsonNames("KdfMemory") val kdfMemory: Int? = null,
    @JsonNames("KdfParallelism") val kdfParallelism: Int? = null,
)

@Serializable
data class TokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("expires_in") val expiresIn: Long = 3600,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("token_type") val tokenType: String = "Bearer",
    @SerialName("Key") @JsonNames("key") val key: String? = null,
    @SerialName("PrivateKey") @JsonNames("privateKey") val privateKey: String? = null,
)

@Serializable
data class TokenErrorResponse(
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
    @SerialName("TwoFactorProviders") @JsonNames("twoFactorProviders") val twoFactorProviders: List<String>? = null,
    @SerialName("ErrorModel") @JsonNames("errorModel") val errorModel: ErrorModel? = null,
)

@Serializable
data class ErrorModel(@JsonNames("Message") val message: String? = null)

@Serializable
data class ApiErrorResponse(
    @JsonNames("Message") val message: String? = null,
    @JsonNames("ErrorModel") val errorModel: ErrorModel? = null,
)

@Serializable
data class SyncResponse(
    val profile: ProfileDto,
    val folders: List<FolderDto> = emptyList(),
    val collections: List<CollectionDto> = emptyList(),
    val ciphers: List<CipherDto> = emptyList(),
)

@Serializable
data class ProfileDto(
    val id: String,
    val email: String,
    val name: String? = null,
    val key: String? = null,
    val privateKey: String? = null,
    val securityStamp: String? = null,
    val organizations: List<ProfileOrganizationDto> = emptyList(),
)

@Serializable
data class ProfileOrganizationDto(
    val id: String,
    val name: String,
    val key: String? = null,
    val type: Int = 2,
    val enabled: Boolean = true,
)

@Serializable
data class FolderDto(
    val id: String,
    val name: String,
    val revisionDate: String? = null,
)

@Serializable
data class FolderRequest(val name: String)

@Serializable
data class CollectionDto(
    val id: String,
    val organizationId: String,
    val name: String,
    val readOnly: Boolean = false,
)

@Serializable
data class FieldDto(
    val type: Int = 0,
    val name: String? = null,
    val value: String? = null,
    val linkedId: Int? = null,
)

@Serializable
data class AttachmentDto(
    val id: String,
    val fileName: String? = null,
    val key: String? = null,
    val size: String? = null,
    val sizeName: String? = null,
    val url: String? = null,
)

@Serializable
data class SecureNoteDto(val type: Int = 0)

@Serializable
data class CipherDto(
    val id: String,
    val organizationId: String? = null,
    val folderId: String? = null,
    val type: Int,
    val name: String? = null,
    val notes: String? = null,
    val favorite: Boolean = false,
    val reprompt: Int = 0,
    val key: String? = null,
    val fields: List<FieldDto>? = null,
    val attachments: List<AttachmentDto>? = null,
    val collectionIds: List<String> = emptyList(),
    val revisionDate: String,
    val creationDate: String? = null,
    val deletedDate: String? = null,
    val edit: Boolean = true,
    val secureNote: SecureNoteDto? = null,
)

@Serializable
data class CipherRequest(
    /**
     * Id dell'utente che ha cifrato il cipher. OBBLIGATORIO da Vaultwarden 1.35+ (web vault
     * 2025.6.0): senza, il server risponde 422 "missing field encryptedFor". Ignorato dalle
     * versioni precedenti, quindi va sempre inviato.
     */
    val encryptedFor: String? = null,
    val type: Int = 2,
    val organizationId: String? = null,
    val folderId: String? = null,
    val name: String,
    val notes: String? = null,
    val favorite: Boolean = false,
    val reprompt: Int = 0,
    val key: String? = null,
    val fields: List<FieldDto>? = null,
    val secureNote: SecureNoteDto = SecureNoteDto(),
    val lastKnownRevisionDate: String? = null,
    val attachments2: Map<String, Attachment2>? = null,
)

@Serializable
data class Attachment2(val fileName: String, val key: String?)

@Serializable
data class CipherCreateRequest(val cipher: CipherRequest, val collectionIds: List<String>)

@Serializable
data class CipherShareRequest(val cipher: CipherRequest, val collectionIds: List<String>)

@Serializable
data class CollectionIdsRequest(val collectionIds: List<String>)

@Serializable
data class AttachmentUploadRequest(
    val key: String,
    val fileName: String,
    val fileSize: Long,
    val adminRequest: Boolean = false,
)

@Serializable
data class AttachmentUploadResponse(
    val attachmentId: String,
    val url: String? = null,
    val fileUploadType: Int = 0,
    val cipherResponse: CipherDto? = null,
)

@Serializable
data class TwoFactorEmailRequest(val email: String, val masterPasswordHash: String)

// --- Organizzazioni / condivisione -------------------------------------------------------------

@Serializable
data class OrganizationKeysRequest(val publicKey: String, val encryptedPrivateKey: String)

@Serializable
data class OrganizationCreateRequest(
    val name: String,
    val billingEmail: String,
    val collectionName: String,
    val key: String,
    val keys: OrganizationKeysRequest,
    val planType: Int = 0,
)

@Serializable
data class OrganizationResponse(val id: String, val name: String? = null)

@Serializable
data class CollectionAccess(
    val id: String,
    val readOnly: Boolean = false,
    val hidePasswords: Boolean = false,
    val manage: Boolean = false,
)

@Serializable
data class CollectionCreateRequest(
    val name: String,
    val groups: List<CollectionAccess> = emptyList(),
    val users: List<CollectionAccess> = emptyList(),
    val externalId: String? = null,
)

@Serializable
data class OrgCollectionResponse(val id: String, val organizationId: String, val name: String)

@Serializable
data class OrgUserDto(
    val id: String,
    val userId: String? = null,
    val email: String? = null,
    val name: String? = null,
    /** 0 invitato, 1 accettato (da confermare), 2 confermato, -1 revocato. */
    val status: Int = 0,
    /** 0 owner, 1 admin, 2 user, 3 manager. */
    val type: Int = 2,
)

@Serializable
data class ListResponse<T>(val data: List<T> = emptyList())

@Serializable
data class InviteRequest(
    val emails: List<String>,
    val type: Int = 2,
    val collections: List<CollectionAccess> = emptyList(),
    val groups: List<String> = emptyList(),
    val accessAll: Boolean = false,
)

@Serializable
data class UserPublicKeyResponse(val userId: String? = null, val publicKey: String)

@Serializable
data class ConfirmRequest(val key: String)
