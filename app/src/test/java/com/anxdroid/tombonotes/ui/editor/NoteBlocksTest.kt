package com.anxdroid.tombonotes.ui.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.anxdroid.tombonotes.domain.Folder
import com.anxdroid.tombonotes.domain.buildTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteBlocksTest {

    @Test
    fun markdown_roundTrip() {
        val md = """
            # Titolo
            ## Sotto
            Testo **grassetto** e *corsivo*
            - punto
            - [ ] da fare
            - [x] fatto
            [[ink:0f8c-11aa]]
            [[img:abcd-1234]]
            [[audio:a0d10-77]]

            fine
        """.trimIndent()
        val blocks = NoteBlocks.parse(md)
        assertEquals(md, NoteBlocks.serialize(blocks))
        val check = blocks[4] as NoteBlock.Text
        assertEquals(TextKind.Check, check.kind)
        assertEquals("da fare", check.value.text)
        assertTrue((blocks[5] as NoteBlock.Text).checked)
        assertEquals("0f8c-11aa", (blocks[6] as NoteBlock.Ink).inkId)
        assertEquals("a0d10-77", (blocks[8] as NoteBlock.Audio).audioId)
    }

    @Test
    fun emptyNote_serializesToEmpty() {
        assertEquals("", NoteBlocks.serialize(NoteBlocks.parse("")))
    }

    @Test
    fun toggleInline_wrapsAndUnwraps() {
        val v = TextFieldValue("ciao mondo", TextRange(5, 10))
        val bold = NoteBlocks.toggleInline(v, "**")
        assertEquals("ciao **mondo**", bold.text)
        assertEquals(TextRange(7, 12), bold.selection)
        val plain = NoteBlocks.toggleInline(bold, "**")
        assertEquals("ciao mondo", plain.text)

        val empty = NoteBlocks.toggleInline(TextFieldValue("ab", TextRange(1)), "*")
        assertEquals("a**b", empty.text)
        assertEquals(TextRange(2), empty.selection)
    }

    @Test
    fun folderTree_nestsBySlash() {
        val tree = buildTree(
            listOf(Folder("1", "Lavoro"), Folder("2", "Lavoro/Progetti"), Folder("3", "Casa/Ricette/Dolci")),
        ) { it.path }
        assertEquals(listOf("Casa", "Lavoro"), tree.map { it.segment })
        val casa = tree[0]
        assertEquals(null, casa.item) // cartella implicita
        assertEquals("Casa/Ricette/Dolci", casa.children[0].children[0].fullPath)
        assertEquals("2", tree[1].children[0].item?.id)
    }

    @Test
    fun place_roundTripAndPreview() {
        val md = "Prima\n[[geo:45.464200,9.190000|Duomo]]\n[[geo:-33.865143,151.209900]]"
        val blocks = NoteBlocks.parse(md)
        val p = blocks[1] as NoteBlock.Place
        assertEquals(45.4642, p.lat, 1e-9); assertEquals("Duomo", p.label)
        val q = blocks[2] as NoteBlock.Place
        assertEquals(-33.865143, q.lat, 1e-9); assertEquals("", q.label)
        assertEquals(md, NoteBlocks.serialize(blocks))
        assertEquals("Prima\n📍\n📍", com.anxdroid.tombonotes.domain.NoteMarkup.preview(md))
        // l'etichetta non può rompere la sintassi
        assertEquals("[[geo:1.000000,2.000000|a b c]]", com.anxdroid.tombonotes.domain.NoteMarkup.geoMarkup(1.0, 2.0, "a]|b\nc"))
    }
}
