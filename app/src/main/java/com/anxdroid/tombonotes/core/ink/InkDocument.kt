@file:OptIn(androidx.ink.brush.ExperimentalInkCustomBrushApi::class)

package com.anxdroid.tombonotes.core.ink

import android.graphics.Canvas
import android.graphics.Matrix
import androidx.ink.brush.Brush
import androidx.ink.brush.BrushFamily
import androidx.ink.brush.StockBrushes
import androidx.ink.geometry.Box
import androidx.ink.geometry.ImmutableBox
import androidx.ink.geometry.ImmutableVec
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.storage.decode
import androidx.ink.storage.encode
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInputBatch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

enum class BrushKind(val code: Int) {
    Pen(0), Marker(1), Highlighter(2), Custom(255);

    fun family(): BrushFamily = when (this) {
        Pen -> TomboBrushes.pen
        Marker -> StockBrushes.marker()
        Highlighter -> StockBrushes.highlighter()
        Custom -> StockBrushes.pressurePen()
    }

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: Custom
    }
}

/**
 * Pennelli personalizzati. La "pressurePen" standard di Ink varia lo spessore in un intervallo
 * stretto: con la S Pen (pressione continua 0..1, misurata su Galaxy S23 Ultra) l'utente vedeva
 * solo due livelli. La penna Tombo mappa la pressione normalizzata sul moltiplicatore di
 * dimensione 0,3×–1,7×, con risposta lineare e smorzamento di 12 ms.
 * Il tipo di pennello è salvato nel .tink come codice: cambiare la curva ridisegna anche i disegni
 * esistenti (gli input con la pressione restano invariati).
 */
// Costruttori del pennello custom marcati @RestrictTo in Ink 1.0.0 (API sperimentale): funzionano a
// runtime (verificato su S23); la versione di Ink è fissata, da ricontrollare a ogni aggiornamento.
@android.annotation.SuppressLint("RestrictedApi")
object TomboBrushes {
    val pen: BrushFamily by lazy {
        val pressure = androidx.ink.brush.BrushBehavior(
            androidx.ink.brush.BrushBehavior.Source.NORMALIZED_PRESSURE,
            androidx.ink.brush.BrushBehavior.Target.SIZE_MULTIPLIER,
            0f, 1f,          // intervallo della pressione
            0.3f, 1.7f,      // intervallo del moltiplicatore di spessore
            androidx.ink.brush.BrushBehavior.OutOfRange.CLAMP,
            androidx.ink.brush.EasingFunction.Predefined.LINEAR,
            12L,
            setOf(androidx.ink.brush.InputToolType.STYLUS),
            null,
        )
        BrushFamily(androidx.ink.brush.BrushTip(behaviors = listOf(pressure)), clientBrushFamilyId = "tombo-pen-v1")
    }
}

/**
 * Un tratto "vivo": i punti originali (posizione, pressione, tilt, orientamento, tempo) sono
 * conservati in [stroke].inputs, quindi il tratto resta modificabile singolarmente
 * (cancellazione, spostamento via [dx]/[dy], cambio colore/spessore) a ogni riapertura.
 */
data class InkStroke(
    val stroke: Stroke,
    val kind: BrushKind,
    val dx: Float = 0f,
    val dy: Float = 0f,
) {
    val transform: Matrix get() = Matrix().apply { setTranslate(dx, dy) }

    fun bounds(): Box? = stroke.shape.computeBoundingBox()?.let { box(it.xMin + dx, it.yMin + dy, it.xMax + dx, it.yMax + dy) }

    fun hitTest(x: Float, y: Float, radius: Float): Boolean {
        val box = ImmutableBox.fromCenterAndDimensions(ImmutableVec(x - dx, y - dy), radius * 2, radius * 2)
        return stroke.shape.computeCoverageIsGreaterThan(box, 0f)
    }

    fun intersects(box: Box): Boolean {
        val local = box(box.xMin - dx, box.yMin - dy, box.xMax - dx, box.yMax - dy)
        return stroke.shape.computeCoverageIsGreaterThan(local, 0f)
    }

    fun moved(ddx: Float, ddy: Float) = copy(dx = dx + ddx, dy = dy + ddy)

    fun recolored(argb: Int) = copy(stroke = stroke.copy(stroke.brush.copyWithColorIntArgb(argb)))

    private companion object {
        /** Box da estremi tramite l'API pubblica (fromTwoPoints è riservata alla libreria). */
        fun box(x1: Float, y1: Float, x2: Float, y2: Float): ImmutableBox =
            ImmutableBox.fromCenterAndDimensions(ImmutableVec((x1 + x2) / 2, (y1 + y2) / 2), x2 - x1, y2 - y1)
    }
}

/**
 * Documento di disegno. Serializzato nel contenitore binario `.tink` (v1):
 *
 * ```
 * "TINK" | u8 version=1 | f32 width | f32 height | i32 strokeCount
 * per tratto:
 *   u8 brushKind  (0 pen, 1 marker, 2 highlighter, 255 custom)
 *   [se 255: i32 len | BrushFamily (ink-storage, protobuf compresso)]
 *   i32 colorArgb | f32 size | f32 epsilon | f32 dx | f32 dy
 *   i32 len | StrokeInputBatch (ink-storage, protobuf compresso)
 * ```
 * La mesh non viene salvata: è ricalcolata deterministicamente da brush + input.
 * Il file viene poi cifrato come allegato Bitwarden (AES-256-CBC + HMAC).
 */
/**
 * Immagine posizionata sul foglio insieme ai tratti (v2): JPEG incorporato nel .tink (il file resta
 * autosufficiente e cifrato come un unico allegato), centro, dimensioni e rotazione in unità logiche.
 */
class InkImage(
    val id: String,
    val jpeg: ByteArray,
    val cx: Float,
    val cy: Float,
    val w: Float,
    val h: Float,
    val rotationDeg: Float,
) {
    /** Bitmap decodificata una sola volta e condivisa tra le copie (i byte non cambiano). */
    var bitmap: android.graphics.Bitmap? = null
        get() = field ?: android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size).also { field = it }
        private set

    fun copy(cx: Float = this.cx, cy: Float = this.cy, w: Float = this.w, h: Float = this.h, rotationDeg: Float = this.rotationDeg) =
        InkImage(id, jpeg, cx, cy, w, h, rotationDeg).also { it.bitmap = bitmap }

    /** Raggio del cerchio che contiene l'immagine ruotata (per bounding box approssimata). */
    val radius: Float get() = kotlin.math.hypot(w / 2, h / 2)

    /** Punto del foglio → coordinate locali dell'immagine (origine al centro, senza rotazione). */
    fun toLocal(x: Float, y: Float): Pair<Float, Float> {
        val r = Math.toRadians(-rotationDeg.toDouble())
        val dx = x - cx; val dy = y - cy
        return (dx * kotlin.math.cos(r) - dy * kotlin.math.sin(r)).toFloat() to (dx * kotlin.math.sin(r) + dy * kotlin.math.cos(r)).toFloat()
    }

    fun contains(x: Float, y: Float): Boolean {
        val (lx, ly) = toLocal(x, y)
        return kotlin.math.abs(lx) <= w / 2 && kotlin.math.abs(ly) <= h / 2
    }
}

data class InkDocument(
    val width: Float,
    val height: Float,
    val strokes: List<InkStroke>,
    val images: List<InkImage> = emptyList(),
) {
    val isEmpty get() = strokes.isEmpty() && images.isEmpty()

    /** Altezza effettivamente occupata (per ritagliare l'anteprima nella nota). */
    fun contentBottom(): Float = (strokes.mapNotNull { it.bounds()?.yMax } + images.map { it.cy + it.radius }).maxOrNull() ?: 0f

    /** Primo punto occupato in verticale. */
    fun contentTop(): Float = (strokes.mapNotNull { it.bounds()?.yMin } + images.map { it.cy - it.radius }).minOrNull() ?: 0f

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(MAGIC)
            out.writeByte(VERSION)
            out.writeFloat(width)
            out.writeFloat(height)
            out.writeInt(strokes.size)
            for (s in strokes) {
                val brush = s.stroke.brush
                out.writeByte(s.kind.code)
                if (s.kind == BrushKind.Custom) {
                    val fam = ByteArrayOutputStream().also { brush.family.encode(it) }.toByteArray()
                    out.writeInt(fam.size); out.write(fam)
                }
                out.writeInt(brush.colorIntArgb)
                out.writeFloat(brush.size)
                out.writeFloat(brush.epsilon)
                out.writeFloat(s.dx)
                out.writeFloat(s.dy)
                val inputs = ByteArrayOutputStream().also { s.stroke.inputs.encode(it) }.toByteArray()
                out.writeInt(inputs.size)
                out.write(inputs)
            }
            // v2: immagini sul foglio
            out.writeInt(images.size)
            for (img in images) {
                out.writeUTF(img.id)
                out.writeInt(img.jpeg.size); out.write(img.jpeg)
                out.writeFloat(img.cx); out.writeFloat(img.cy)
                out.writeFloat(img.w); out.writeFloat(img.h)
                out.writeFloat(img.rotationDeg)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        private val MAGIC = "TINK".toByteArray()
        /** v1: solo tratti. v2: + immagini posizionate (ridimensionate/ruotate). */
        private const val VERSION = 2
        private const val MAX_BLOCK = 32 * 1024 * 1024

        fun empty(width: Float, height: Float) = InkDocument(width, height, emptyList())

        fun decode(data: ByteArray): InkDocument = DataInputStream(ByteArrayInputStream(data)).use { input ->
            val magic = ByteArray(4).also(input::readFully)
            if (!magic.contentEquals(MAGIC)) throw IOException("Not a .tink file")
            val version = input.readUnsignedByte()
            if (version > VERSION) throw IOException("Unsupported .tink version $version")
            val width = input.readFloat()
            val height = input.readFloat()
            val count = input.readInt()
            if (count !in 0..200_000) throw IOException("Invalid stroke count")
            val strokes = ArrayList<InkStroke>(count)
            repeat(count) {
                val kind = BrushKind.of(input.readUnsignedByte())
                val family = if (kind == BrushKind.Custom) {
                    BrushFamily.decode(ByteArrayInputStream(input.readBlock()))
                } else kind.family()
                val color = input.readInt()
                val size = input.readFloat()
                val epsilon = input.readFloat()
                val dx = input.readFloat()
                val dy = input.readFloat()
                val batch = StrokeInputBatch.decode(ByteArrayInputStream(input.readBlock()))
                val brush = Brush.createWithColorIntArgb(family, color, size, epsilon)
                strokes += InkStroke(Stroke(brush, batch), kind, dx, dy)
            }
            val images = if (version >= 2) {
                val n = input.readInt()
                if (n !in 0..500) throw IOException("Invalid image count")
                List(n) {
                    val id = input.readUTF()
                    val jpeg = input.readBlock()
                    InkImage(id, jpeg, input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat())
                }
            } else emptyList()
            InkDocument(width, height, strokes, images)
        }

        private fun DataInputStream.readBlock(): ByteArray {
            val len = readInt()
            if (len !in 0..MAX_BLOCK) throw IOException("Invalid block length")
            return ByteArray(len).also(::readFully)
        }
    }
}

/** Disegno su Canvas (anteprime nella nota, griglia, editor). */
object InkRenderer {
    private val renderer by lazy { CanvasStrokeRenderer.create() }

    fun draw(canvas: Canvas, doc: InkDocument, scale: Float, offsetY: Float = 0f) {
        canvas.save()
        canvas.scale(scale, scale)
        canvas.translate(0f, -offsetY)
        for (img in doc.images) draw(canvas, img)
        for (s in doc.strokes) draw(canvas, s)
        canvas.restore()
    }

    private val imagePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)

    /** Immagine del foglio: traslata al centro, ruotata, scalata alle dimensioni logiche. */
    fun draw(canvas: Canvas, img: InkImage) {
        val bmp = img.bitmap ?: return
        canvas.save()
        canvas.translate(img.cx, img.cy)
        canvas.rotate(img.rotationDeg)
        canvas.drawBitmap(bmp, null, android.graphics.RectF(-img.w / 2, -img.h / 2, img.w / 2, img.h / 2), imagePaint)
        canvas.restore()
    }

    /**
     * Il parametro di trasformazione di CanvasStrokeRenderer è solo informativo (deve descrivere la
     * matrice già applicata al canvas): la traslazione del tratto va applicata al canvas stesso.
     */
    @Suppress("DEPRECATION")
    fun draw(canvas: Canvas, stroke: InkStroke) {
        canvas.save()
        canvas.translate(stroke.dx, stroke.dy)
        renderer.draw(canvas, stroke.stroke, canvas.matrix)
        canvas.restore()
    }
}
