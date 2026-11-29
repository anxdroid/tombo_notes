package com.anxdroid.tombonotes.core.geo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

/**
 * Mappa a tessere raster OpenStreetMap, senza chiavi API né SDK di terzi.
 * Privacy: le tessere sono richieste a tile.openstreetmap.org, quindi il server vede la zona (non la nota)
 * e la cache resta solo in memoria.
 */
object TileSource {
    private val client = OkHttpClient()
    private val cache = object : LruCache<String, Bitmap>(64) {}
    private val missing = HashSet<String>()

    suspend fun load(z: Int, x: Int, y: Int): ImageBitmap? {
        val n = 1 shl z
        if (y !in 0 until n) return null
        val xx = ((x % n) + n) % n
        val key = "$z/$xx/$y"
        cache.get(key)?.let { return it.asImageBitmap() }
        if (key in missing) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url("https://tile.openstreetmap.org/$key.png")
                    .header("User-Agent", "TomboNotes/1.0 (note app; contatto: github.com/anxdroid/tombo_notes)").build()
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    BitmapFactory.decodeStream(r.body.byteStream())
                }
            }.getOrNull()?.also { cache.put(key, it) }?.asImageBitmap() ?: run { synchronized(missing) { missing += key }; null }
        }
    }

    // Proiezione Web Mercator: coordinate "mondo" in pixel di tessera da 256.
    fun worldX(lon: Double, z: Int) = (lon + 180.0) / 360.0 * 256.0 * 2.0.pow(z)
    fun worldY(lat: Double, z: Int): Double {
        val r = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1.0 - ln(tan(r) + 1.0 / kotlin.math.cos(r)) / PI) / 2.0 * 256.0 * 2.0.pow(z)
    }
    fun lon(wx: Double, z: Int) = wx / (256.0 * 2.0.pow(z)) * 360.0 - 180.0
    fun lat(wy: Double, z: Int): Double {
        val n = PI - 2.0 * PI * wy / (256.0 * 2.0.pow(z))
        return Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(n)))
    }
}

/**
 * Mappa con puntatore sulla posizione [lat],[lon]. Con [interactive] si trascina per spostarsi;
 * il livello di zoom si cambia da fuori ([zoom]).
 */
@Composable
fun TileMap(lat: Double, lon: Double, zoom: Int, modifier: Modifier = Modifier, interactive: Boolean = false) {
    val density = LocalDensity.current.density
    // Spostamento dell'utente in pixel (a densità 1) rispetto al puntatore, azzerato a ogni cambio di zoom.
    var panX by remember(zoom) { mutableDoubleStateOf(0.0) }
    var panY by remember(zoom) { mutableDoubleStateOf(0.0) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val gestures = if (interactive) Modifier.pointerInput(zoom) {
        detectDragGestures { change, drag -> change.consume(); panX -= drag.x / density; panY -= drag.y / density }
    } else Modifier

    val w = size.width / density; val h = size.height / density
    val pinWx = TileSource.worldX(lon, zoom); val pinWy = TileSource.worldY(lat, zoom)
    val left = pinWx + panX - w / 2; val top = pinWy + panY - h / 2
    val tiles = buildList {
        if (w > 0) for (ty in floor(top / 256).toInt()..floor((top + h) / 256).toInt())
            for (tx in floor(left / 256).toInt()..floor((left + w) / 256).toInt()) add(tx to ty)
    }
    val images = tiles.map { (tx, ty) ->
        produceState<ImageBitmap?>(null, zoom, tx, ty) { value = TileSource.load(zoom, tx, ty) }
    }
    Canvas(modifier.onSizeChanged { size = it }.then(gestures)) {
        drawRect(Color(0xFFE8E4DC))
        tiles.forEachIndexed { i, (tx, ty) ->
            val img = images[i].value ?: return@forEachIndexed
            drawImage(
                img, dstOffset = IntOffset(((tx * 256 - left) * density).toInt(), ((ty * 256 - top) * density).toInt()),
                dstSize = IntSize((256 * density).toInt() + 1, (256 * density).toInt() + 1),
            )
        }
        // Puntatore: goccia rossa con la punta sulla posizione.
        val px = ((pinWx - left) * density).toFloat(); val py = ((pinWy - top) * density).toFloat()
        val r = 11f * density
        val path = Path().apply {
            moveTo(px, py)
            cubicTo(px - r * 0.2f, py - r * 1.2f, px - r * 1.35f, py - r * 1.5f, px - r * 1.35f, py - r * 2.3f)
            cubicTo(px - r * 1.35f, py - r * 3.3f, px + r * 1.35f, py - r * 3.3f, px + r * 1.35f, py - r * 2.3f)
            cubicTo(px + r * 1.35f, py - r * 1.5f, px + r * 0.2f, py - r * 1.2f, px, py)
            close()
        }
        drawPath(path, Color(0xFFE53935))
        drawPath(path, Color.White, style = androidx.compose.ui.graphics.drawscope.Stroke(2f * density))
        drawCircle(Color.White, r * 0.55f, Offset(px, py - r * 2.3f))
    }
}
