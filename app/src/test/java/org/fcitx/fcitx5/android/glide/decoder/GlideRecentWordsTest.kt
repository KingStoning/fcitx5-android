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
    fun unnoticedMistakesDoNotTakeOver() {
        // 舌头 instead of 设有: nobody noticed the first one, and the trace never had a chance again
        repeat(3) { recent.observe("rt", false, 1f) }
        assertTrue(9f - recent.cost("rt", 9f) < 1.2f)
        recent.clear()
        // but what was picked is certain
        recent.observe("rt", true, 1f)
        assertTrue(9f - recent.cost("rt", 9f) > 2.5f)
    }

    @Test
    fun undoneResultsGiveWayUntilSomethingIsAccepted() {
        fun cost() = decoder.decode(between, layout, GlideContext()).first { it.keys == "er" }.cost
        val before = cost()
        recent.reject("er")
        assertTrue(cost() > before + 0.5f)
        // a clear trace still wins
        assertEquals("er", best(TestFinger.draw("er")))
        recent.observe("nihc", false, 1f)
        assertEquals(before, cost(), 0.1f)
    }

    @Test
    fun undoingTakesBackWhatWasLearned() {
        repeat(3) { recent.observe("rt", true, 1f) }
        val learned = recent.cost("rt", 9f)
        recent.reject("rt")
        assertTrue(recent.cost("rt", 9f) > learned)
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

    @Test
    fun highCostAuxHomophonesReceiveStrongRecencyBoost() {
        val auxLexicon = TestLexicon()
            .word("de", "的", 3.5f)
            .word("deke", "得可", 8.5f)
            .aux("de", "aa", '的', 0.1f)
            .aux("de", "ke", '德', 5.5f)
            .word("xt", "学", 5.5f)
            .word("xi", "习", 5.5f)
            .word("xtxi", "学习", 5.5f)
            .aux("xt", "xx", '学', 0.5f)
            .build()
        val rec = GlideRecentWords()
        val dec = GlideDecoder(auxLexicon).also { it.recentWords = rec }
        val ctx = GlideContext(GlideAux.Direct)

        // 1-letter high-cost aux homophone (deK vs base de cost 3.5f)
        val dekPath = TestFinger.draw("dek")
        val beforeDeKCost = dec.decode(dekPath, layout, ctx, 8).first { it.keys == "deK" }.cost
        rec.observe("deK", true, 1f)
        val afterDeKCost = dec.decode(dekPath, layout, ctx, 8).first { it.keys == "deK" }.cost
        assertTrue("before=$beforeDeKCost after=$afterDeKCost", beforeDeKCost - afterDeKCost > 1.2f)

        // 2-letter high-cost aux homophone (deKE vs competing 2-syllable deke)
        rec.clear()
        val dekePath = TestFinger.draw("deke")
        val before2 = dec.decode(dekePath, layout, ctx, 8)
        val before2Margin = before2.first { it.keys == "deKE" }.cost - before2.first { it.keys == "deke" }.cost
        rec.observe("deKE", true, 1f)
        val after2 = dec.decode(dekePath, layout, ctx, 8)
        val after2Margin = after2.first { it.keys == "deKE" }.cost - after2.first { it.keys == "deke" }.cost
        assertTrue("before=$before2Margin after=$after2Margin", before2Margin - after2Margin > 1.5f)

        // Multi-syllable inline-aux homophone (xtXxi vs pure xtxi)
        rec.clear()
        val xtxxiPath = TestFinger.draw("xtxxi")
        val beforeInline = dec.decode(xtxxiPath, layout, ctx, 8)
        val beforeInlineMargin =
            beforeInline.first { it.keys == "xtXxi" }.cost - beforeInline.first { it.keys == "xtxi" }.cost
        rec.observe("xtXxi", true, 1f)
        val afterInline = dec.decode(xtxxiPath, layout, ctx, 8)
        val afterInlineMargin =
            afterInline.first { it.keys == "xtXxi" }.cost - afterInline.first { it.keys == "xtxi" }.cost
        assertTrue("before=$beforeInlineMargin after=$afterInlineMargin", beforeInlineMargin - afterInlineMargin > 1.2f)

        // Exact recent observation of a low-cost aux word never incurs a positive penalty even with large history
        rec.clear()
        repeat(250) { rec.observe("w$it", true, 1f) }
        rec.observe("deA", false, 0.25f)
        assertTrue(rec.costWithAux("deA", "de", 3.5f) <= 3.5f)
    }
}
