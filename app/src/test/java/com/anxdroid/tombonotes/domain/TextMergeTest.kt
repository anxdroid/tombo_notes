package com.anxdroid.tombonotes.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class TextMergeTest {
    private val base = "# Spesa\n- [ ] latte\n- [ ] pane\n- [ ] uova\nfine"

    @Test
    fun disjointEdits_mergeCleanly() {
        val local = "# Spesa\n- [x] latte\n- [ ] pane\n- [ ] uova\nfine"          // spunta latte
        val remote = "# Spesa\n- [ ] latte\n- [ ] pane\n- [ ] uova\n- [ ] burro\nfine" // aggiunge burro
        val r = TextMerge.merge3(base, local, remote)
        assertEquals("# Spesa\n- [x] latte\n- [ ] pane\n- [ ] uova\n- [ ] burro\nfine", r.text)
        assertEquals(0, r.conflicts)
    }

    @Test
    fun oneSideUnchanged_takesOther() {
        val remote = base.replace("pane", "pane integrale")
        assertEquals(remote, TextMerge.merge3(base, base, remote).text)
        assertEquals(remote, TextMerge.merge3(base, remote, base).text)
    }

    @Test
    fun sameLineEditedDifferently_keepsBoth() {
        val local = base.replace("uova", "uova (6)")
        val remote = base.replace("uova", "uova bio")
        val r = TextMerge.merge3(base, local, remote)
        assertEquals(1, r.conflicts)
        assertEquals("# Spesa\n- [ ] latte\n- [ ] pane\n- [ ] uova (6)\n- [ ] uova bio\nfine", r.text)
    }

    @Test
    fun bothAddAtEnd_andDelete() {
        val local = "# Spesa\n- [ ] latte\n- [ ] uova\nfine"                    // elimina pane
        val remote = "# Spesa\n- [ ] latte\n- [ ] pane\n- [ ] uova\nfine\n[[ink:abc]]" // aggiunge disegno
        val r = TextMerge.merge3(base, local, remote)
        assertEquals("# Spesa\n- [ ] latte\n- [ ] uova\nfine\n[[ink:abc]]", r.text)
        assertEquals(0, r.conflicts)
    }

    @Test
    fun identicalEdits_noConflict() {
        val both = base + "\nnuova riga"
        val r = TextMerge.merge3(base, both, both)
        assertEquals(both, r.text)
        assertEquals(0, r.conflicts)
    }
}
