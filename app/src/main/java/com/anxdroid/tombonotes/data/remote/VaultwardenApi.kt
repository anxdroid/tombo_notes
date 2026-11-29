package com.anxdroid.tombonotes.data.remote

import com.anxdroid.tombonotes.data.remote.dto.AttachmentDto
import com.anxdroid.tombonotes.data.remote.dto.AttachmentUploadRequest
import com.anxdroid.tombonotes.data.remote.dto.AttachmentUploadResponse
import com.anxdroid.tombonotes.data.remote.dto.CipherCreateRequest
import com.anxdroid.tombonotes.data.remote.dto.CipherDto
import com.anxdroid.tombonotes.data.remote.dto.CipherRequest
import com.anxdroid.tombonotes.data.remote.dto.CipherShareRequest
import com.anxdroid.tombonotes.data.remote.dto.CollectionIdsRequest
import com.anxdroid.tombonotes.data.remote.dto.FolderDto
import com.anxdroid.tombonotes.data.remote.dto.FolderRequest
import com.anxdroid.tombonotes.data.remote.dto.PreloginRequest
import com.anxdroid.tombonotes.data.remote.dto.PreloginResponse
import com.anxdroid.tombonotes.data.remote.dto.SyncResponse
import com.anxdroid.tombonotes.data.remote.dto.TokenResponse
import okhttp3.MultipartBody
import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.Field
import retrofit2.http.FieldMap
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Part
import retrofit2.http.Path
import retrofit2.http.Streaming
import retrofit2.http.Url

/** Percorsi relativi alla root del server (supporta installazioni in sotto-path, es. https://host/vw/). */
interface VaultwardenApi {

    // --- Identity -----------------------------------------------------------------------------

    @POST("identity/accounts/prelogin")
    suspend fun prelogin(@Body body: PreloginRequest): PreloginResponse

    @FormUrlEncoded
    @POST("identity/connect/token")
    suspend fun token(
        @FieldMap fields: Map<String, String>,
        @Header("Auth-Email") authEmail: String? = null,
    ): TokenResponse

    @FormUrlEncoded
    @POST("identity/connect/token")
    suspend fun refresh(
        @Field("grant_type") grantType: String = "refresh_token",
        @Field("client_id") clientId: String = CLIENT_ID,
        @Field("refresh_token") refreshToken: String,
    ): TokenResponse

    /** Invia il codice 2FA via email (provider 1). */
    @POST("api/two-factor/send-email-login")
    suspend fun sendEmailLogin(@Body body: com.anxdroid.tombonotes.data.remote.dto.TwoFactorEmailRequest)

    // --- Sync ---------------------------------------------------------------------------------

    @GET("api/sync?excludeDomains=true")
    suspend fun sync(): SyncResponse

    // --- Ciphers ------------------------------------------------------------------------------

    @GET("api/ciphers/{id}")
    suspend fun getCipher(@Path("id") id: String): CipherDto

    @POST("api/ciphers")
    suspend fun createCipher(@Body body: CipherRequest): CipherDto

    @POST("api/ciphers/create")
    suspend fun createOrgCipher(@Body body: CipherCreateRequest): CipherDto

    @PUT("api/ciphers/{id}")
    suspend fun updateCipher(@Path("id") id: String, @Body body: CipherRequest): CipherDto

    @PUT("api/ciphers/{id}/share")
    suspend fun shareCipher(@Path("id") id: String, @Body body: CipherShareRequest): CipherDto

    @PUT("api/ciphers/{id}/collections")
    suspend fun updateCollections(@Path("id") id: String, @Body body: CollectionIdsRequest)

    /** Soft delete → cestino. */
    @PUT("api/ciphers/{id}/delete")
    suspend fun softDelete(@Path("id") id: String)

    @PUT("api/ciphers/{id}/restore")
    suspend fun restore(@Path("id") id: String): CipherDto

    @DELETE("api/ciphers/{id}")
    suspend fun deletePermanently(@Path("id") id: String)

    // --- Folders ------------------------------------------------------------------------------

    @POST("api/folders")
    suspend fun createFolder(@Body body: FolderRequest): FolderDto

    @PUT("api/folders/{id}")
    suspend fun updateFolder(@Path("id") id: String, @Body body: FolderRequest): FolderDto

    @DELETE("api/folders/{id}")
    suspend fun deleteFolder(@Path("id") id: String)

    // --- Attachments --------------------------------------------------------------------------

    @POST("api/ciphers/{id}/attachment/v2")
    suspend fun createAttachment(@Path("id") cipherId: String, @Body body: AttachmentUploadRequest): AttachmentUploadResponse

    @Multipart
    @POST("api/ciphers/{id}/attachment/{attachmentId}")
    suspend fun uploadAttachment(
        @Path("id") cipherId: String,
        @Path("attachmentId") attachmentId: String,
        @Part data: MultipartBody.Part,
    )

    @GET("api/ciphers/{id}/attachment/{attachmentId}")
    suspend fun getAttachment(@Path("id") cipherId: String, @Path("attachmentId") attachmentId: String): AttachmentDto

    @Streaming
    @GET
    suspend fun download(@Url url: String): ResponseBody

    @DELETE("api/ciphers/{id}/attachment/{attachmentId}")
    suspend fun deleteAttachment(@Path("id") cipherId: String, @Path("attachmentId") attachmentId: String)

    // --- Organizzazioni (condivisione con altri utenti) ----------------------------------------

    @POST("api/organizations")
    suspend fun createOrganization(@Body body: com.anxdroid.tombonotes.data.remote.dto.OrganizationCreateRequest): com.anxdroid.tombonotes.data.remote.dto.OrganizationResponse

    @POST("api/organizations/{orgId}/collections")
    suspend fun createCollection(
        @Path("orgId") orgId: String,
        @Body body: com.anxdroid.tombonotes.data.remote.dto.CollectionCreateRequest,
    ): com.anxdroid.tombonotes.data.remote.dto.OrgCollectionResponse

    @GET("api/organizations/{orgId}/users")
    suspend fun organizationUsers(@Path("orgId") orgId: String): com.anxdroid.tombonotes.data.remote.dto.ListResponse<com.anxdroid.tombonotes.data.remote.dto.OrgUserDto>

    @POST("api/organizations/{orgId}/users/invite")
    suspend fun inviteUsers(@Path("orgId") orgId: String, @Body body: com.anxdroid.tombonotes.data.remote.dto.InviteRequest)

    @GET("api/users/{userId}/public-key")
    suspend fun userPublicKey(@Path("userId") userId: String): com.anxdroid.tombonotes.data.remote.dto.UserPublicKeyResponse

    @POST("api/organizations/{orgId}/users/{orgUserId}/confirm")
    suspend fun confirmUser(
        @Path("orgId") orgId: String,
        @Path("orgUserId") orgUserId: String,
        @Body body: com.anxdroid.tombonotes.data.remote.dto.ConfirmRequest,
    )

    @GET("api/organizations/{orgId}/collections/{collectionId}/users")
    suspend fun collectionUsers(@Path("orgId") orgId: String, @Path("collectionId") collectionId: String): List<com.anxdroid.tombonotes.data.remote.dto.CollectionAccess>

    @PUT("api/organizations/{orgId}/collections/{collectionId}/users")
    suspend fun updateCollectionUsers(
        @Path("orgId") orgId: String,
        @Path("collectionId") collectionId: String,
        @Body body: List<com.anxdroid.tombonotes.data.remote.dto.CollectionAccess>,
    )

    companion object {
        const val CLIENT_ID = "mobile"
        const val DEVICE_TYPE_ANDROID = "0"
    }
}
