package com.anxdroid.tombonotes.core.capture

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.anxdroid.tombonotes.MainActivity
import com.anxdroid.tombonotes.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/**
 * Screenshot → nuova nota con l'immagine e la tela già aperta per scriverci sopra (come la "Scrittura su
 * schermo" di Samsung). Android non permette catture silenziose: si usa MediaProjection, che mostra ogni volta
 * la conferma di sistema. Lo screenshot resta solo in memoria finché non viene cifrato come allegato.
 */
object ScreenCapture {
    const val ACTION_SCREENSHOT = "com.anxdroid.tombonotes.action.SCREENSHOT"
    private const val LAUNCHER_ALIAS = "com.anxdroid.tombonotes.core.capture.ScreenshotLauncher"

    /** Risultato della cattura per l'attività trasparente (JPEG, oppure vuoto se fallita). */
    internal val captured = MutableStateFlow<ByteArray?>(null)

    /** Screenshot in attesa di diventare una nota (consumato dopo lo sblocco del vault). */
    private val _pending = MutableStateFlow<ByteArray?>(null)
    val pending: StateFlow<ByteArray?> = _pending.asStateFlow()
    fun consume(): ByteArray? = _pending.value.also { _pending.value = null }
    internal fun deliver(jpeg: ByteArray) { _pending.value = jpeg }

    /** Avvia la cattura (riquadro, scorciatoia): l'attività è in un task proprio, sopra l'app corrente. */
    fun intent(context: Context): Intent = Intent(context, ScreenCaptureActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

    fun isLauncherEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(ComponentName(context, LAUNCHER_ALIAS)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun setLauncherEnabled(context: Context, enabled: Boolean) = context.packageManager.setComponentEnabledSetting(
        ComponentName(context, LAUNCHER_ALIAS),
        if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.DONT_KILL_APP,
    )

    /** Image (RGBA, con eventuale padding di riga) → JPEG ≤ 2048 px, come le foto dell'editor. */
    internal fun toJpeg(bmp: Bitmap, maxSide: Int = 2048, quality: Int = 92): ByteArray {
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
        val out = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        return ByteArrayOutputStream().use { s -> out.compress(Bitmap.CompressFormat.JPEG, quality, s); s.toByteArray() }
    }
}

/**
 * Attività trasparente: chiede il consenso alla cattura, avvia il servizio e resta (invisibile) finché lo
 * screenshot è pronto; poi apre Tombo. Restare in primo piano evita i limiti sull'avvio di attività dal background.
 */
class ScreenCaptureActivity : ComponentActivity() {
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode != Activity.RESULT_OK || data == null) { finishQuietly(); return@registerForActivityResult }
        ScreenCapture.captured.value = null
        val svc = Intent(this, ScreenCaptureService::class.java)
            .putExtra(ScreenCaptureService.EXTRA_CODE, r.resultCode)
            .putExtra(ScreenCaptureService.EXTRA_DATA, data)
        androidx.core.content.ContextCompat.startForegroundService(this, svc)
        lifecycleScope.launch {
            val jpeg = withTimeoutOrNull(8_000) { ScreenCapture.captured.filterNotNull().first() }
            ScreenCapture.captured.value = null
            if (jpeg == null || jpeg.isEmpty()) {
                Toast.makeText(this@ScreenCaptureActivity, "Screenshot non riuscito", Toast.LENGTH_SHORT).show()
            } else {
                ScreenCapture.deliver(jpeg)
                startActivity(Intent(this@ScreenCaptureActivity, MainActivity::class.java)
                    .setAction(ScreenCapture.ACTION_SCREENSHOT)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
            finishQuietly()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            consent.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        }
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}

/** Servizio in primo piano (obbligatorio per MediaProjection): cattura un fotogramma e si ferma. */
class ScreenCaptureService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var done = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        if (data == null) { finish(null); return START_NOT_STICKY }
        val p = runCatching { getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data) }
            .onFailure { Log.w(TAG, "getMediaProjection", it) }.getOrNull()
        if (p == null) { finish(null); return START_NOT_STICKY }
        projection = p
        // Android 14+: la callback va registrata prima di creare il display virtuale.
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { finish(null) }
        }, handler)
        // Attesa breve: la finestra di consenso deve sparire prima del fotogramma.
        handler.postDelayed({ capture(p) }, 650)
        handler.postDelayed({ finish(null) }, 6_000)
        return START_NOT_STICKY
    }

    private fun capture(p: MediaProjection) {
        if (done) return
        val m = metrics()
        val r = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ ir ->
            if (done) return@setOnImageAvailableListener
            val image = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            val jpeg = runCatching {
                image.use {
                    val plane = it.planes[0]
                    val rowPixels = plane.rowStride / plane.pixelStride
                    val padded = Bitmap.createBitmap(rowPixels, it.height, Bitmap.Config.ARGB_8888)
                    padded.copyPixelsFromBuffer(plane.buffer)
                    val bmp = Bitmap.createBitmap(padded, 0, 0, it.width, it.height)
                    ScreenCapture.toJpeg(bmp)
                }
            }.onFailure { Log.w(TAG, "conversione", it) }.getOrNull()
            finish(jpeg)
        }, handler)
        display = runCatching {
            p.createVirtualDisplay("tombo-screenshot", m.widthPixels, m.heightPixels, m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler)
        }.onFailure { Log.w(TAG, "createVirtualDisplay", it) }.getOrNull()
        if (display == null) finish(null)
    }

    private fun metrics(): DisplayMetrics {
        val wm = getSystemService(WindowManager::class.java)
        val dm = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            dm.widthPixels = b.width(); dm.heightPixels = b.height(); dm.densityDpi = resources.displayMetrics.densityDpi
        } else {
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        }
        return dm
    }

    private fun finish(jpeg: ByteArray?) {
        if (done) return
        done = true
        ScreenCapture.captured.value = jpeg ?: ByteArray(0)
        handler.removeCallbacksAndMessages(null)
        runCatching { display?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notif_channel_capture), NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_screenshot)
            .setContentTitle("Screenshot per Tombo Notes")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIFICATION_ID, n)
    }

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "screen_capture"
        private const val NOTIFICATION_ID = 4711
        private const val TAG = "TomboCapture"
    }
}

/** Riquadro delle Impostazioni rapide "Screenshot in Tombo". */
class ScreenshotTileService : TileService() {
    override fun onClick() {
        super.onClick()
        val intent = ScreenCapture.intent(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") startActivityAndCollapse(intent)
        }
    }
}
