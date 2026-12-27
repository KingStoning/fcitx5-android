/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlideModel
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideProfile
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult
import org.junit.Assert
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** With the model of the app where nothing else is said */
class GlideDecoderTest {
    companion object {
        private val model by lazy {
            // gradle runs tests in the directory of the module
            File("src/main/res/raw/glide_flypy.bin").inputStream().buffered().use { GlideModel.load(it) }
        }
        private val DIRECT = GlideContext(GlideAux.Direct)
        private val SLASH = GlideContext(GlideAux.Slash)
    }

    private val decoder by lazy { GlideDecoder(model) }

    private fun decode(keys: String, context: GlideContext = GlideContext(), decoder: GlideDecoder = this.decoder) =
        decoder.decode(TestFinger.draw(keys), TestFinger.layout, context).also { assertContract(it) }

    private fun assertContract(results: List<GlideResult>, maxResults: Int = 4) {
        Assert.assertTrue(results.size <= maxResults)
        Assert.assertEquals("different keys", results.size, results.map { it.keys }.distinct().size)
        for (i in 1 until results.size) {
            Assert.assertTrue("sorted", results[i - 1].cost <= results[i].cost)
            Assert.assertTrue("sorted", results[i - 1].probability >= results[i].probability)
        }
        for (result in results) {
            Assert.assertTrue(result.keys.isNotEmpty() && result.text.isNotEmpty())
            Assert.assertTrue(result.keys.all { it in 'a'..'z' || it in 'A'..'Z' })
            Assert.assertTrue(result.cost.isFinite() && result.probability in 0f..1f)
        }
        Assert.assertTrue(results.sumOf { it.probability.toDouble() } <= 1.0001)
    }

    @Test
    fun findsWordsOfPreciseTraces() {
        val words = mapOf(
            "qu" to "去", "nihc" to "你好", "jbtm" to "今天", "vege" to "这个", "vidc" to "知道",
            "keyi" to "可以", "womf" to "我们", "yixx" to "一下", "vsgo" to "中国", "jquiuo" to "就是说"
        )
        for ((keys, text) in words) {
            val best = decode(keys)[0]
            Assert.assertEquals(keys, best.keys)
            Assert.assertEquals(text, best.text)
        }
    }

    @Test
    fun findsRepeatedLetters() {
        // within a syllable, and between two of them
        for (keys in listOf("uuru", "iibh", "llge", "kkdm")) {
            Assert.assertTrue(keys, decode(keys).any { it.keys == keys })
        }
    }

    @Test
    fun distinguishesNeighbouringKeys() {
        Assert.assertEquals("er", decode("er")[0].keys)
        for (keys in listOf("io", "op", "tr")) {
            Assert.assertTrue(keys, decode(keys).isNotEmpty())
        }
    }

    @Test
    fun composesWordsThatAreNotInTheModel() {
        for (keys in listOf("womfqu", "nihcjbtm", "womfvidcvege", "vegekeyijbtmqu")) {
            Assert.assertEquals(keys, decode(keys)[0].keys)
        }
    }

    /** `t` is on the way from `w` to `o`, only a stop tells that it was meant */
    @Test
    fun usesStopsOnStraightLines() {
        val lexicon = TestLexicon().word("wo", "我", 6f).word("wtyo", "外", 6f).build()
        val decoder = GlideDecoder(lexicon)
        Assert.assertEquals("wtyo", decode("wtyo", decoder = decoder)[0].keys)
        Assert.assertEquals("wo", decode("wo", decoder = decoder)[0].keys)
    }

    @Test
    fun longStopMeansRepeatedLetter() {
        val lexicon = TestLexicon().word("buui", "a", 6f).word("bui", "b", 6f).build()
        val decoder = GlideDecoder(lexicon)
        fun repeated(drawn: String) = decode(drawn, decoder = decoder).first { it.keys == "buui" }.probability
        Assert.assertTrue(repeated("buui") > repeated("bui") + 0.1f)
    }

    private val detours = mapOf(
        "circle" to TestFinger.circle(0.25f), "large circle" to TestFinger.circle(0.35f),
        "there and back" to TestFinger.outAndBack(0.3f, 0.6f)
    )

    /** Like [longStopMeansRepeatedLetter], and nobody has to stop for that */
    @Test
    fun detourMeansRepeatedLetter() {
        val lexicon = TestLexicon().word("buui", "a", 6f).word("bui", "b", 6f)
            .word("uuib", "c", 6f).word("uib", "d", 6f)
            .word("ibuu", "e", 6f).word("ibu", "f", 6f).build()
        val decoder = GlideDecoder(lexicon)
        // in the middle, at the start and at the end
        for ((keys, repeated) in listOf("bui" to "buui", "uib" to "uuib", "ibu" to "ibuu")) {
            Assert.assertEquals(keys, decode(keys, decoder = decoder)[0].keys)
            for ((name, detour) in detours) {
                val path = TestFinger.draw(keys, detourAt = keys.indexOf('u'), detour = detour)
                val best = decoder.decode(path, TestFinger.layout)[0]
                Assert.assertEquals("$keys $name", repeated, best.keys)
                Assert.assertTrue("$keys $name", best.probability > 0.6f)
            }
        }
    }

    @Test
    fun detourOnOneKeyMeansRepeatedLetter() {
        for (letter in listOf("u", "i", "f", "x")) for ((name, detour) in detours) {
            val path = TestFinger.draw(letter, detourAt = 0, detour = detour)
            Assert.assertEquals("$letter $name", letter + letter, decoder.decode(path, TestFinger.layout)[0].keys)
        }
    }

    /** With the model of the app, although `ni` alone is much more likely than `niii` */
    @Test
    fun circlesFindTripleLetters() {
        val path = TestFinger.draw("ni", detourAt = 1, detour = TestFinger.circle(0.25f) + TestFinger.circle(0.25f))
        val results = decoder.decode(path, TestFinger.layout, DIRECT)
        Assert.assertTrue(results.take(2).any { it.keys == "niii" })
    }

    /** Three hits of a key, then two of another one, in a trace of several words */
    @Test
    fun severalRepetitionsInOneTrace() {
        val lexicon = TestLexicon().word("ni", "你", 5f).word("ii", "吃", 6f).word("fftn", "粉条", 9f)
            .word("le", "了", 5f).word("ma", "吗", 6f).build()
        val circles = TestFinger.circle(0.25f) + TestFinger.circle(0.25f)
        val path = TestFinger.draw("niftnlema", detourAt = 1, detour = circles)
        val keys = GlideDecoder(lexicon).decode(path, TestFinger.layout, GlideContext()).map { it.keys }
        Assert.assertTrue("$keys", "niiifftnlema" in keys)
    }

    /** Going to the next key and back is no reason to forget that key */
    @Test
    fun findsNeighboursOnTheWayBack() {
        for (keys in listOf("uibu", "jiui", "uiuv")) {
            Assert.assertTrue(keys, decode(keys).any { it.keys == keys })
        }
    }

    /** The same deviation from the keys says less if the finger was fast */
    @Test
    fun fastTracesAreLessAccurate() {
        val decoder = GlideDecoder(TestLexicon().word("er", "二", 6f).word("et", "鹅", 6f).build())
        val layout = TestFinger.layout
        val x = layout.centerX['e' - 'a']
        fun certainty(interval: Int) = decoder.decode(TestFinger.path((0..20).map {
            Triple(x + 1.2f * layout.keyWidth * it / 20, layout.centerY['e' - 'a'], interval * it)
        }), layout, GlideContext())[0].also { Assert.assertEquals("er", it.keys) }.probability
        Assert.assertTrue(certainty(4) < certainty(16) - 0.01f)
    }

    @Test
    fun auxiliaryLettersAreUppercase() {
        val lexicon = TestLexicon().word("ni", "你", 5f).word("hc", "好", 5f).word("nihc", "你好", 8f)
            .aux("ni", "px", '尼', 1f).aux("hc", "nz", '好', 1f).build()
        val decoder = GlideDecoder(lexicon)
        for (context in listOf(DIRECT, SLASH)) {
            Assert.assertEquals("ni", decode("ni", context, decoder)[0].keys)
            Assert.assertEquals("niP", decode("nip", context, decoder)[0].keys)
            val best = decode("nipx", context, decoder)[0]
            Assert.assertEquals("niPX", best.keys)
            Assert.assertEquals("尼", best.text)
            Assert.assertEquals("nihcNZ", decode("nihcnz", context, decoder)[0].keys)
            Assert.assertEquals("niPXhc", decode("nipxhc", context, decoder)[0].keys)
        }
        Assert.assertTrue(decode("nipx", decoder = decoder).none { result -> result.keys.any { it.isUpperCase() } })
    }

    /** The finger rests on [key] for some time, there are no events then */
    private fun GlidePath.restOn(key: Char, ms: Int): GlidePath {
        val i = x.indices.minByOrNull {
            hypot(x[it] - TestFinger.layout.centerX[key - 'a'], y[it] - TestFinger.layout.centerY[key - 'a'])
        }!!
        return GlidePath(x, y, IntArray(t.size) { if (it > i) t[it] + ms else t[it] })
    }

    @Test
    fun restShowsThatAuxiliaryLettersFollow() {
        val lexicon = TestLexicon().word("ni", "你", 5f).word("nipx", "拟票", 8.5f).aux("ni", "px", '尼', 1f).build()
        val decoder = GlideDecoder(lexicon)
        val path = TestFinger.draw("nipx")
        fun best(path: GlidePath) = decoder.decode(path, TestFinger.layout, DIRECT)[0].keys
        Assert.assertEquals("nipx", best(path))
        Assert.assertEquals("nipx", best(path.restOn('i', 100)))
        Assert.assertEquals("niPX", best(path.restOn('i', 450)))
        Assert.assertEquals("nipx", best(path.restOn('p', 450)))
        Assert.assertEquals("nipx", best(path.restOn('n', 450)))
    }

    @Test
    fun learnsWhetherAuxiliaryLettersAreUsed() {
        val lexicon = TestLexicon().word("ni", "你", 5f).word("nipx", "拟票", 8.5f).aux("ni", "px", '尼', 1f).build()
        val profile = GlideProfile()
        val decoder = GlideDecoder(lexicon, profile = profile)
        val path = TestFinger.draw("nipx")
        fun results() = decoder.decode(path, TestFinger.layout, DIRECT)
        fun probability() = results().first { it.keys == "niPX" }.probability
        val before = probability()
        repeat(30) { profile.observe(TestFinger.draw("ni"), TestFinger.layout, "ni", false, 1f) }
        Assert.assertTrue(probability() < before)
        repeat(20) { profile.observe(path, TestFinger.layout, "niPX", true, 0.1f) }
        Assert.assertEquals("niPX", results()[0].keys)
    }

    @Test
    fun noAuxiliaryLettersWhenOff() {
        val random = Random(5)
        for (keys in listOf("nirx", "hcnz", "uigy", "vege", "womfga")) {
            repeat(5) {
                val path = TestFinger.draw(keys, 0.3f, random)
                val results = decoder.decode(path, TestFinger.layout, GlideContext(), 20)
                assertContract(results, 20)
                Assert.assertTrue(results.none { result -> result.keys.any { it.isUpperCase() } })
            }
        }
    }

    @Test
    fun completesPendingSyllable() {
        // `n` was typed, the trace has the rest of 你好
        val best = decode("ihc", GlideContext(pendingInitial = 'n'))[0]
        Assert.assertEquals("ihc", best.keys)
        Assert.assertEquals("你好", best.text)
        // a trace can also start a new syllable
        Assert.assertEquals("vege", decode("vege", GlideContext(pendingInitial = 'n'))[0].keys)
        // only one letter is missing
        val single = decode("i", GlideContext(pendingInitial = 'n'))
        Assert.assertTrue(single.joinToString { "${it.keys} ${it.cost}" }, single.any { it.keys == "i" })
    }

    @Test
    fun previousSyllableDecidesBetweenSimilarWords() {
        val lexicon = TestLexicon().word("wo", "我", 6f).word("er", "二", 6f).word("et", "鹅", 6f)
            .bigram("wo", "er", -3f).bigram("wo", "et", 3f).build()
        val decoder = GlideDecoder(lexicon)
        // the end is just as far from r as from t
        val layout = TestFinger.layout
        val between = TestFinger.path(
            (0..20).map { i ->
                val from = layout.centerX['e' - 'a']
                val to = (layout.centerX['r' - 'a'] + layout.centerX['t' - 'a']) / 2
                Triple(from + (to - from) * i / 20f, layout.centerY['e' - 'a'], 8 * i)
            }
        )
        Assert.assertEquals("er", decoder.decode(between, layout, GlideContext(previousSyllable = "wo"))[0].keys)
    }

    /** -ln P of the letters that were drawn, for comparisons between lexicons and contexts */
    private fun cost(lexicon: TestLexicon, keys: String, context: GlideContext = GlideContext()) =
        decode(keys, context, GlideDecoder(lexicon.build())).first { it.keys == keys }.cost

    /** 你吃 as 你 and 吃 */
    @Test
    fun knowsWhichWordsFollowEachOther() {
        fun lexicon() = TestLexicon().word("ni", "你", 5f).word("ii", "吃", 7f).word("ui", "是", 5f)
        val unknown = cost(lexicon(), "niii")
        Assert.assertTrue(cost(lexicon().pair("ni", "ii", -2f), "niii") < unknown - 1f)
        // a pair replaces the cost of all others
        Assert.assertEquals(unknown, cost(lexicon().pair("ni", "ii", 0f).otherPairs("ni", 2f), "niii"), 0.01f)
        Assert.assertTrue(cost(lexicon().pair("ni", "ui", 0f).otherPairs("ni", 2f), "niii") > unknown + 1f)
    }

    @Test
    fun lastPartOfAWordTellsWhatFollows() {
        fun lexicon() = TestLexicon().word("nihcii", "你好吃", 7f).word("hcii", "好吃", 7f).word("ii", "吃", 7f)
            .word("fg", "风", 7f)
        val unknown = cost(lexicon(), "nihciifg")
        val syllable = lexicon().pair("ii", "fg", -2f)
        Assert.assertTrue(cost(syllable, "nihciifg") < unknown - 1f)
        // more is known about the last two syllables, and even more about the whole word
        val syllables = syllable.pair("hcii", "fg", 2f)
        Assert.assertTrue(cost(syllables, "nihciifg") > unknown + 1f)
        Assert.assertEquals(unknown, cost(syllables.pair("nihcii", "fg", 0f), "nihciifg"), 0.01f)
    }

    /** 你跟 is seldom all that somebody says */
    @Test
    fun knowsWhichWordsComeLast() {
        fun lexicon() = TestLexicon().word("ni", "你", 5f).word("gf", "跟", 6f).word("wo", "我", 5f)
        fun change(keys: String) = cost(lexicon().end("gf", 3f, -1f), keys) - cost(lexicon(), keys)
        Assert.assertTrue(change("nigf") > 0.5f)
        Assert.assertTrue(change("nigfwo") < -0.1f)
        // nothing is known about single words, people glide any word on its own
        Assert.assertEquals(0f, change("gf"), 0.001f)
    }

    @Test
    fun wordsBeforeTheTraceTellWhatFollows() {
        val lexicon = TestLexicon().word("ma", "吗", 6f).word("le", "了", 4f).word("hcle", "好了", 7f)
            .pair("le", "ma", -2f).pair("hcle", "ma", 2f)
        fun after(text: String, syllable: String = "") =
            cost(lexicon, "ma", GlideContext(previousText = text, previousSyllable = syllable))
        val unknown = after("")
        Assert.assertTrue(after("吃了") < unknown - 1f)
        Assert.assertTrue(after("好了") > unknown + 1f)
        Assert.assertEquals(unknown, after("吃"), 0.001f)
        // the letters help when the text is not in the lexicon
        Assert.assertEquals(after("吃了"), after("乐", "le"), 0.001f)
    }

    @Test
    fun ignoresInvalidContext() {
        for (previous in listOf("w", "wom", "W1", "我们", "zz")) {
            Assert.assertEquals("nihc", decode("nihc", GlideContext(previousSyllable = previous))[0].keys)
        }
        Assert.assertEquals("nihc", decode("nihc", GlideContext(pendingInitial = '1'))[0].keys)
    }

    @Test
    fun sameResultsForTheSameTrace() {
        val random = Random(6)
        val paths = listOf("nihcma", "womf", "uuru", "jbtmvege").map { TestFinger.draw(it, 0.25f, random) }
        fun run(decoder: GlideDecoder) = paths.map { path ->
            decoder.decode(path, TestFinger.layout, DIRECT).map { Triple(it.keys, it.cost, it.probability) }
        }
        val first = run(decoder)
        // buffers are reused, nothing of the previous traces may be left
        Assert.assertEquals(first, run(decoder))
        Assert.assertEquals(first, run(GlideDecoder(model)))
        Assert.assertEquals(first.reversed(), paths.reversed().map { path ->
            decoder.decode(path, TestFinger.layout, DIRECT).map { Triple(it.keys, it.cost, it.probability) }
        })
    }

    @Test
    fun numberOfResults() {
        val path = TestFinger.draw("nihc", 0.3f)
        Assert.assertEquals(0, decoder.decode(path, TestFinger.layout, DIRECT, 0).size)
        Assert.assertEquals(1, decoder.decode(path, TestFinger.layout, DIRECT, 1).size)
        assertContract(decoder.decode(path, TestFinger.layout, DIRECT, 1000), 1000)
    }

    @Test
    fun survivesStrangeInput() {
        fun decode(x: FloatArray, y: FloatArray, t: IntArray, size: Int = x.size) =
            assertContract(decoder.decode(GlidePath(x, y, t, size), TestFinger.layout, DIRECT))

        val random = Random(7)
        decode(FloatArray(0), FloatArray(0), IntArray(0))
        decode(FloatArray(5), FloatArray(5), IntArray(5), 0)
        decode(floatArrayOf(300f), floatArrayOf(100f), intArrayOf(0))
        // far away, all at the same place, equal and jumping timestamps
        decode(FloatArray(50) { 1e30f * (it - 25) }, FloatArray(50) { -1e30f }, IntArray(50) { it })
        decode(floatArrayOf(Float.MAX_VALUE, -Float.MAX_VALUE), floatArrayOf(0f, 0f), intArrayOf(0, 1))
        decode(FloatArray(500) { 300f }, FloatArray(500) { 100f }, IntArray(500) { it * 8 })
        decode(FloatArray(500) { 300f + it % 2 }, FloatArray(500) { 100f }, IntArray(500) { it * 8 })
        // round and round
        decode(FloatArray(5000) { 300f + 30 * cos(it / 5f) }, FloatArray(5000) { 100f + 30 * sin(it / 5f) }, IntArray(5000) { it * 8 })
        val x = FloatArray(200) { random.nextFloat() * 1080 }
        val y = FloatArray(200) { random.nextFloat() * 486 }
        decode(x, y, IntArray(200))
        decode(x, y, IntArray(200) { if (it < 100) 0 else Int.MAX_VALUE })
        decode(x, y, IntArray(200) { if (it < 100) Int.MIN_VALUE else Int.MAX_VALUE })
        decode(floatArrayOf(Float.NaN, 100f, 500f), floatArrayOf(0f, Float.NaN, 100f), intArrayOf(0, 8, 16))
        // unusable layouts
        val center = TestFinger.layout.centerX
        for (width in floatArrayOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.MIN_VALUE)) {
            decoder.decode(TestFinger.draw("nihc"), GlideLayout(center, center, width, width))
        }
        decoder.decode(TestFinger.draw("nihc"), GlideLayout(FloatArray(3), FloatArray(3), 1f, 1f))
    }

    @Test
    fun longScribbleIsFast() {
        val random = Random(8)
        val count = 20000
        val path = GlidePath(
            FloatArray(count) { random.nextFloat() * 1080 },
            FloatArray(count) { random.nextFloat() * 486 },
            IntArray(count) { it * 4 }
        )
        repeat(3) { decoder.decode(path, TestFinger.layout, DIRECT) }
        val start = System.nanoTime()
        decoder.decode(path, TestFinger.layout, DIRECT)
        // generous, because the machine may be busy
        Assert.assertTrue((System.nanoTime() - start) / 1_000_000 < 1000)
    }

    @Test
    fun thumbCanBeSwitchedBetweenTraces() {
        val decoder = GlideDecoder(TestLexicon().word("er", "二", 6f).word("et", "鹅", 6f).build())
        val path = TestFinger.draw("er", 0.3f, Random(4))
        fun costs() = decoder.decode(path, TestFinger.layout).map { it.cost }
        val finger = costs()
        decoder.thumb = TestFinger.rightThumb
        val thumb = costs()
        Assert.assertNotEquals(finger, thumb)
        decoder.thumb = null
        Assert.assertEquals(finger, costs())
    }

    @Test
    fun findsMostWordsOfNoisyTraces() = findMostWordsOfNoisyTraces()

    @Test
    fun findsMostWordsOfNoisyTracesOfAThumb() {
        decoder.thumb = TestFinger.rightThumb
        findMostWordsOfNoisyTraces()
    }

    /** Not a measurement of the quality, only to notice when something is broken */
    private fun findMostWordsOfNoisyTraces() {
        val random = Random(9)
        val words = listOf(
            "nihc", "jbtm", "vege", "vidc", "keyi", "womf", "ufme", "yixx", "gsju", "uuru", "xpxp", "vsgo",
            "jquiuo", "qu", "er", "wo", "ni", "de"
        )
        var first = 0
        var listed = 0
        val rounds = 15
        repeat(rounds) {
            for (keys in words) {
                val results = decoder.decode(TestFinger.draw(keys, 0.2f, random), TestFinger.layout, DIRECT)
                assertContract(results)
                if (results.firstOrNull()?.keys == keys) first++
                if (results.any { it.keys == keys }) listed++
            }
        }
        val count = rounds * words.size
        Assert.assertTrue("$first of $count", first >= count * 0.85)
        Assert.assertTrue("$listed of $count", listed >= count * 0.93)
    }

    @Test
    fun nonSyllableAuxGetsDiscount() {
        val withSyllable = TestLexicon().word("ni", "你", 5f).word("px", "票", 8f).aux("ni", "px", '尼', 1f).build()
        val withoutSyllable = TestLexicon().word("ni", "你", 5f).aux("ni", "px", '尼', 1f).build()
        val path = TestFinger.draw("nipx")
        val withCost = GlideDecoder(withSyllable).decode(path, TestFinger.layout, DIRECT).first { it.keys == "niPX" }.cost
        val withoutCost = GlideDecoder(withoutSyllable).decode(path, TestFinger.layout, DIRECT).first { it.keys == "niPX" }.cost
        Assert.assertTrue("without=$withoutCost with=$withCost", withoutCost < withCost - 0.35f)
        // Echoing the last syllable letter as the first aux letter (e.g. hcCK) must not get the non-syllable discount
        val echoedWith = TestLexicon().word("hc", "好", 5f).word("ck", "草", 8f).aux("hc", "ck", '蒿', 1f).build()
        val echoedWithout = TestLexicon().word("hc", "好", 5f).aux("hc", "ck", '蒿', 1f).build()
        val echoedPath = TestFinger.draw("hcck")
        val echoedWithCost = GlideDecoder(echoedWith).decode(echoedPath, TestFinger.layout, DIRECT).first { it.keys == "hcCK" }.cost
        val echoedWithoutCost = GlideDecoder(echoedWithout).decode(echoedPath, TestFinger.layout, DIRECT).first { it.keys == "hcCK" }.cost
        Assert.assertEquals(echoedWithCost, echoedWithoutCost, 0.01f)
    }

    @Test
    fun restOnRepeatedStartKeyRewardsAux() {
        val lexicon = TestLexicon().word("uu", "书", 5f).word("uumy", "树木", 8.5f).aux("uu", "my", '树', 1f).build()
        val decoder = GlideDecoder(lexicon)
        val base = TestFinger.draw("uumy")
        val rested = base.restOn('u', 450)
        fun margin(path: GlidePath): Float {
            val results = decoder.decode(path, TestFinger.layout, DIRECT)
            return results.first { it.keys == "uuMY" }.cost - results.first { it.keys == "uumy" }.cost
        }
        Assert.assertEquals("uuMY", decoder.decode(rested, TestFinger.layout, DIRECT)[0].keys)
        Assert.assertTrue("rested margin should drop", margin(rested) < margin(base) - 1f)
    }

    @Test
    fun tallOneHandedKeysKeepVerticalTolerance() {
        val keyWidth = 72f
        val keyHeight = 162f
        val cx = FloatArray(26)
        val cy = FloatArray(26)
        listOf("qwertyuiop" to 0f, "asdfghjkl" to 0.5f, "zxcvbnm" to 1.5f).forEachIndexed { row, (keys, indent) ->
            keys.forEachIndexed { col, c ->
                cx[c - 'a'] = (col + indent + 0.5f) * keyWidth
                cy[c - 'a'] = (row + 0.5f) * keyHeight
            }
        }
        val narrowLayout = GlideLayout(cx, cy, keyWidth, keyHeight)
        val basePath = TestFinger.draw("nihc")
        val scaledX = FloatArray(basePath.size) { basePath.x[it] * (keyWidth / TestFinger.layout.keyWidth) }
        val shiftedY = FloatArray(basePath.size) { basePath.y[it] + 0.35f * keyHeight }
        val path = GlidePath(scaledX, shiftedY, basePath.t)
        val results = decoder.decode(path, narrowLayout, DIRECT)
        assertContract(results)
        Assert.assertEquals("nihc", results[0].keys)
    }
}
