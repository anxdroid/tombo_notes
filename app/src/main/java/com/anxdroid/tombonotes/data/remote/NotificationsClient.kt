package com.anxdroid.tombonotes.data.remote

import android.util.Log
import com.anxdroid.tombonotes.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import javax.inject.Inject
import javax.inject.Singleton

/** Evento push di Vaultwarden (sottoinsieme rilevante per le note). */
sealed interface ServerEvent {
    data class CipherChanged(val id: String) : ServerEvent
    data class CipherDeleted(val id: String) : ServerEvent
    data object FullSync : ServerEvent
}

/**
 * Client dell'hub notifiche di Vaultwarden (`/notifications/hub`, SignalR su WebSocket con
 * MessagePack). Riceve in tempo reale le modifiche fatte da altri dispositivi/utenti: è la base
 * della modifica contemporanea. Gli eventi generati da questo stesso dispositivo (ContextId =
 * deviceIdentifier) vengono ignorati. Riconnessione automatica con backoff.
 */
@Singleton
class NotificationsClient @Inject constructor(
    private val apiProvider: ApiProvider,
    private val tokens: TokenManager,
) {
    private val _events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<ServerEvent> = _events.asSharedFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private var job: Job? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var deviceId: String? = null

    fun start(scope: CoroutineScope, ownDeviceId: String) {
        deviceId = ownDeviceId
        if (job?.isActive == true) return
        job = scope.launch {
            var backoff = 2_000L
            while (isActive) {
                val opened = runCatching { connectOnce() }.getOrDefault(false)
                if (opened) backoff = 2_000L
                // Attesa fino alla chiusura del socket, poi riconnessione.
                while (isActive && socket != null) delay(1_000)
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
        // Ping SignalR periodico per mantenere viva la connessione dietro proxy/NAT.
        scope.launch {
            while (job?.isActive == true) {
                delay(15_000)
                socket?.send(MsgPack.PING.toByteString())
            }
        }
    }

    fun stop() {
        job?.cancel(); job = null
        socket?.close(1000, "lock"); socket = null
        _connected.value = false
    }

    private suspend fun connectOnce(): Boolean {
        apiProvider.ensureFreshToken()
        val token = tokens.accessToken ?: return false
        val base = apiProvider.baseUrl ?: return false
        val url = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") +
            "notifications/hub?access_token=$token"
        val request = Request.Builder().url(url).build()
        socket = apiProvider.okHttpClient().newWebSocket(request, Listener())
        return true
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("{\"protocol\":\"messagepack\",\"version\":1}\u001e")
            _connected.value = true
            log("connesso")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val data = bytes.toByteArray()
            // Vaultwarden risponde all'handshake con "{}\u001e" in un frame binario: non è MessagePack.
            if (data.isNotEmpty() && data[0] == '{'.code.toByte() && data.last() == 0x1e.toByte()) {
                log("handshake ok")
                return
            }
            runCatching {
                for (frame in MsgPack.splitFrames(data)) {
                    runCatching { handle(MsgPack.decode(frame)) }.onFailure { log("messaggio non valido: ${it.message}") }
                }
            }.onFailure { log("frame non valido: ${it.message}") }
        }

        override fun onMessage(webSocket: WebSocket, text: String) = Unit // risposta all'handshake "{}"

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closed("chiuso $code")
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = closed("errore ${t.message}")

        private fun closed(why: String) {
            log(why)
            _connected.value = false
            socket = null
        }
    }

    /** Invocazione SignalR: [1, headers, invocationId, "ReceiveMessage", [ {ContextId, Type, Payload} ]]. */
    private fun handle(msg: Any?) {
        val arr = msg as? List<*> ?: return
        if ((arr.getOrNull(0) as? Long) != 1L) return // ignora ping (6) e altri tipi
        if (arr.getOrNull(3) != "ReceiveMessage") return
        val update = (arr.getOrNull(4) as? List<*>)?.firstOrNull() as? Map<*, *> ?: return
        val context = update["ContextId"] as? String
        if (context != null && context == deviceId) return // modifica fatta da questo dispositivo
        val type = (update["Type"] as? Long)?.toInt() ?: return
        val payload = update["Payload"] as? Map<*, *>
        val id = payload?.get("Id") as? String
        val event = when (type) {
            0, 1 -> id?.let { ServerEvent.CipherChanged(it) }              // SyncCipherUpdate / Create
            2, 9 -> id?.let { ServerEvent.CipherDeleted(it) }               // SyncLoginDelete / SyncCipherDelete
            3, 4, 5, 6, 7, 8 -> ServerEvent.FullSync                         // cartelle, vault, chiavi org
            else -> null
        } ?: return
        log("evento $type ${id ?: ""}")
        _events.tryEmit(event)
    }

    private fun log(msg: String) {
        if (BuildConfig.DEBUG) Log.d("TomboPush", msg)
    }
}
