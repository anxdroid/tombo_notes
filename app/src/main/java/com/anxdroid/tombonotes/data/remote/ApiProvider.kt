package com.anxdroid.tombonotes.data.remote

import com.anxdroid.tombonotes.BuildConfig
import com.anxdroid.tombonotes.data.remote.dto.TokenResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.logging.HttpLoggingInterceptor
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.decodeCertificatePem
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Token OAuth2 in memoria. Il refresh token vive in RAM solo a vault sbloccato;
 * su disco esiste unicamente cifrato (EncString con User Key o blob biometrico).
 */
@Singleton
class TokenManager @Inject constructor() {
    @Volatile var accessToken: String? = null
        private set
    @Volatile private var expiresAtMs: Long = 0
    @Volatile var refreshToken: String? = null
        private set

    /** Notificato quando il server ruota il refresh token (per ri-cifrarlo su disco). */
    @Volatile var onRefreshTokenRotated: (suspend (String) -> Unit)? = null

    fun set(response: TokenResponse) {
        accessToken = response.accessToken
        expiresAtMs = System.currentTimeMillis() + response.expiresIn * 1000
        response.refreshToken?.let { refreshToken = it }
    }

    fun setRefreshToken(token: String) {
        refreshToken = token
    }

    fun isAccessTokenFresh(): Boolean = accessToken != null && System.currentTimeMillis() < expiresAtMs - 60_000

    fun clear() {
        accessToken = null
        refreshToken = null
        expiresAtMs = 0
    }
}

class ServerConfigException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Crea Retrofit/OkHttp per l'URL del server configurato a runtime, con supporto a CA private
 * (PEM incollato/importato dall'utente) in aggiunta alle CA di sistema e utente.
 */
@Singleton
class ApiProvider @Inject constructor(
    private val tokens: TokenManager,
) {
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
        coerceInputValues = true
    }

    private data class Built(val baseUrl: String, val caPem: String?, val api: VaultwardenApi, val client: OkHttpClient)

    @Volatile private var built: Built? = null

    val api: VaultwardenApi
        get() = built?.api ?: throw ServerConfigException("Server not configured")

    val baseUrl: String? get() = built?.baseUrl

    /** Client HTTP configurato (CA custom, auth): usato anche per il WebSocket delle notifiche. */
    fun okHttpClient(): OkHttpClient = built?.client ?: throw ServerConfigException("Server not configured")

    @Synchronized
    fun configure(serverUrl: String, customCaPem: String?) {
        val normalized = normalizeUrl(serverUrl)
        val current = built
        if (current != null && current.baseUrl == normalized && current.caPem == customCaPem) return
        val client = buildClient(customCaPem)
        val retrofit = Retrofit.Builder()
            .baseUrl(normalized)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
        built = Built(normalized, customCaPem, retrofit.create(VaultwardenApi::class.java), client)
    }

    /** Refresh sincrono (usato dall'Authenticator OkHttp e prima delle chiamate). */
    suspend fun refreshAccessToken(): Boolean {
        val refresh = tokens.refreshToken ?: return false
        return try {
            val response = api.refresh(refreshToken = refresh)
            tokens.set(response)
            val rotated = response.refreshToken
            if (rotated != null && rotated != refresh) tokens.onRefreshTokenRotated?.invoke(rotated)
            true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun ensureFreshToken() {
        if (!tokens.isAccessTokenFresh()) refreshAccessToken()
    }

    private fun buildClient(customCaPem: String?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .addInterceptor(ClientHeadersInterceptor())
            .addInterceptor(AuthInterceptor())
            .authenticator(RefreshAuthenticator())

        if (!customCaPem.isNullOrBlank()) {
            val certs = parsePem(customCaPem)
            val handshake = HandshakeCertificates.Builder()
                .addPlatformTrustedCertificates()
                .apply { certs.forEach { addTrustedCertificate(it) } }
                .build()
            builder.sslSocketFactory(handshake.sslSocketFactory(), handshake.trustManager)
        }

        if (BuildConfig.DEBUG) {
            // BASIC: mai HEADERS/BODY, esporrebbero token e EncString.
            builder.addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
        }
        return builder.build()
    }

    private inner class ClientHeadersInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(
            chain.request().newBuilder()
                .header("Device-Type", VaultwardenApi.DEVICE_TYPE_ANDROID)
                .header("Bitwarden-Client-Name", VaultwardenApi.CLIENT_ID)
                .header("Bitwarden-Client-Version", CLIENT_VERSION)
                .header("User-Agent", "TomboNotes/${BuildConfig.VERSION_NAME} (Android)")
                .build()
        )
    }

    private inner class AuthInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val token = tokens.accessToken
            if (token == null || request.url.encodedPath.contains("/identity/") || request.header("Authorization") != null) {
                return chain.proceed(request)
            }
            return chain.proceed(request.newBuilder().header("Authorization", "Bearer $token").build())
        }
    }

    private inner class RefreshAuthenticator : Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            if (response.request.header("Authorization") == null) return null
            if (response.priorResponse != null) return null // un solo tentativo
            val failedToken = response.request.header("Authorization")?.removePrefix("Bearer ")
            synchronized(this) {
                if (tokens.accessToken == failedToken) {
                    val ok = runBlocking { refreshAccessToken() }
                    if (!ok) return null
                }
            }
            val newToken = tokens.accessToken ?: return null
            return response.request.newBuilder().header("Authorization", "Bearer $newToken").build()
        }
    }

    companion object {
        /** Versione client dichiarata: Vaultwarden abilita alcune feature (es. cipher key) in base a questa. */
        const val CLIENT_VERSION = "2025.1.0"

        fun normalizeUrl(input: String): String {
            var url = input.trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
            if (!url.endsWith("/")) url += "/"
            val parsed = try {
                url.toHttpUrl()
            } catch (e: IllegalArgumentException) {
                throw ServerConfigException("URL del server non valido", e)
            }
            if (!parsed.isHttps) throw ServerConfigException("È richiesto HTTPS")
            return parsed.toString()
        }

        fun parsePem(pem: String): List<X509Certificate> {
            val blocks = Regex("-----BEGIN CERTIFICATE-----[\\s\\S]+?-----END CERTIFICATE-----").findAll(pem).map { it.value }.toList()
            if (blocks.isEmpty()) throw ServerConfigException("Nessun certificato PEM trovato")
            return blocks.map {
                try {
                    it.decodeCertificatePem()
                } catch (e: Exception) {
                    throw ServerConfigException("Certificato PEM non valido", e)
                }
            }
        }
    }
}
