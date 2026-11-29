package com.anxdroid.tombonotes.core.present

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.view.Display
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.util.Log
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

/** Stampa (e "Salva come PDF") tramite il servizio di stampa di Android. */
object NotePrinter {
    /** La WebView deve restare viva fino alla fine del lavoro di stampa. */
    private var pending: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun print(activity: Activity, note: NoteSnapshot) {
        val web = WebView(activity)
        web.settings.javaScriptEnabled = false
        web.settings.blockNetworkLoads = true // solo contenuto locale (immagini incorporate come data URI)
        web.settings.allowFileAccess = false
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                val name = note.title.ifBlank { "Nota" }.take(60)
                val pm = activity.getSystemService(PrintManager::class.java)
                pm.print(name, view.createPrintDocumentAdapter(name), PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build())
                pending = null
            }
        }
        pending = web
        web.loadDataWithBaseURL(null, NoteHtml.build(note), "text/html", "utf-8", null)
    }
}

/**
 * Schermo secondario (Miracast in modalità "schermo esteso", HDMI, Samsung DeX, emulatori di display):
 * l'API Presentation mostra la schermata corrente sulla TV mentre il tablet resta libero.
 */
class NoteScreenPresentation(context: Context, display: Display) : Presentation(context, display) {
    private lateinit var image: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        image = ImageView(context).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        setContentView(image)
    }

    fun show(page: Bitmap) { if (::image.isInitialized) image.setImageBitmap(page) }

    companion object {
        /** Primo display adatto a una presentazione, se collegato. */
        fun findDisplay(context: Context): Display? =
            context.getSystemService(DisplayManager::class.java).getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull()

        /** Impostazioni di trasmissione dello schermo (Smart View / Miracast / Cast di sistema). */
        fun openSystemCast(context: Context) {
            val intents = listOf(
                Intent("com.samsung.android.smartmirroring.CONNECT"), // Smart View (Samsung), se presente
                Intent(Settings.ACTION_CAST_SETTINGS),
                Intent("android.settings.WIFI_DISPLAY_SETTINGS"),
            )
            for (i in intents) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { context.startActivity(i) }.isSuccess) return
            }
        }
    }
}

/**
 * Server HTTP minimo per il Chromecast: serve solo le schermate JPEG della presentazione corrente, sotto un
 * percorso casuale (128 bit), solo all'indirizzo del dispositivo Cast se noto, e solo finché la trasmissione è attiva.
 */
class PageServer {
    private var server: ServerSocket? = null
    private val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    @Volatile private var pages: List<ByteArray> = emptyList()
    @Volatile var allowed: InetAddress? = null
    @Volatile private var version = 0

    val running get() = server != null

    fun start(): Boolean {
        if (server != null) return true
        val s = runCatching { ServerSocket(0, 8) }.getOrNull() ?: return false
        server = s
        Thread({
            while (!s.isClosed) {
                val client = runCatching { s.accept() }.getOrNull() ?: break
                Thread({ handle(client) }, "tombo-cast-client").apply { isDaemon = true }.start()
            }
        }, "tombo-cast-server").apply { isDaemon = true }.start()
        return true
    }

    fun stop() { runCatching { server?.close() }; server = null; pages = emptyList() }

    fun publish(jpegs: List<ByteArray>) { pages = jpegs; version++ }

    /** URL della schermata (con versione, così il ricevitore non usa una copia in cache). */
    fun url(index: Int): String? {
        val s = server ?: return null
        val ip = localIp() ?: return null
        return "http://${ip.hostAddress}:${s.localPort}/$token/$version/$index.jpg"
    }

    private fun handle(socket: Socket) = socket.use { sock ->
        sock.soTimeout = 10_000
        val reqLine = sock.getInputStream().bufferedReader().readLine().orEmpty()
        val out = sock.getOutputStream()
        val allowedIp = allowed
        if (allowedIp != null && sock.inetAddress != allowedIp) return@use respond(out, 403, "text/plain", "forbidden".toByteArray())
        val path = reqLine.split(' ').getOrNull(1).orEmpty()
        val parts = path.trim('/').split('/')
        val page = if (parts.size == 3 && parts[0] == token) parts[2].removeSuffix(".jpg").toIntOrNull()?.let { pages.getOrNull(it) } else null
        if (page == null) respond(out, 404, "text/plain", "not found".toByteArray())
        else respond(out, 200, "image/jpeg", page)
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val status = when (code) { 200 -> "OK"; 403 -> "Forbidden"; else -> "Not Found" }
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    private fun localIp(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
    }.onFailure { Log.w("TomboCast", "IP locale", it) }.getOrNull()
}
