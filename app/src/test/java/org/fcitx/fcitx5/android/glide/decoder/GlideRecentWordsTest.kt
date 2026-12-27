/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideRecentWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class GlideRecentWordsTest {
    private val layout = TestFinger.layout
    private val lexicon = TestLexicon()
        .word("er", "二", 4f).word("rt", "如", 9f).word("wo", "我", 3f).word("nihc", "你好", 6f)
        .aux("er", "gh", '二', 0f).build()
    private val recent = GlideRecentWords()
    private val decoder = GlideDecoder(lexicon).also { it.recentWords = recent }

    /** a trace between er and rt, a bit closer to rt */
    private val between: GlidePath = TestFinger.draw("er", 0f, Random(2)).also { path ->
        for (i in path.x.indices) path.x[i] += 0.6f * layout.keyWidth
    }

    private fun best(path: GlidePath = between, context: GlideContext = GlideContext()) =
        decoder.decode(path, layout, context)[0].keys

    @Test
    fun prefersWordsThatWereUsedLately() {
        assertEquals("er", best())
        repeat(3) { recent.observe("rt", true, 0.2f) }
        assertEquals("rt", best())
        recent.clear()
        assertEquals(0, recent.size)
        assertEquals("er", best())
    }

    @Test
    fun doubtfulWordsCountLess() {
        repeat(3) { recent.observe("rt", false, 0.0001f) }
        assertEquals("er", best())
    }

    @Test
    fun clearTracesWin() {
        repeat(300) { recent.observe("rt", true, 1f) }
        assertEquals("er", best(TestFinger.draw("er")))
        assertEquals("nihc", best(TestFinger.draw("nihc")))
    }

    @Test
    fun remembersPhrasesAndAuxiliaryLetters() {
        fun probability(keys: String, context: GlideContext) =
            decoder.decode(TestFinger.draw(keys.lowercase()), layout, context).first { it.keys == keys }.probability
        for (keys in listOf("wonihc", "erGH")) {
            val context = GlideContext(GlideAux.Direct)
            val before = probability(keys, context)
            recent.observe(keys, true, 1f)
            assertTrue(probability(keys, context) >= before)
            recent.clear()
        }
    }

    @Test
    fun forgetsOldWords() {
        recent.observe("rt", true, 1f)
        val letters = 'a'..'z'
        for (a in letters) for (b in letters) for (c in "abc") recent.observe("$a$b$c", true, 1f)
        assertTrue(recent.size <= 1000)
        assertEquals("er", best())
    }

    @Test
    fun ignoresNonsense() {
        recent.observe("", true, 1f)
        recent.observe("rt", false, Float.NaN)
        recent.observe("rt", false, -1f)
        assertEquals(0, recent.size)
        recent.observe("rt", true, 1f)
        assertTrue(decoder.decode(between, layout, GlideContext(pendingInitial = 'n')).isNotEmpty())
    }

    @Test
    fun costWithAuxPrefersExactAndBlendsBaseWord() {
        repeat(5) { recent.observe("er", true, 1f) }
        repeat(5) { recent.observe("rtAB", true, 1f) }

        val unseen = recent.cost("", 5f)
        // Neither exact nor base observed -> matches baseline normalization offset
        assertEquals(unseen, recent.costWithAux("woCD", "wo", 5f), 1e-6f)
        assertEquals(unseen, recent.costWithAux("woCD", "", 5f), 1e-6f)

        // Base word observed -> mild boost compared to unseen, weaker than exact observation
        val blended = recent.costWithAux("erGH", "er", 5f)
        val exactBase = recent.cost("er", 5f)
        assertTrue(blended < unseen)
        assertTrue(blended > exactBase)

        // Exact aux observed -> uses exact weight directly
        val exactAux = recent.cost("rtAB", 5f)
        assertEquals(exactAux, recent.costWithAux("rtAB", "rt", 5f), 1e-6f)
        assertTrue(exactAux < blended)
    }
}
