package com.anxdroid.tombonotes.core.present

import android.content.Context
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/** Configurazione Google Cast: ricevitore multimediale predefinito (mostra immagini, nessuna registrazione). */
class TomboCastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setStopReceiverApplicationWhenEndingSession(true)
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Trasmissione verso Chromecast / Google TV: le schermate (JPEG) vengono servite da [PageServer] e caricate sul
 * ricevitore predefinito come foto. Ogni cambio di schermata = un nuovo caricamento.
 */
class CastController(private val context: Context) {
    data class Device(val id: String, val name: String, val description: String?)

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()
    private val _connected = MutableStateFlow<String?>(null)
    val connected: StateFlow<String?> = _connected.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private var cast: CastContext? = null
    private val router by lazy { MediaRouter.getInstance(context) }
    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
        .build()
    private val server = PageServer()
    private var title = ""
    private var current = 0
    var available = false; private set

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteRemoved(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteChanged(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = onConnected(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = onConnected(session)
        override fun onSessionEnded(session: CastSession, error: Int) = onDisconnected()
        override fun onSessionStartFailed(session: CastSession, error: Int) { _error.value = "Collegamento non riuscito ($error)"; onDisconnected() }
        override fun onSessionResumeFailed(session: CastSession, error: Int) = onDisconnected()
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
    }

    /** Avvia la ricerca dei dispositivi (richiede Google Play Services). */
    fun start(onReady: () -> Unit = {}) {
        if (cast != null) { router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN); refresh(); return }
        runCatching {
            CastContext.getSharedInstance(context, Executors.newSingleThreadExecutor())
                .addOnSuccessListener { c ->
                    cast = c; available = true
                    c.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
                    router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
                    refresh()
                    c.sessionManager.currentCastSession?.let(::onConnected)
                    onReady()
                }
                .addOnFailureListener { Log.w(TAG, "Cast non disponibile", it); _error.value = "Google Cast non disponibile su questo dispositivo" }
        }.onFailure { Log.w(TAG, "Cast", it); _error.value = "Google Cast non disponibile su questo dispositivo" }
    }

    private fun refresh() {
        _devices.value = router.routes
            .filter { !it.isDefault && it.isEnabled && it.matchesSelector(selector) }
            .map { Device(it.id, it.name, it.description) }
    }

    fun connect(id: String) {
        router.routes.firstOrNull { it.id == id }?.let { router.selectRoute(it) }
    }

    fun disconnect() {
        cast?.sessionManager?.endCurrentSession(true)
        onDisconnected()
    }

    /** Nuove schermate (es. nota modificata o primo invio). */
    fun publish(noteTitle: String, jpegs: List<ByteArray>, page: Int) {
        title = noteTitle
        server.publish(jpegs)
        show(page)
    }

    fun show(page: Int) {
        current = page
        val session = cast?.sessionManager?.currentCastSession ?: return
        val client = session.remoteMediaClient ?: return
        val url = server.url(page) ?: run { _error.value = "Nessuna rete locale: il Chromecast non può raggiungere il tablet"; return }
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_PHOTO).apply { putString(MediaMetadata.KEY_TITLE, title) }
        val info = MediaInfo.Builder(url)
            .setStreamType(MediaInfo.STREAM_TYPE_NONE)
            .setContentType("image/jpeg")
            .setMetadata(meta)
            .build()
        client.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
    }

    private fun onConnected(session: CastSession) {
        server.start()
        server.allowed = runCatching { session.castDevice?.inetAddress }.getOrNull()
        _connected.value = session.castDevice?.friendlyName ?: "Chromecast"
        show(current)
    }

    private fun onDisconnected() {
        _connected.value = null
        server.stop()
    }

    /** Chiusura della presentazione: si ferma la ricerca e la trasmissione. */
    fun release() {
        runCatching { router.removeCallback(routerCallback) }
        cast?.sessionManager?.removeSessionManagerListener(sessionListener, CastSession::class.java)
        if (_connected.value != null) disconnect()
        server.stop()
    }

    companion object { private const val TAG = "TomboCast" }
}
