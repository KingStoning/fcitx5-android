/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideModel
import org.junit.Assert
import org.junit.Test
import java.io.IOException
import java.util.Random

class GlideModelTest {
    private val data = TestLexicon()
        .word("ni", "你", 5f).word("nihc", "你好", 8f).word("uu", "书", 6f)
        .aux("ni", "rx", '你', 1f).aux("ni", "r", '你', 2f)
        .pair("ni", "uu", -1f).pair("ni", "ni", 1f).pair("nihc", "uu", 0.5f).otherPairs("nihc", 0.5f).end("uu", 1f, -1f)
        .toBytes()

    private fun assertRejected(bytes: ByteArray) {
        try {
            GlideModel.load(bytes.inputStream())
        } catch (_: IOException) {
            return
        }
        Assert.fail("a corrupt model was accepted")
    }

    @Test
    fun loadsModel() {
        val model = GlideModel.load(data.inputStream())
        Assert.assertEquals(3, model.wordCount)
        Assert.assertEquals(1 + 2 + 4, model.nodeCount)
    }

    /** Files without pairs of words had zeros in the place of their numbers */
    @Test
    fun loadsFirstVersion() {
        val old = TestLexicon().word("ni", "你", 5f).word("nihc", "你好", 8f).toBytes()
        old[4] = 1
        decodeAll(GlideModel.load(old.inputStream()))
        old[4] = 3
        assertRejected(old)
    }

    @Test
    fun rejectsTruncatedFiles() {
        for (size in data.indices) assertRejected(data.copyOf(size))
    }

    @Test
    fun rejectsBadHeader() {
        // magic number, version and all sizes: too big, negative, slightly wrong
        for (field in listOf(0, 1, 2, 3, 4, 5, 6, 8, 9, 10)) {
            for (value in intArrayOf(-1, Int.MAX_VALUE, Int.MIN_VALUE, 1 shl 21)) {
                val bytes = data.copyOf()
                for (i in 0 until 4) bytes[4 * field + i] = (value ushr (8 * i)).toByte()
                assertRejected(bytes)
            }
            val bytes = data.copyOf()
            bytes[4 * field]++
            assertRejected(bytes)
        }
        for (unit in floatArrayOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val bytes = data.copyOf()
            for (i in 0 until 4) bytes[28 + i] = (unit.toRawBits() ushr (8 * i)).toByte()
            assertRejected(bytes)
        }
    }

    /** Flipped bits either lead to an [IOException] or to a model that can be used safely */
    @Test
    fun survivesCorruptData() {
        val random = Random(3)
        repeat(3000) {
            val bytes = data.copyOf()
            repeat(1 + random.nextInt(3)) {
                val i = random.nextInt(bytes.size)
                bytes[i] = (bytes[i].toInt() xor (1 shl random.nextInt(8))).toByte()
            }
            val model = try {
                GlideModel.load(bytes.inputStream())
            } catch (_: IOException) {
                return@repeat
            }
            decodeAll(model)
        }
    }

    @Test
    fun isSyllableAndMinPairCost() {
        val model = GlideModel.load(data.inputStream())
        Assert.assertTrue(model.isSyllable('n' - 'a', 'i' - 'a'))
        Assert.assertTrue(model.isSyllable('u' - 'a', 'u' - 'a'))
        Assert.assertFalse(model.isSyllable('z' - 'a', 'z' - 'a'))

        val niCtx = model.context(model.find("ni"))
        val nihcCtx = model.context(model.find("nihc"))
        val uuCtx = model.context(model.find("uu"))
        Assert.assertEquals(-1f, model.minPairCost(niCtx), TestLexicon.COST_UNIT)
        Assert.assertEquals(0f, model.minPairCost(nihcCtx), 1e-6f)
        Assert.assertEquals(0f, model.minPairCost(uuCtx), 1e-6f)
    }

    @Test
    fun auxScoreCostDampensPrimaryAndPreservesSingleEntryMass() {
        val model = TestLexicon()
            .word("ni", "你", 4f)
            .word("ui", "是", 4f)
            .word("wo", "我", 4f)
            .aux("ni", "rx", '你', 0.48f)
            .aux("ni", "px", '尼', 1.60f)
            .aux("ni", "nn", '泥', 1.71f)
            .aux("ui", "ox", '是', 0.80f)
            .aux("ui", "oc", '时', 0.88f)
            .aux("ui", "oa", '事', 1.84f)
            .aux("wo", "ab", '握', 1.0f)
            .build()

        val niSyl = model.syllable('n' - 'a', 'i' - 'a')
        val niRange = model.auxStart[niSyl] until model.auxStart[niSyl + 1]
        val niByChar = niRange.associateBy { model.auxText(it) }
        val rx = niByChar.getValue('你')
        val px = niByChar.getValue('尼')
        val nn = niByChar.getValue('泥')

        // Raw auxCost remains unchanged
        Assert.assertEquals(0.48f, model.auxCost(rx), TestLexicon.COST_UNIT)
        Assert.assertEquals(1.60f, model.auxCost(px), TestLexicon.COST_UNIT)
        // Reweighted auxScoreCost dampens #1 homophone ('你') and narrows its gap over non-#1 targets
        Assert.assertTrue(model.auxScoreCost(rx) > model.auxCost(rx))
        Assert.assertTrue(model.auxScoreCost(px) < model.auxCost(px))
        Assert.assertTrue(model.auxScoreCost(rx) < model.auxScoreCost(px))
        Assert.assertTrue(model.auxScoreCost(px) < model.auxScoreCost(nn))
        Assert.assertTrue(
            (model.auxScoreCost(px) - model.auxScoreCost(rx)) < (model.auxCost(px) - model.auxCost(rx)) * 0.5f
        )
        val mass = niRange.sumOf { kotlin.math.exp(-model.auxScoreCost(it).toDouble()) }
        Assert.assertEquals(1.0, mass, 1e-3)

        // Close competitor: primary-char adjusted weight is floored at 0.85 * maxNonPrimaryWeight
        val uiSyl = model.syllable('u' - 'a', 'i' - 'a')
        val uiByChar = (model.auxStart[uiSyl] until model.auxStart[uiSyl + 1]).associateBy { model.auxText(it) }
        val shiPrimary = uiByChar.getValue('是')
        val shiAlt = uiByChar.getValue('时')
        Assert.assertEquals(
            (-kotlin.math.ln(0.85)).toFloat(),
            model.auxScoreCost(shiPrimary) - model.auxScoreCost(shiAlt),
            1e-4f
        )

        // Single synthetic aux entry with sumRaw < 0.9 preserves its mass (~1.0f cost)
        val woSyl = model.syllable('w' - 'a', 'o' - 'a')
        val woEntry = model.auxStart[woSyl]
        Assert.assertEquals(model.auxCost(woEntry), model.auxScoreCost(woEntry), 1e-4f)
    }

    @Test
    fun topHomophonesDeduplicatesAndCapsDeltaCosts() {
        val model = TestLexicon()
            .word("ni", "你", 4f)
            .word("ma", "妈", 4f)
            .word("uu", "书", 5f)
            .aux("ni", "rx", '你', 0.4f)
            .aux("ni", "r", '你', 1.2f)
            .aux("ni", "px", '尼', 1.0f)
            .aux("ni", "pz", '尼', 2.4f)
            .aux("ni", "na", '泥', 1.4f)
            .aux("ni", "nb", '拟', 1.8f)
            .aux("ni", "nc", '逆', 2.2f)
            .aux("ni", "nd", '腻', 2.3f)
            .aux("ni", "ne", '匿', 3.0f)
            .aux("ma", "ma", '妈', 0.4f)
            .aux("ma", "mb", '麻', 1.0f)
            .aux("ma", "mc", '马', 2.4f)
            .aux("ma", "md", '骂', 2.8f)
            .build()

        val niSyl = model.syllable('n' - 'a', 'i' - 'a')
        val chars = model.topHomophones(niSyl)
        val costs = model.topHomophoneCosts(niSyl)
        Assert.assertEquals(5, chars.size)
        Assert.assertEquals(5, costs.size)
        Assert.assertEquals(chars.size, chars.distinct().size)
        Assert.assertArrayEquals(charArrayOf('你', '尼', '泥', '拟', '逆'), chars)
        Assert.assertEquals(0f, costs[0], 0f)
        // '尼' uses its cheaper aux entry (1.0f - 0.4f) * 1.4f = 0.84f
        Assert.assertEquals((1.0f - 0.4f) * 1.4f, costs[1], 0.15f)
        Assert.assertTrue(costs.all { it <= 3.0f })

        // Secondary homophones with deltaCost > 3.0f ('骂': (2.8 - 0.4) * 1.4 = 3.36) are excluded
        val maSyl = model.syllable('m' - 'a', 'a' - 'a')
        val maChars = model.topHomophones(maSyl)
        val maCosts = model.topHomophoneCosts(maSyl)
        Assert.assertArrayEquals(charArrayOf('妈', '麻', '马'), maChars)
        Assert.assertEquals(3, maCosts.size)
        Assert.assertTrue(maCosts.all { it <= 3.0f })

        // Syllable without aux entries still returns its primary character at 0f
        val uuSyl = model.syllable('u' - 'a', 'u' - 'a')
        Assert.assertArrayEquals(charArrayOf('书'), model.topHomophones(uuSyl))
        Assert.assertArrayEquals(floatArrayOf(0f), model.topHomophoneCosts(uuSyl), 0f)
    }

    @Test
    fun contextOfTextFallsBackToAuxCharSyllableContext() {
        val model = TestLexicon()
            .word("le", "了", 4f)
            .word("yt", "月", 5f)
            .word("ma", "吗", 5f)
            .pair("le", "ma", -2f)
            .pair("yt", "ma", 1f)
            .aux("le", "ab", '乐', 1.0f)
            .aux("yt", "cd", '乐', 3.0f)
            .build()

        val leCtx = model.context(model.find("le"))
        Assert.assertEquals(leCtx, model.contextOfText("了"))
        Assert.assertEquals(leCtx, model.contextOfText("快了"))
        // '乐' is not a word text, falls back to syllable context with lowest auxCost ('le' < 'yt')
        Assert.assertEquals(leCtx, model.contextOfText("乐"))
        Assert.assertEquals(leCtx, model.contextOfText("快乐"))
        // Unknown character not in contextOfText or auxChar stays -1
        Assert.assertEquals(-1, model.contextOfText("吃"))
    }

    private fun decodeAll(model: GlideModel) {
        val decoder = GlideDecoder(model)
        for (keys in listOf("nihc", "nirx", "uu")) {
            decoder.decode(TestFinger.draw(keys), TestFinger.layout, GlideContext(GlideAux.Direct, previousText = "你好"))
        }
    }
}
