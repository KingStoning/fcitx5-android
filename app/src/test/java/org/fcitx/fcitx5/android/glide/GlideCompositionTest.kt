/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide

import org.fcitx.fcitx5.android.input.glide.GlideComposition
import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GlideCompositionTest {
    private val composition = GlideComposition()

    private fun result(keys: String) = GlideResult(keys, "", 0f, 1f)

    private fun assertContext(signature: String, pending: Char?, previous: String) {
        val context = composition.context(signature, GlideAux.Direct)
        assertEquals(pending ?: '\u0000', context.pendingInitial)
        assertEquals(previous, context.previousSyllable)
        assertEquals(GlideAux.Direct, context.aux)
    }

    @Test
    fun taps() {
        assertContext("", null, "")
        composition.onLetter("", 'n', "1")
        assertContext("1", 'n', "")
        composition.onLetter("1", 'i', "2")
        assertContext("2", null, "ni")
        composition.onLetter("2", 'h', "3")
        assertContext("3", 'h', "ni")
        // committed
        assertContext("", null, "")
        composition.onLetter("", 'w', "4")
        assertContext("4", 'w', "")
    }

    @Test
    fun changedBySomethingElse() {
        composition.onLetter("", 'n', "1")
        assertContext("x", null, "")
        composition.onLetter("x", 'i', "2")
        assertContext("2", null, "")
        composition.onLetter("2", 'i', "3")
        assertContext("3", null, "")
        // a glide ends at a boundary
        composition.onGlide("3", result("wo"), "4")
        assertContext("4", null, "wo")
    }

    @Test
    fun glides() {
        composition.onGlide("", result("nihc"), "1")
        assertContext("1", null, "hc")
        assertEquals("nihc", composition.lastGlide?.keys)
        assertEquals("1", composition.lastGlide?.signature)
        composition.onGlide("1", result("uijpGY"), "2")
        assertContext("2", null, "jp")
        composition.onLetter("2", 'd', "3")
        assertNull(composition.lastGlide)
        composition.onGlide("3", result("ezz"), "4")
        assertContext("4", null, "zz")
    }

    @Test
    fun undo() {
        composition.onLetter("", 'n', "1")
        composition.onGlide("1", result("ihc"), "2")
        assertContext("2", null, "hc")
        composition.onUndo("1")
        assertContext("1", 'n', "")
        assertNull(composition.lastGlide)

        composition.onGlide("1", result("ihc"), "2")
        composition.onReplace(result("ihk"), "3")
        assertContext("3", null, "hk")
        assertEquals("ihk", composition.lastGlide?.keys)
        composition.onUndo("1")
        assertContext("1", 'n', "")
    }

    @Test
    fun nothingLeftToUndo() {
        composition.onGlide("", result("wo"), "")
        assertNull(composition.lastGlide)
        assertContext("", null, "")
    }

    @Test
    fun lastSyllable() {
        assertEquals("", GlideComposition.lastSyllable('\u0000', result("")))
        assertEquals("", GlideComposition.lastSyllable('\u0000', result("n")))
        assertEquals("ni", GlideComposition.lastSyllable('\u0000', result("niR")))
        assertEquals("ni", GlideComposition.lastSyllable('n', result("iRX")))
    }

    @Test
    fun auxAndNonLowercaseLetters() {
        composition.onLetter("", 'n', "1")
        composition.onLetter("1", 'i', "2")
        // uppercase aux after complete syllable keeps pendingInitial clear and preserves previousSyllable
        composition.onLetter("2", 'R', "3")
        assertContext("3", null, "ni")
        // slash separator marks boundary unknown and never becomes pendingInitial
        composition.onLetter("3", '/', "4")
        assertContext("4", null, "")
        composition.onLetter("4", 'r', "5")
        assertContext("5", null, "")
        // uppercase aux after a lone pending initial does not form a bogus syllable
        composition.onLetter("", 'n', "6")
        composition.onLetter("6", 'R', "7")
        assertContext("7", null, "")
    }
}
