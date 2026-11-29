package com.anxdroid.tombonotes.ui.editor

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.graphics.Color
import java.util.concurrent.atomic.AtomicLong

enum class TextKind(val prefix: String) {
    Paragraph(""), H1("# "), H2("## "), H3("### "), Bullet("- "), Check("- [ ] ");

    val isList get() = this == Bullet || this == Check
}

/**
 * L'editor è a blocchi (una riga Markdown = un blocco), come Samsung Notes che alterna testo,
 * checklist e disegni. Il formato su server resta Markdown puro in `cipher.notes`.
 */
sealed interface NoteBlock {
    val key: Long

    data class Text(
        override val key: Long,
        val kind: TextKind,
        val value: TextFieldValue,
        val checked: Boolean = false,
    ) : NoteBlock

    data class Ink(override val key: Long, val inkId: String) : NoteBlock
    data class Image(override val key: Long, val imageId: String) : NoteBlock
    data class Audio(override val key: Long, val audioId: String) : NoteBlock
    data class Place(override val key: Long, val lat: Double, val lon: Double, val label: String) : NoteBlock
}

object NoteBlocks {
    private val counter = AtomicLong(1)
    fun nextKey() = counter.getAndIncrement()

    private val ink = Regex("""^\[\[ink:([A-Za-z0-9-]+)]]$""")
    private val img = Regex("""^\[\[img:([A-Za-z0-9-]+)]]$""")
    private val audio = Regex("""^\[\[audio:([A-Za-z0-9-]+)]]$""")
    private val check = Regex("""^- \[([ xX])] (.*)$""")

    fun parse(markdown: String): List<NoteBlock> {
        if (markdown.isEmpty()) return listOf(text(TextKind.Paragraph, ""))
        val blocks = markdown.split('\n').map { line -> parseLine(line) }
        return blocks
    }

    fun parseLine(line: String): NoteBlock {
        ink.matchEntire(line.trim())?.let { return NoteBlock.Ink(nextKey(), it.groupValues[1]) }
        img.matchEntire(line.trim())?.let { return NoteBlock.Image(nextKey(), it.groupValues[1]) }
        audio.matchEntire(line.trim())?.let { return NoteBlock.Audio(nextKey(), it.groupValues[1]) }
        com.anxdroid.tombonotes.domain.NoteMarkup.GEO.matchEntire(line.trim())?.let {
            return NoteBlock.Place(nextKey(), it.groupValues[1].toDouble(), it.groupValues[2].toDouble(), it.groupValues[3])
        }
        check.matchEntire(line)?.let {
            return NoteBlock.Text(nextKey(), TextKind.Check, TextFieldValue(it.groupValues[2]), checked = it.groupValues[1] != " ")
        }
        return when {
            line.startsWith("### ") -> text(TextKind.H3, line.removePrefix("### "))
            line.startsWith("## ") -> text(TextKind.H2, line.removePrefix("## "))
            line.startsWith("# ") -> text(TextKind.H1, line.removePrefix("# "))
            line.startsWith("- ") -> text(TextKind.Bullet, line.removePrefix("- "))
            line.startsWith("* ") -> text(TextKind.Bullet, line.removePrefix("* "))
            else -> text(TextKind.Paragraph, line)
        }
    }

    fun serialize(blocks: List<NoteBlock>): String = blocks.joinToString("\n") { b ->
        when (b) {
            is NoteBlock.Ink -> "[[ink:${b.inkId}]]"
            is NoteBlock.Image -> "[[img:${b.imageId}]]"
            is NoteBlock.Audio -> "[[audio:${b.audioId}]]"
            is NoteBlock.Place -> com.anxdroid.tombonotes.domain.NoteMarkup.geoMarkup(b.lat, b.lon, b.label)
            is NoteBlock.Text -> when (b.kind) {
                TextKind.Check -> (if (b.checked) "- [x] " else "- [ ] ") + b.value.text
                else -> b.kind.prefix + b.value.text
            }
        }
    }.let { md ->
        // Un documento composto solo da un paragrafo vuoto equivale a contenuto vuoto.
        if (md.isBlank() && blocks.none { it !is NoteBlock.Text }) "" else md
    }

    fun text(kind: TextKind, s: String, cursor: Int = s.length) =
        NoteBlock.Text(nextKey(), kind, TextFieldValue(s, TextRange(cursor)))

    /**
     * Applica un marcatore inline (`**`, `*`, `~~`) alla selezione: se già presente lo rimuove,
     * altrimenti lo aggiunge; senza selezione inserisce la coppia e mette il cursore in mezzo.
     */
    fun toggleInline(value: TextFieldValue, marker: String): TextFieldValue {
        val text = value.text
        val start = value.selection.min
        val end = value.selection.max
        val m = marker.length
        if (start == end) {
            val newText = text.substring(0, start) + marker + marker + text.substring(start)
            return TextFieldValue(newText, TextRange(start + m))
        }
        val selected = text.substring(start, end)
        val wrappedOutside = start >= m && end + m <= text.length &&
            text.substring(start - m, start) == marker && text.substring(end, end + m) == marker
        return when {
            wrappedOutside -> TextFieldValue(
                text.substring(0, start - m) + selected + text.substring(end + m),
                TextRange(start - m, end - m),
            )
            selected.length >= 2 * m && selected.startsWith(marker) && selected.endsWith(marker) -> {
                val inner = selected.substring(m, selected.length - m)
                TextFieldValue(text.substring(0, start) + inner + text.substring(end), TextRange(start, start + inner.length))
            }
            else -> TextFieldValue(
                text.substring(0, start) + marker + selected + marker + text.substring(end),
                TextRange(start + m, end + m),
            )
        }
    }
}

/**
 * Rende grassetto/corsivo/barrato in linea mantenendo visibili (attenuati) i marcatori Markdown:
 * offset mapping identità ⇒ cursore e selezione restano coerenti con il testo sorgente.
 */
class InlineMarkdownTransformation(private val markerColor: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val s = text.text
        val builder = AnnotatedString.Builder(s)
        val marker = SpanStyle(color = markerColor)
        fun apply(regex: Regex, style: SpanStyle, m: Int) {
            regex.findAll(s).forEach { r ->
                builder.addStyle(style, r.range.first + m, r.range.last + 1 - m)
                builder.addStyle(marker, r.range.first, r.range.first + m)
                builder.addStyle(marker, r.range.last + 1 - m, r.range.last + 1)
            }
        }
        apply(BOLD, SpanStyle(fontWeight = FontWeight.Bold), 2)
        apply(ITALIC, SpanStyle(fontStyle = FontStyle.Italic), 1)
        apply(STRIKE, SpanStyle(textDecoration = TextDecoration.LineThrough), 2)
        return TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
    }

    override fun equals(other: Any?) = other is InlineMarkdownTransformation && other.markerColor == markerColor
    override fun hashCode() = markerColor.hashCode()

    private companion object {
        val BOLD = Regex("""\*\*(?=\S)(.+?)(?<=\S)\*\*""")
        val ITALIC = Regex("""(?<![*\w])\*(?=[^\s*])(.+?)(?<=[^\s*])\*(?![*\w])""")
        val STRIKE = Regex("""~~(?=\S)(.+?)(?<=\S)~~""")
    }
}
