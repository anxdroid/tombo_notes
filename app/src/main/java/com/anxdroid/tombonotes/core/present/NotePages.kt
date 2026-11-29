package com.anxdroid.tombonotes.core.present

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.util.Base64
import com.anxdroid.tombonotes.core.ink.InkDocument
import com.anxdroid.tombonotes.core.ink.InkRenderer
import java.io.ByteArrayOutputStream

/** Contenuto di una nota già decifrato, pronto per stampa, presentazione e cast. */
data class NoteSnapshot(
    val title: String,
    val blocks: List<Block>,
) {
    sealed interface Block {
        data class Text(val kind: Kind, val text: String, val checked: Boolean = false) : Block
        /** Foto con l'eventuale annotazione già fusa sopra. */
        data class Picture(val bitmap: Bitmap) : Block
    }
    enum class Kind { Paragraph, H1, H2, H3, Bullet, Check }
}

/** Grassetto, corsivo e barrato in stile Markdown → span Android (i marcatori vengono rimossi). */
internal object InlineMarkdown {
    private val token = Regex("""\*\*(.+?)\*\*|~~(.+?)~~|\*(.+?)\*""")

    fun spans(src: String): CharSequence {
        val out = SpannableStringBuilder()
        var i = 0
        for (m in token.findAll(src)) {
            out.append(src, i, m.range.first)
            val (text, span) = when {
                m.groups[1] != null -> m.groupValues[1] to StyleSpan(Typeface.BOLD)
                m.groups[2] != null -> m.groupValues[2] to StrikethroughSpan()
                else -> m.groupValues[3] to StyleSpan(Typeface.ITALIC)
            }
            val start = out.length
            out.append(text)
            out.setSpan(span, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = m.range.last + 1
        }
        out.append(src, i, src.length)
        return out
    }

    fun html(src: String): String {
        val esc = src.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return token.replace(esc) { m ->
            when {
                m.groups[1] != null -> "<b>${m.groupValues[1]}</b>"
                m.groups[2] != null -> "<s>${m.groupValues[2]}</s>"
                else -> "<i>${m.groupValues[3]}</i>"
            }
        }
    }
}

/** Utilità per costruire le immagini della nota (disegni ritagliati, foto con annotazione). */
object NoteImages {
    /** Disegno ritagliato verticalmente sul contenuto, come l'anteprima nell'editor. */
    fun ink(doc: InkDocument, widthPx: Int = 1400): Bitmap? {
        if (doc.isEmpty) return null
        val top = (doc.contentTop() - 24f).coerceAtLeast(0f)
        val bottom = doc.contentBottom() + 24f
        val scale = widthPx / doc.width
        val h = ((bottom - top) * scale).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        InkRenderer.draw(c, doc, scale, top)
        return bmp
    }

    /** Foto con l'annotazione (stessa scala dell'editor: larghezza logica del foglio = larghezza della foto). */
    fun photo(photo: Bitmap, annotation: InkDocument?): Bitmap {
        if (annotation == null || annotation.isEmpty) return photo
        val out = photo.copy(Bitmap.Config.ARGB_8888, true)
        InkRenderer.draw(Canvas(out), annotation, out.width / annotation.width)
        return out
    }

    fun jpeg(bmp: Bitmap, quality: Int = 88): ByteArray =
        ByteArrayOutputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it); it.toByteArray() }

    fun dataUri(bmp: Bitmap): String = "data:image/jpeg;base64," + Base64.encodeToString(jpeg(bmp, 85), Base64.NO_WRAP)
}

/**
 * Impaginazione in schermate 16:9 (TV, proiettore, presentazione a schermo intero). Un blocco non viene spezzato
 * se entra in una schermata; il testo lungo va a capo tra le righe; le immagini più alte della schermata vengono
 * ridotte. Le stesse schermate vanno al Chromecast (JPEG), allo schermo secondario e alla vista a schermo intero.
 */
class NotePager(private val width: Int = 1920, private val height: Int = 1080) {
    private val margin = width / 20f
    private val contentW = (width - 2 * margin).toInt()
    private val textColor = Color.rgb(0x1B, 0x1C, 0x1F)
    private val accent = Color.rgb(0x1E, 0x5A, 0xA8)

    private fun paint(size: Float, bold: Boolean = false, color: Int = textColor) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
    private val body = height / 24f
    private val titlePaint = paint(body * 1.8f, bold = true, color = accent)
    private fun paintFor(k: NoteSnapshot.Kind) = when (k) {
        NoteSnapshot.Kind.H1 -> paint(body * 1.6f, bold = true)
        NoteSnapshot.Kind.H2 -> paint(body * 1.35f, bold = true)
        NoteSnapshot.Kind.H3 -> paint(body * 1.15f, bold = true)
        else -> paint(body)
    }

    /** Elemento impaginabile: altezza e funzione di disegno (con eventuale porzione di righe). */
    private sealed interface Item {
        val gapBefore: Float
        class TextItem(val layout: StaticLayout, val indent: Float, val marker: String?, val markerPaint: TextPaint, override val gapBefore: Float) : Item
        class PictureItem(val bitmap: Bitmap, override val gapBefore: Float) : Item
    }

    private fun layout(text: CharSequence, p: TextPaint, w: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, p, w).setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.15f).setIncludePad(false).build()

    private fun items(note: NoteSnapshot): List<Item> {
        val list = mutableListOf<Item>()
        list += Item.TextItem(layout(note.title.ifBlank { "Nota senza titolo" }, titlePaint, contentW), 0f, null, titlePaint, 0f)
        for (b in note.blocks) when (b) {
            is NoteSnapshot.Block.Text -> {
                if (b.text.isBlank() && b.kind == NoteSnapshot.Kind.Paragraph) { list += Item.TextItem(layout(" ", paint(body * 0.5f), contentW), 0f, null, titlePaint, 0f); continue }
                val p = paintFor(b.kind)
                val marker = when (b.kind) { NoteSnapshot.Kind.Bullet -> "•"; NoteSnapshot.Kind.Check -> if (b.checked) "☑" else "☐"; else -> null }
                val indent = if (marker != null) body * 1.6f else 0f
                val text = InlineMarkdown.spans(b.text).let {
                    if (b.kind == NoteSnapshot.Kind.Check && b.checked) SpannableStringBuilder(it).apply { setSpan(StrikethroughSpan(), 0, length, 0) } else it
                }
                val gap = when (b.kind) { NoteSnapshot.Kind.H1, NoteSnapshot.Kind.H2, NoteSnapshot.Kind.H3 -> body * 0.8f; else -> body * 0.25f }
                list += Item.TextItem(layout(text, p, (contentW - indent).toInt()), indent, marker, paint(body, color = accent), gap)
            }
            is NoteSnapshot.Block.Picture -> list += Item.PictureItem(b.bitmap, body * 0.6f)
        }
        return list
    }

    /** Disegna tutte le schermate. */
    fun render(note: NoteSnapshot): List<Bitmap> {
        val pages = mutableListOf<Bitmap>()
        var canvas: Canvas? = null
        var y = 0f
        val bottom = height - margin
        fun newPage(): Canvas {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            pages += bmp
            return Canvas(bmp).also { it.drawColor(Color.WHITE); y = margin; canvas = it }
        }
        newPage()
        for (item in items(note)) {
            when (item) {
                is Item.PictureItem -> {
                    val maxH = bottom - margin
                    var w = contentW.toFloat(); var h = w * item.bitmap.height / item.bitmap.width
                    if (h > maxH) { h = maxH; w = h * item.bitmap.width / item.bitmap.height }
                    if (y + item.gapBefore + h > bottom && y > margin) newPage() else y += item.gapBefore
                    val left = margin + (contentW - w) / 2
                    canvas!!.drawBitmap(item.bitmap, null, RectF(left, y, left + w, y + h), Paint(Paint.FILTER_BITMAP_FLAG))
                    y += h
                }
                is Item.TextItem -> {
                    val l = item.layout
                    if (y + item.gapBefore + l.height > bottom && y > margin && l.height <= bottom - margin) newPage() else y += item.gapBefore
                    var line = 0
                    while (line < l.lineCount) {
                        // Quante righe entrano nella schermata corrente
                        var last = line
                        while (last < l.lineCount && y + (l.getLineBottom(last) - l.getLineTop(line)) <= bottom) last++
                        if (last == line) { newPage(); continue }
                        val c = canvas!!
                        c.save()
                        c.translate(margin + item.indent, y - l.getLineTop(line))
                        c.clipRect(0f, l.getLineTop(line).toFloat(), l.width.toFloat(), l.getLineBottom(last - 1).toFloat())
                        l.draw(c)
                        c.restore()
                        if (line == 0 && item.marker != null) c.drawText(item.marker, margin, y + l.getLineBaseline(0) - l.getLineTop(0), item.markerPaint)
                        y += l.getLineBottom(last - 1) - l.getLineTop(line)
                        line = last
                        if (line < l.lineCount) newPage()
                    }
                }
            }
        }
        // Numero di schermata in basso a destra
        if (pages.size > 1) {
            val np = paint(body * 0.6f, color = Color.GRAY).apply { textAlign = Paint.Align.RIGHT }
            pages.forEachIndexed { i, bmp -> Canvas(bmp).drawText("${i + 1}/${pages.size}", width - margin / 2, height - margin / 3, np) }
        }
        return pages
    }
}

/** HTML per la stampa (impaginazione A4 lasciata al sistema di stampa). */
object NoteHtml {
    fun build(note: NoteSnapshot): String = buildString {
        append("""<!doctype html><html><head><meta charset="utf-8"><title>""")
        append(InlineMarkdown.html(note.title))
        append("""</title><style>
            body{font-family:sans-serif;color:#1b1c1f;margin:0;font-size:12pt;line-height:1.4}
            h1.t{color:#1e5aa8;font-size:20pt;margin:0 0 12pt}
            h1{font-size:17pt}h2{font-size:14.5pt}h3{font-size:12.5pt}
            h1,h2,h3{margin:12pt 0 4pt;page-break-after:avoid}
            p{margin:2pt 0;min-height:1em}
            ul{margin:2pt 0;padding-left:18pt}
            li.c{list-style:none;margin-left:-18pt}
            li.done span{text-decoration:line-through;color:#777}
            img{display:block;max-width:100%;max-height:24cm;margin:8pt auto;page-break-inside:avoid}
            </style></head><body>""")
        append("<h1 class=\"t\">").append(InlineMarkdown.html(note.title.ifBlank { "Nota senza titolo" })).append("</h1>")
        var inList = false
        fun closeList() { if (inList) { append("</ul>"); inList = false } }
        for (b in note.blocks) when (b) {
            is NoteSnapshot.Block.Picture -> { closeList(); append("<img src=\"").append(NoteImages.dataUri(b.bitmap)).append("\">") }
            is NoteSnapshot.Block.Text -> {
                val t = InlineMarkdown.html(b.text)
                when (b.kind) {
                    NoteSnapshot.Kind.Bullet -> { if (!inList) { append("<ul>"); inList = true }; append("<li>").append(t).append("</li>") }
                    NoteSnapshot.Kind.Check -> {
                        if (!inList) { append("<ul>"); inList = true }
                        append(if (b.checked) "<li class=\"c done\">☑ <span>" else "<li class=\"c\">☐ <span>").append(t).append("</span></li>")
                    }
                    else -> {
                        closeList()
                        when (b.kind) {
                            NoteSnapshot.Kind.H1 -> append("<h1>").append(t).append("</h1>")
                            NoteSnapshot.Kind.H2 -> append("<h2>").append(t).append("</h2>")
                            NoteSnapshot.Kind.H3 -> append("<h3>").append(t).append("</h3>")
                            else -> append("<p>").append(t.ifEmpty { "&nbsp;" }).append("</p>")
                        }
                    }
                }
            }
        }
        closeList()
        append("</body></html>")
    }
}
