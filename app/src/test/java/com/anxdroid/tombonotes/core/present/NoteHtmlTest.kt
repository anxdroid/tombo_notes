package com.anxdroid.tombonotes.core.present

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteHtmlTest {
    @Test fun inlineMarkdownToHtml() {
        assertEquals("<b>forte</b> e <i>corsivo</i> e <s>via</s>", InlineMarkdown.html("**forte** e *corsivo* e ~~via~~"))
    }

    @Test fun htmlIsEscaped() {
        assertEquals("a &lt;script&gt; &amp; b", InlineMarkdown.html("a <script> & b"))
    }

    @Test fun documentStructure() {
        val html = NoteHtml.build(NoteSnapshot("Spesa <1>", listOf(
            NoteSnapshot.Block.Text(NoteSnapshot.Kind.H1, "Frutta"),
            NoteSnapshot.Block.Text(NoteSnapshot.Kind.Check, "mele", checked = true),
            NoteSnapshot.Block.Text(NoteSnapshot.Kind.Check, "pere"),
            NoteSnapshot.Block.Text(NoteSnapshot.Kind.Paragraph, "fine"),
        )))
        assertTrue(html.contains("<h1 class=\"t\">Spesa &lt;1&gt;</h1>"))
        assertTrue(html.contains("<h1>Frutta</h1><ul><li class=\"c done\">☑ <span>mele</span></li><li class=\"c\">☐ <span>pere</span></li></ul><p>fine</p>"))
    }
}
