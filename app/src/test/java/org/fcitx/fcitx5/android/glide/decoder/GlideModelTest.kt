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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

class GlideModelTest {
    private val data = TestLexicon()
        .word("ni", "你", 5f).word("nihc", "你好", 8f).word("uu", "书", 6f)
        .aux("ni", "rx", '你', 1f).aux("ni", "r", '你', 2f)
        .pair("ni", "uu", -1f).pair("ni", "ni", 1f).pair("nihc", "uu", 0.5f).otherPairs("nihc", 0.5f).end("uu", 1f, -1f)
        .toBytes()

    private fun appendV3Homophones(
        base: ByteArray,
        entries: List<Triple<Int, Float, String>>,
        costUnit: Float = TestLexicon.COST_UNIT
    ): ByteArray {
        val sorted = entries.sortedWith(
            compareBy<Triple<Int, Float, String>> { it.first }
                .thenBy { (it.second / costUnit).roundToInt().coerceIn(0, 254) }
                .thenBy { it.third }
        )
        val totalChars = sorted.sumOf { it.third.length }
        val out = ByteBuffer.allocate(base.size + 6 * sorted.size + 2 * totalChars).order(ByteOrder.LITTLE_ENDIAN)
        out.put(base)
        out.putInt(4, 3)
        out.putInt(44, sorted.size)
        out.putInt(48, totalChars)
        out.position(base.size)
        sorted.forEach { out.putInt(it.first) }
        sorted.forEach { out.put((it.second / costUnit).roundToInt().coerceIn(0, 254).toByte()) }
        sorted.forEach { out.put(it.third.length.toByte()) }
        sorted.forEach { entry -> entry.third.forEach { out.putChar(it) } }
        return out.array()
    }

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
        Assert.assertFalse(model.hasWordHomophones)
        Assert.assertEquals(0, model.wordHomophoneCount)
    }

    /** Files without pairs or word homophones had zeros in the place of their numbers */
    @Test
    fun loadsVersionsOneThroughThreeAndRejectsNewer() {
        val old = TestLexicon().word("ni", "你", 5f).word("nihc", "你好", 8f).toBytes()
        for (v in 1..3) {
            old[4] = v.toByte()
            decodeAll(GlideModel.load(old.inputStream()))
        }
        old[4] = 4
        assertRejected(old)
    }

    @Test
    fun rejectsTruncatedFiles() {
        for (size in data.indices) assertRejected(data.copyOf(size))
        val baseModel = GlideModel.load(data.inputStream())
        val v3 = appendV3Homophones(data, listOf(Triple(baseModel.find("nihc"), 1.2f, "拟好")))
        for (size in data.size until v3.size) assertRejected(v3.copyOf(size))
    }

    @Test
    fun rejectsBadHeader() {
        // magic number, version and all sizes (including v3 homophone counts): too big, negative, slightly wrong
        for (field in listOf(0, 1, 2, 3, 4, 5, 6, 8, 9, 10, 11, 12)) {
            for (value in intArrayOf(-1, Int.MAX_VALUE, Int.MIN_VALUE, 1 shl 21)) {
                val bytes = data.copyOf()
                for (i in 0 until 4) bytes[4 * field + i] = (value ushr (8 * i)).toByte()
                assertRejected(bytes)
            }
            val bytes = data.copyOf()
            if (field == 1) bytes[4 * field] = 4 else bytes[4 * field]++
            assertRejected(bytes)
        }
        for (unit in floatArrayOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val bytes = data.copyOf()
            for (i in 0 until 4) bytes[28 + i] = (unit.toRawBits() ushr (8 * i)).toByte()
            assertRejected(bytes)
        }
    }

    @Test
    fun rejectsCorruptV3HomophoneSection() {
        val baseModel = GlideModel.load(data.inputStream())
        val niNode = baseModel.find("ni")
        val nihcNode = baseModel.find("nihc")
        val nonWordNode = baseModel.child(0, 'n' - 'a')
        val valid = appendV3Homophones(data, listOf(Triple(niNode, 0.8f, "尼"), Triple(nihcNode, 1.2f, "拟好")))
        Assert.assertEquals(2, GlideModel.load(valid.inputStream()).wordHomophoneCount)

        // Non-word homNode is rejected
        assertRejected(appendV3Homophones(data, listOf(Triple(nonWordNode, 1.0f, "拟好"))))

        // Unsorted homNode (descending) is rejected
        val unsorted = valid.copyOf()
        val buf = ByteBuffer.wrap(unsorted).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(data.size, nihcNode)
        buf.putInt(data.size + 4, niNode)
        assertRejected(unsorted)

        // Empty homLen (0) is rejected
        val emptyLen = valid.copyOf()
        emptyLen[data.size + 8 + 2] = 0
        assertRejected(emptyLen)

        // Version 2 with non-zero homophone header counts is rejected
        val badVer = valid.copyOf()
        badVer[4] = 2
        assertRejected(badVer)
    }

    /** Flipped bits either lead to an [IOException] or to a model that can be used safely */
    @Test
    fun survivesCorruptData() {
        val baseModel = GlideModel.load(data.inputStream())
        val v3 = appendV3Homophones(data, listOf(Triple(baseModel.find("nihc"), 1.2f, "拟好")))
        val random = Random(3)
        for (source in listOf(data, v3)) {
            repeat(1500) {
                val bytes = source.copyOf()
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
    fun minChildPrefixCostExcludesCurrentNode() {
        val model = GlideModel.load(data.inputStream())
        val nNode = model.child(0, 'n' - 'a')
        val niNode = model.find("ni")
        val nihcNode = model.find("nihc")
        val uuNode = model.find("uu")
        val noWordCost = 255 * TestLexicon.COST_UNIT

        Assert.assertEquals(5f, model.prefixCost(0), TestLexicon.COST_UNIT)
        Assert.assertEquals(5f, model.minChildPrefixCost(0), TestLexicon.COST_UNIT)
        Assert.assertEquals(5f, model.prefixCost(nNode), TestLexicon.COST_UNIT)
        Assert.assertEquals(5f, model.minChildPrefixCost(nNode), TestLexicon.COST_UNIT)
        // "ni" has wordCost=5f and child word "nihc" with wordCost=8f
        Assert.assertEquals(5f, model.prefixCost(niNode), TestLexicon.COST_UNIT)
        Assert.assertEquals(8f, model.minChildPrefixCost(niNode), TestLexicon.COST_UNIT)
        // Leaf nodes have no children
        Assert.assertEquals(noWordCost, model.minChildPrefixCost(nihcNode), 1e-5f)
        Assert.assertEquals(noWordCost, model.minChildPrefixCost(uuNode), 1e-5f)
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
            (model.auxScoreCost(px) - model.auxScoreCost(rx)) < (model.auxCost(px) - model.auxCost(rx)) * 0.75f
        )
        val mass = niRange.sumOf { exp(-model.auxScoreCost(it).toDouble()) }
        Assert.assertEquals(1.0, mass, 1e-3)

        // Close competitor: primary-char adjusted weight is floored at 0.95 * maxNonPrimaryWeight
        val uiSyl = model.syllable('u' - 'a', 'i' - 'a')
        val uiByChar = (model.auxStart[uiSyl] until model.auxStart[uiSyl + 1]).associateBy { model.auxText(it) }
        val shiPrimary = uiByChar.getValue('是')
        val shiAlt = uiByChar.getValue('时')
        Assert.assertEquals(
            (-ln(0.95)).toFloat(),
            model.auxScoreCost(shiPrimary) - model.auxScoreCost(shiAlt),
            1e-4f
        )

        // Single synthetic aux entry with sumRaw < 0.9 preserves its mass (~1.0f cost)
        val woSyl = model.syllable('w' - 'a', 'o' - 'a')
        val woEntry = model.auxStart[woSyl]
        Assert.assertEquals(model.auxCost(woEntry), model.auxScoreCost(woEntry), 1e-4f)
    }

    @Test
    fun auxFirstTablesPrecomputeMaskCostAndBestEntry() {
        val model = TestLexicon()
            .word("ui", "是", 4f)
            .word("wo", "我", 4f)
            .word("uu", "书", 5f)
            .aux("ui", "ox", '是', 0.80f)
            .aux("ui", "oc", '时', 0.88f)
            .aux("ui", "gy", '事', 1.28f)
            .aux("ui", "bd", '实', 1.92f)
            .aux("wo", "ab", '握', 1.04f)
            .build()

        val uiSyl = model.syllable('u' - 'a', 'i' - 'a')
        val expectedMask = (1 shl ('b' - 'a')) or (1 shl ('g' - 'a')) or (1 shl ('o' - 'a'))
        Assert.assertEquals(expectedMask, model.auxFirstMask(uiSyl))

        val uiRange = model.auxStart[uiSyl] until model.auxStart[uiSyl + 1]
        val oEntries = uiRange.filter { model.auxFirst[it].toInt() == 'o' - 'a' }
        val gEntries = uiRange.filter { model.auxFirst[it].toInt() == 'g' - 'a' }
        val bEntries = uiRange.filter { model.auxFirst[it].toInt() == 'b' - 'a' }

        // Best entry per first letter is the one with lowest auxScoreCost
        Assert.assertEquals(oEntries.minBy { model.auxScoreCost(it) }, model.auxFirstBest(uiSyl, 'o' - 'a'))
        Assert.assertEquals(gEntries.single(), model.auxFirstBest(uiSyl, 'g' - 'a'))
        Assert.assertEquals(bEntries.single(), model.auxFirstBest(uiSyl, 'b' - 'a'))
        Assert.assertEquals(-1, model.auxFirstBest(uiSyl, 'z' - 'a'))
        Assert.assertEquals(Float.POSITIVE_INFINITY, model.auxFirstCost(uiSyl, 'z' - 'a'), 0f)

        // Ordering preserved and matches exact tail-hinged L2 aggregation formula
        val cShi = model.auxCost(oEntries.single { model.auxText(it) == '是' })
        val cTime = model.auxCost(oEntries.single { model.auxText(it) == '时' })
        val cMatter = model.auxCost(gEntries.single())
        val cSolid = model.auxCost(bEntries.single())
        val sumRaw = exp(-cShi.toDouble()) + exp(-cTime.toDouble()) + exp(-cMatter.toDouble()) + exp(-cSolid.toDouble())
        val hwShi = exp(-0.88 * cShi.toDouble())
        val hwTime = exp(-0.88 * cTime.toDouble())
        val hwMatter = exp(-0.88 * cMatter.toDouble())
        val hwSolid = exp(-0.88 * cSolid.toDouble())
        val wShiAdj1 = maxOf(hwShi * 0.65, minOf(hwShi, hwTime * 0.90))
        val wO = 0.82 * maxOf(wShiAdj1, hwTime) + 0.18 * sqrt(wShiAdj1 * wShiAdj1 + hwTime * hwTime)
        val wG = hwMatter
        val wB = hwSolid
        val sumW = wO + wG + wB
        val targetMass = if (sumRaw < 0.9) sumRaw else 1.0
        Assert.assertEquals((-ln(wO / sumW * targetMass) * 0.92).toFloat(), model.auxFirstCost(uiSyl, 'o' - 'a'), 1e-4f)
        Assert.assertEquals((-ln(wG / sumW * targetMass) * 0.92).toFloat(), model.auxFirstCost(uiSyl, 'g' - 'a'), 1e-4f)
        Assert.assertEquals((-ln(wB / sumW * targetMass) * 0.92).toFloat(), model.auxFirstCost(uiSyl, 'b' - 'a'), 1e-4f)
        Assert.assertTrue(model.auxFirstCost(uiSyl, 'o' - 'a') < model.auxFirstCost(uiSyl, 'g' - 'a'))
        Assert.assertTrue(model.auxFirstCost(uiSyl, 'g' - 'a') < model.auxFirstCost(uiSyl, 'b' - 'a'))

        // Low-mass single entry preserves mass scaled by 0.92
        val woSyl = model.syllable('w' - 'a', 'o' - 'a')
        val woEntry = model.auxStart[woSyl]
        Assert.assertEquals((model.auxScoreCost(woEntry) * 0.92f), model.auxFirstCost(woSyl, 'a' - 'a'), 1e-4f)

        // Syllable without aux entries
        val uuSyl = model.syllable('u' - 'a', 'u' - 'a')
        Assert.assertEquals(0, model.auxFirstMask(uuSyl))
        Assert.assertEquals(-1, model.auxFirstBest(uuSyl, 'a' - 'a'))
        Assert.assertEquals(Float.POSITIVE_INFINITY, model.auxFirstCost(uuSyl, 'a' - 'a'), 0f)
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
    fun contextOfTextMatchesExactWordsWithoutHomophoneAliasing() {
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
        // Non-primary homophone '乐' must NOT alias to '了's pairCost context
        Assert.assertEquals(-1, model.contextOfText("乐"))
        Assert.assertEquals(-1, model.contextOfText("快乐"))
        Assert.assertEquals(-1, model.contextOfText("吃"))
    }

    @Test
    fun v3WordAuxMatchCostAndWordAuxTextResolveHomophones() {
        val v2Bytes = TestLexicon()
            .word("uijm", "时间", 7.20f)
            .word("tade", "他的", 7.60f)
            .word("xtxi", "学习", 8.48f)
            .aux("ui", "oc", '时', 0.88f)
            .aux("ui", "gy", '事', 1.28f)
            .aux("ui", "bd", '实', 1.60f)
            .aux("ui", "oz", '是', 0.80f)
            .aux("jm", "mo", '间', 0.80f)
            .aux("jm", "rn", '件', 1.12f)
            .aux("jm", "zj", '践', 1.76f)
            .aux("ta", "ry", '他', 0.80f)
            .aux("ta", "ny", '她', 1.04f)
            .aux("ta", "bb", '它', 1.20f)
            .aux("de", "bu", '的', 0.40f)
            .aux("xt", "xz", '学', 0.64f)
            .aux("xi", "vd", '习', 0.72f)
            .toBytes()

        val v2 = GlideModel.load(v2Bytes.inputStream())
        val uijmNode = v2.find("uijm")
        val tadeNode = v2.find("tade")
        val xtxiNode = v2.find("xtxi")
        val uiSyl = v2.syllable('u' - 'a', 'i' - 'a')
        val jmSyl = v2.syllable('j' - 'a', 'm' - 'a')
        val taSyl = v2.syllable('t' - 'a', 'a' - 'a')
        val xtSyl = v2.syllable('x' - 'a', 't' - 'a')

        // v2 model: primary matches return 0f and primary text; non-primary returns -1f (no v3 table)
        Assert.assertFalse(v2.hasWordHomophones)
        Assert.assertEquals(0f, v2.wordAuxMatchCost(uijmNode, 0, uiSyl, 'o' - 'a', 'c' - 'a'), 0f)
        Assert.assertEquals("时间", v2.wordAuxText(uijmNode, 0, uiSyl, 'o' - 'a', 'c' - 'a'))
        Assert.assertEquals(-1f, v2.wordAuxMatchCost(uijmNode, 0, uiSyl, 'g' - 'a'), 0f)
        Assert.assertNull(v2.wordAuxText(uijmNode, 0, uiSyl, 'g' - 'a'))

        // Upgrade to v3 with secondary homophones
        val v3Bytes = appendV3Homophones(
            v2Bytes,
            listOf(
                Triple(uijmNode, 1.68f, "事件"),
                Triple(uijmNode, 2.48f, "实践"),
                Triple(uijmNode, 4.08f, "是件"),
                Triple(tadeNode, 0.80f, "她的"),
                Triple(tadeNode, 1.28f, "它的")
            )
        )
        val v3 = GlideModel.load(v3Bytes.inputStream())
        Assert.assertTrue(v3.hasWordHomophones)
        Assert.assertEquals(5, v3.wordHomophoneCount)

        // Primary matches (1-letter and 2-letter)
        Assert.assertEquals(0f, v3.wordAuxMatchCost(uijmNode, 0, uiSyl, 'o' - 'a'), 0f)
        Assert.assertEquals("时间", v3.wordAuxText(uijmNode, 0, uiSyl, 'o' - 'a'))
        Assert.assertEquals(0f, v3.wordAuxMatchCost(uijmNode, 1, jmSyl, 'm' - 'a', 'o' - 'a'), 0f)
        Assert.assertEquals("时间", v3.wordAuxText(uijmNode, 1, jmSyl, 'm' - 'a', 'o' - 'a'))

        // Secondary homophone matches: 事件 (gy / rn), 实践 (bd / zj)
        Assert.assertEquals(1.68f, v3.wordAuxMatchCost(uijmNode, 0, uiSyl, 'g' - 'a'), TestLexicon.COST_UNIT)
        Assert.assertEquals("事件", v3.wordAuxText(uijmNode, 0, uiSyl, 'g' - 'a'))
        Assert.assertEquals(1.68f, v3.wordAuxMatchCost(uijmNode, 0, uiSyl, 'g' - 'a', 'y' - 'a'), TestLexicon.COST_UNIT)
        Assert.assertEquals("事件", v3.wordAuxText(uijmNode, 0, uiSyl, 'g' - 'a', 'y' - 'a'))
        // Wrong 2nd aux letter fails match -> NaN / null
        Assert.assertTrue(v3.wordAuxMatchCost(uijmNode, 0, uiSyl, 'g' - 'a', 'x' - 'a').isNaN())
        Assert.assertNull(v3.wordAuxText(uijmNode, 0, uiSyl, 'g' - 'a', 'x' - 'a'))
        // Multiple secondary homophones matching '件' (rn): lowest delta ("事件" 1.68f < "是件" 4.08f) wins
        Assert.assertEquals(1.68f, v3.wordAuxMatchCost(uijmNode, 1, jmSyl, 'r' - 'a', 'n' - 'a'), TestLexicon.COST_UNIT)
        Assert.assertEquals("事件", v3.wordAuxText(uijmNode, 1, jmSyl, 'r' - 'a', 'n' - 'a'))
        Assert.assertEquals(2.48f, v3.wordAuxMatchCost(uijmNode, 0, uiSyl, 'b' - 'a'), TestLexicon.COST_UNIT)
        Assert.assertEquals("实践", v3.wordAuxText(uijmNode, 0, uiSyl, 'b' - 'a'))
        Assert.assertEquals(2.48f, v3.wordAuxMatchCost(uijmNode, 1, jmSyl, 'z' - 'a', 'j' - 'a'), TestLexicon.COST_UNIT)
        Assert.assertEquals("实践", v3.wordAuxText(uijmNode, 1, jmSyl, 'z' - 'a', 'j' - 'a'))

        // tade secondary homophones: 她的 / 它的
        Assert.assertEquals(0.80f, v3.wordAuxMatchCost(tadeNode, 0, taSyl, 'n' - 'a'), TestLexicon.COST_UNIT)
        Assert.assertEquals("她的", v3.wordAuxText(tadeNode, 0, taSyl, 'n' - 'a'))
        Assert.assertEquals(1.28f, v3.wordAuxMatchCost(tadeNode, 0, taSyl, 'b' - 'a', 'b' - 'a'), TestLexicon.COST_UNIT)
        Assert.assertEquals("它的", v3.wordAuxText(tadeNode, 0, taSyl, 'b' - 'a', 'b' - 'a'))

        // Word without secondary homophones: primary matches at 0f, mismatch returns NaN / null
        Assert.assertEquals(0f, v3.wordAuxMatchCost(xtxiNode, 0, xtSyl, 'x' - 'a'), 0f)
        Assert.assertEquals("学习", v3.wordAuxText(xtxiNode, 0, xtSyl, 'x' - 'a'))
        Assert.assertTrue(v3.wordAuxMatchCost(xtxiNode, 0, xtSyl, 'z' - 'a').isNaN())
        Assert.assertNull(v3.wordAuxText(xtxiNode, 0, xtSyl, 'z' - 'a'))

        // Out-of-bounds / invalid arguments safely return NaN / null
        Assert.assertTrue(v3.wordAuxMatchCost(-1, 0, uiSyl, 'o' - 'a').isNaN())
        Assert.assertTrue(v3.wordAuxMatchCost(uijmNode, -1, uiSyl, 'o' - 'a').isNaN())
        Assert.assertTrue(v3.wordAuxMatchCost(uijmNode, 5, uiSyl, 'o' - 'a').isNaN())
        Assert.assertNull(v3.wordAuxText(-1, 0, uiSyl, 'o' - 'a'))
        Assert.assertNull(v3.wordAuxText(uijmNode, 5, uiSyl, 'o' - 'a'))
    }

    @Test
    fun auxRareTailFloorAndFirstBucketNonInversion() {
        val model = TestLexicon()
            .word("de", "的", 4f)
            .word("li", "里", 4f)
            .aux("de", "bu", '的', 0.48f)
            .aux("de", "ra", '得', 1.20f)
            .aux("de", "za", '悳', 6.40f)
            .aux("li", "ta", '里', 0.56f)
            .aux("li", "aa", '理', 1.04f)
            .aux("li", "ba", '漓', 2.64f)
            .aux("li", "bb", '璃', 2.64f)
            .aux("li", "bc", '篱', 2.40f)
            .aux("li", "bd", '罹', 2.64f)
            .aux("li", "be", '藜', 2.64f)
            .build()

        // Rare-tail floor penalizes both 2-aux (threshold 4.30, slope 0.75) and 1-aux (threshold 4.10, slope 0.90)
        val deSyl = model.syllable('d' - 'a', 'e' - 'a')
        val deRange = model.auxStart[deSyl] until model.auxStart[deSyl + 1]
        val deByChar = deRange.associateBy { model.auxText(it) }
        val dePrimary = deByChar.getValue('的')
        val deCommon = deByChar.getValue('得')
        val deRare = deByChar.getValue('悳')

        val cDePri = model.auxCost(dePrimary)
        val cDeCom = model.auxCost(deCommon)
        val cDeRare = model.auxCost(deRare)
        val wDePriRaw = exp(-cDePri.toDouble())
        val wDeComRaw = exp(-cDeCom.toDouble())
        val wDeRareRaw = exp(-cDeRare.toDouble())
        val deSumRaw = wDePriRaw + wDeComRaw + wDeRareRaw
        val deTargetMass = if (deSumRaw < 0.9) deSumRaw else 1.0

        val hwDePri = exp(-0.88 * cDePri.toDouble())
        val hwDeCom = exp(-0.88 * cDeCom.toDouble())
        val hwDeRare = exp(-(0.88 * 3.75 + 1.30 * (cDeRare - 3.75f).toDouble()))
        val wDePriAdj = maxOf(hwDePri * 0.78, minOf(hwDePri, hwDeCom * 0.95))
        val wDeComAdj = hwDeCom
        val wDeRareAdj = hwDeRare
        val deSumAdj = wDePriAdj + wDeComAdj + wDeRareAdj
        val expectedRareBase2 = (-ln(wDeRareAdj / deSumAdj * deTargetMass)).toFloat()
        val expectedRareFloor2 = (cDeRare - 4.30f) * 0.75f
        Assert.assertEquals(expectedRareBase2 + expectedRareFloor2, model.auxScoreCost(deRare), 1e-4f)
        Assert.assertTrue(model.auxScoreCost(deRare) > expectedRareBase2 + 1.5f)

        val w1Pri = maxOf(hwDePri * 0.65, minOf(hwDePri, hwDeCom * 0.90))
        val w1Com = hwDeCom
        val w1Rare = hwDeRare
        val sumW1 = w1Pri + w1Com + w1Rare
        val expectedRareBase1 = (-ln(w1Rare / sumW1 * deTargetMass) * 0.92).toFloat()
        val expectedRareFloor1 = (cDeRare - 3.95f) * 1.10f
        Assert.assertEquals(
            expectedRareBase1 + expectedRareFloor1,
            model.auxFirstCost(deSyl, 'z' - 'a'),
            1e-4f
        )
        Assert.assertTrue(model.auxFirstCost(deSyl, 'z' - 'a') > expectedRareBase1 + 2.0f)

        // L2-dominant 1-aux mass prevents 5 junk chars (whose raw sum exceeds the single common char) from inverting
        val liSyl = model.syllable('l' - 'a', 'i' - 'a')
        val liRange = model.auxStart[liSyl] until model.auxStart[liSyl + 1]
        val liA = liRange.single { model.auxFirst[it].toInt() == 'a' - 'a' }
        val liB = liRange.filter { model.auxFirst[it].toInt() == 'b' - 'a' }
        val sumRawB = liB.sumOf { exp(-model.auxCost(it).toDouble()) }
        Assert.assertTrue(sumRawB > exp(-model.auxCost(liA).toDouble()))
        Assert.assertTrue(model.auxFirstCost(liSyl, 'a' - 'a') < model.auxFirstCost(liSyl, 'b' - 'a'))
        // auxFirstBest picks the lowest auxScoreCost entry ('篱') while auxFirstRangeStart points to the run start ('漓')
        Assert.assertEquals('篱', model.auxText(model.auxFirstBest(liSyl, 'b' - 'a')))
        Assert.assertEquals(liB.first(), model.auxFirstRangeStart(liSyl, 'b' - 'a'))
    }

    @Test
    fun auxFirstRangeStartAndWordAuxMasksWorkForV2AndV3() {
        val v2Bytes = TestLexicon()
            .word("ui", "是", 5.0f)
            .word("uijm", "时间", 7.20f)
            .word("uijmdu", "时间段", 9.60f)
            .word("uiyx", "实用", 8.00f)
            .word("xtxi", "学习", 8.48f)
            .word("uu", "书", 5.60f)
            .aux("ui", "bd", '实', 1.60f)
            .aux("ui", "gy", '事', 1.28f)
            .aux("ui", "oc", '时', 0.88f)
            .aux("ui", "oy", '时', 1.44f)
            .aux("ui", "wz", '市', 2.00f)
            .aux("ui", "yx", '是', 0.80f)
            .aux("jm", "kx", '见', 2.00f)
            .aux("jm", "mo", '间', 0.80f)
            .aux("jm", "rn", '件', 1.12f)
            .aux("jm", "zj", '践', 1.76f)
            .aux("du", "dg", '度', 1.04f)
            .aux("du", "dy", '段', 0.80f)
            .aux("yx", "yy", '用', 0.80f)
            .aux("xt", "xz", '学', 0.64f)
            .aux("xi", "vd", '习', 0.72f)
            .toBytes()

        val v2 = GlideModel.load(v2Bytes.inputStream())
        val uiNode = v2.find("ui")
        val uijmNode = v2.find("uijm")
        val uijmduNode = v2.find("uijmdu")
        val uiyxNode = v2.find("uiyx")
        val xtxiNode = v2.find("xtxi")
        val uuNode = v2.find("uu")
        val nonWordNode = v2.child(0, 'u' - 'a')
        val uiSyl = v2.syllable('u' - 'a', 'i' - 'a')
        val jmSyl = v2.syllable('j' - 'a', 'm' - 'a')
        val yxSyl = v2.syllable('y' - 'a', 'x' - 'a')
        val xtSyl = v2.syllable('x' - 'a', 't' - 'a')
        val xiSyl = v2.syllable('x' - 'a', 'i' - 'a')
        val uuSyl = v2.syllable('u' - 'a', 'u' - 'a')

        // v2 fallback: wordAuxFirstMask and inWordAuxFirstMask return auxFirstMask for valid inputs
        Assert.assertEquals(v2.auxFirstMask(uiSyl), v2.wordAuxFirstMask(uijmNode, 0, uiSyl))
        Assert.assertEquals(v2.auxFirstMask(jmSyl), v2.wordAuxFirstMask(uijmNode, 1, jmSyl))
        Assert.assertEquals(v2.auxFirstMask(uiSyl), v2.inWordAuxFirstMask(uiNode, 0, uiSyl))
        Assert.assertEquals(v2.auxFirstMask(jmSyl), v2.inWordAuxFirstMask(uijmNode, 1, jmSyl))
        Assert.assertEquals(0, v2.wordAuxFirstMask(nonWordNode, 0, uiSyl))
        Assert.assertEquals(0, v2.wordAuxFirstMask(-1, 0, uiSyl))
        Assert.assertEquals(0, v2.wordAuxFirstMask(uijmNode, -1, uiSyl))
        Assert.assertEquals(0, v2.wordAuxFirstMask(uijmNode, 0, -1))
        Assert.assertEquals(0, v2.inWordAuxFirstMask(-1, 0, uiSyl))
        Assert.assertEquals(0, v2.inWordAuxFirstMask(uiNode, -1, uiSyl))
        Assert.assertEquals(0, v2.inWordAuxFirstMask(uiNode, 0, -1))

        val v3Bytes = appendV3Homophones(
            v2Bytes,
            listOf(
                Triple(uijmNode, 1.68f, "事件"),
                Triple(uijmNode, 2.48f, "实践"),
                Triple(uijmduNode, 2.80f, "实践度")
            )
        )
        val v3 = GlideModel.load(v3Bytes.inputStream())

        // auxFirstRangeStart locates the first entry for each present 1st-aux letter and returns -1 otherwise
        for (letter in listOf('b', 'g', 'o', 'w', 'y')) {
            val expected = (v3.auxStart[uiSyl] until v3.auxStart[uiSyl + 1]).first {
                v3.auxFirst[it].toInt() == letter - 'a'
            }
            Assert.assertEquals(expected, v3.auxFirstRangeStart(uiSyl, letter - 'a'))
        }
        val oStart = v3.auxFirstRangeStart(uiSyl, 'o' - 'a')
        Assert.assertEquals('o' - 'a', v3.auxFirst[oStart].toInt())
        Assert.assertEquals('o' - 'a', v3.auxFirst[oStart + 1].toInt())
        Assert.assertEquals(-1, v3.auxFirstRangeStart(uiSyl, 'z' - 'a'))
        Assert.assertEquals(-1, v3.auxFirstRangeStart(uuSyl, 'a' - 'a'))
        Assert.assertEquals(-1, v3.auxFirstRangeStart(-1, 'o' - 'a'))
        Assert.assertEquals(-1, v3.auxFirstRangeStart(999, 'o' - 'a'))
        Assert.assertEquals(-1, v3.auxFirstRangeStart(uiSyl, -1))
        Assert.assertEquals(-1, v3.auxFirstRangeStart(uiSyl, 26))

        // v3 wordAuxFirstMask: primary-only node (no v3 homophones)
        Assert.assertEquals(1 shl ('x' - 'a'), v3.wordAuxFirstMask(xtxiNode, 0, xtSyl))
        Assert.assertEquals(1 shl ('v' - 'a'), v3.wordAuxFirstMask(xtxiNode, 1, xiSyl))
        Assert.assertEquals(0, v3.wordAuxFirstMask(xtxiNode, 0, uiSyl))
        Assert.assertEquals(0, v3.wordAuxFirstMask(xtxiNode, 2, xtSyl))

        // v3 wordAuxFirstMask: combines primary and v3 secondary homophones and matches wordAuxMatchCost
        val expectedUijm0 = (1 shl ('o' - 'a')) or (1 shl ('g' - 'a')) or (1 shl ('b' - 'a'))
        val expectedUijm1 = (1 shl ('m' - 'a')) or (1 shl ('r' - 'a')) or (1 shl ('z' - 'a'))
        Assert.assertEquals(expectedUijm0, v3.wordAuxFirstMask(uijmNode, 0, uiSyl))
        Assert.assertEquals(expectedUijm1, v3.wordAuxFirstMask(uijmNode, 1, jmSyl))
        for (c in 0 until GlideModel.LETTERS) {
            Assert.assertEquals(
                !v3.wordAuxMatchCost(uijmNode, 0, uiSyl, c).isNaN(),
                expectedUijm0 ushr c and 1 != 0
            )
            Assert.assertEquals(
                !v3.wordAuxMatchCost(uijmNode, 1, jmSyl, c).isNaN(),
                expectedUijm1 ushr c and 1 != 0
            )
        }
        Assert.assertEquals(0, v3.wordAuxFirstMask(nonWordNode, 0, uiSyl))
        Assert.assertEquals(0, v3.wordAuxFirstMask(-1, 0, uiSyl))
        Assert.assertEquals(0, v3.wordAuxFirstMask(v3.nodeCount, 0, uiSyl))
        Assert.assertEquals(0, v3.wordAuxFirstMask(uijmNode, -1, uiSyl))
        Assert.assertEquals(0, v3.wordAuxFirstMask(uijmNode, 0, -1))
        Assert.assertEquals(0, v3.wordAuxFirstMask(uijmNode, 0, 999))
        Assert.assertEquals(0, v3.wordAuxFirstMask(uuNode, 0, uuSyl))

        // v3 inWordAuxFirstMask (sylIdx == 0): includes primary & v3 homophone descendants, excludes node itself ('是'->'y')
        val expectedUiInWord = (1 shl ('o' - 'a')) or (1 shl ('g' - 'a')) or (1 shl ('b' - 'a'))
        Assert.assertEquals(expectedUiInWord, v3.inWordAuxFirstMask(uiNode, 0, uiSyl))
        // Repeated call exercises lazy syl0InWordAuxMask cache
        Assert.assertEquals(expectedUiInWord, v3.inWordAuxFirstMask(uiNode, 0, uiSyl))
        Assert.assertEquals(0, v3.inWordAuxFirstMask(xtxiNode, 0, xtSyl))

        // v3 inWordAuxFirstMask (sylIdx == 1): includes descendant 'uijmdu' ("时间段"/"实践度"), excludes uijm itself ("事件"->'r')
        val expectedUijmInWord = (1 shl ('m' - 'a')) or (1 shl ('z' - 'a'))
        Assert.assertEquals(expectedUijmInWord, v3.inWordAuxFirstMask(uijmNode, 1, jmSyl))
        Assert.assertEquals(0, v3.inWordAuxFirstMask(uiyxNode, 1, yxSyl))

        // Invalid arguments and syllables without aux codes return 0
        Assert.assertEquals(0, v3.inWordAuxFirstMask(-1, 0, uiSyl))
        Assert.assertEquals(0, v3.inWordAuxFirstMask(v3.nodeCount, 0, uiSyl))
        Assert.assertEquals(0, v3.inWordAuxFirstMask(uiNode, -1, uiSyl))
        Assert.assertEquals(0, v3.inWordAuxFirstMask(uiNode, 0, -1))
        Assert.assertEquals(0, v3.inWordAuxFirstMask(uiNode, 0, 999))
        Assert.assertEquals(0, v3.inWordAuxFirstMask(uiNode, 0, uuSyl))
    }

    @Test
    fun inWordAuxFirstMaskFallsBackWhenDfsExceedsLimit() {
        val lexicon = TestLexicon()
            .aux("bb", "ba", '巴', 0.80f)
            .aux("bb", "zz", '爸', 1.60f)
            .aux("dd", "ba", '巴', 0.80f)
            .aux("dd", "zz", '爸', 1.60f)
        // 20 3-syllable words under "aabb" => 40 proper descendant nodes (> 32 DFS limit)
        for (c in 'a'..'t') {
            lexicon.word("aabb${c}a", "巴巴巴", 8.0f)
        }
        // 10 3-syllable words under "ccdd" => 20 proper descendant nodes (<= 32 DFS limit)
        for (c in 'a'..'j') {
            lexicon.word("ccdd${c}a", "巴巴巴", 8.0f)
        }
        val v2Bytes = lexicon.toBytes()
        val v2 = GlideModel.load(v2Bytes.inputStream())
        val v3Bytes = appendV3Homophones(v2Bytes, listOf(Triple(v2.find("aabbaa"), 1.60f, "八八八")))
        val v3 = GlideModel.load(v3Bytes.inputStream())

        val bbSyl = v3.syllable('b' - 'a', 'b' - 'a')
        val ddSyl = v3.syllable('d' - 'a', 'd' - 'a')
        val aabbNode = v3.syllableNode('b' - 'a', 'b' - 'a', v3.syllableNode('a' - 'a', 'a' - 'a'))
        val ccddNode = v3.syllableNode('d' - 'a', 'd' - 'a', v3.syllableNode('c' - 'a', 'c' - 'a'))
        Assert.assertTrue(aabbNode >= 0)
        Assert.assertTrue(ccddNode >= 0)
        Assert.assertEquals((1 shl ('b' - 'a')) or (1 shl ('z' - 'a')), v3.auxFirstMask(bbSyl))

        // Within DFS limit: prunes unused 'z'
        Assert.assertEquals(1 shl ('b' - 'a'), v3.inWordAuxFirstMask(ccddNode, 1, ddSyl))
        // Exceeding DFS limit: conservatively falls back to full auxFirstMask
        Assert.assertEquals(v3.auxFirstMask(bbSyl), v3.inWordAuxFirstMask(aabbNode, 1, bbSyl))
    }

    @Test
    fun tailHingedL2FirstAuxPreventsSixRareCharBucketInversion() {
        // Under binary contract u_e = exp(-2 * auxCost) ~ W_e:
        // 1) Rare-tail regime (yc): 1 stronger char at 3.68f vs 6 rare chars each at 4.56f
        //    (6 * exp(-2 * 4.56) >= exp(-2 * 3.68) and -ln(sum exp(-4.56)) = 2.77 < 3.95 rare threshold)
        // 2) Below-hinge regime (qu): 1 stronger char at 2.00f vs 6 weaker chars each at 2.88f
        //    (6 * exp(-2 * 2.88) >= exp(-2 * 2.00))
        val model = TestLexicon()
            .word("yc", "要", 4.0f)
            .word("qu", "去", 4.0f)
            .aux("yc", "xn", '要', 1.04f)
            .aux("yc", "cu", '药', 3.68f)
            .aux("yc", "va", '鹞', 4.56f)
            .aux("yc", "vb", '舀', 4.56f)
            .aux("yc", "vc", '飖', 4.56f)
            .aux("yc", "vd", '幺', 4.56f)
            .aux("yc", "ve", '繇', 4.56f)
            .aux("yc", "vf", '筄', 4.56f)
            .aux("qu", "ts", '去', 0.96f)
            .aux("qu", "ey", '取', 2.00f)
            .aux("qu", "ua", '躯', 2.88f)
            .aux("qu", "ub", '屈', 2.88f)
            .aux("qu", "uc", '趋', 2.88f)
            .aux("qu", "ud", '渠', 2.88f)
            .aux("qu", "ue", '磲', 2.88f)
            .aux("qu", "uf", '嶇', 2.88f)
            .build()

        val ycSyl = model.syllable('y' - 'a', 'c' - 'a')
        val ycRange = model.auxStart[ycSyl] until model.auxStart[ycSyl + 1]
        val ycSingle = ycRange.single { model.auxFirst[it].toInt() == 'c' - 'a' }
        val ycBucket6 = ycRange.filter { model.auxFirst[it].toInt() == 'v' - 'a' }
        Assert.assertEquals(6, ycBucket6.size)
        val uSingleYc = exp(-2.0 * model.auxCost(ycSingle))
        val uBucket6Yc = ycBucket6.sumOf { exp(-2.0 * model.auxCost(it)) }
        Assert.assertTrue(uBucket6Yc >= uSingleYc * 0.99)
        // Single stronger char decisively beats 6-rare-char collision bucket (with bestRaw1 = min(c_eff) > 3.95f)
        Assert.assertTrue(model.auxFirstCost(ycSyl, 'c' - 'a') + 1.0f < model.auxFirstCost(ycSyl, 'v' - 'a'))

        val quSyl = model.syllable('q' - 'a', 'u' - 'a')
        val quRange = model.auxStart[quSyl] until model.auxStart[quSyl + 1]
        val quSingle = quRange.single { model.auxFirst[it].toInt() == 'e' - 'a' }
        val quBucket6 = quRange.filter { model.auxFirst[it].toInt() == 'u' - 'a' }
        Assert.assertEquals(6, quBucket6.size)
        val uSingleQu = exp(-2.0 * model.auxCost(quSingle))
        val uBucket6Qu = quBucket6.sumOf { exp(-2.0 * model.auxCost(it)) }
        Assert.assertTrue(uBucket6Qu >= uSingleQu * 0.99)
        Assert.assertTrue(model.auxFirstCost(quSyl, 'e' - 'a') < model.auxFirstCost(quSyl, 'u' - 'a'))
    }

    @Test
    fun auxEntryContextAndIsPrimaryAuxEntryResolveOneCharContexts() {
        val model = TestLexicon()
            .word("ta", "他", 4.0f)
            .word("nv", "她", 4.8f)
            .word("mf", "们", 5.2f)
            .word("uu", "书", 5.6f)
            .aux("ta", "ry", '他', 0.80f)
            .aux("ta", "ny", '她', 1.12f)
            .aux("ta", "nn", '塌', 2.40f)
            .aux("ta", "bb", '它', 1.44f)
            .pair("ta", "mf", -1.6f)
            .pair("nv", "mf", -1.2f)
            .build()

        val taSyl = model.syllable('t' - 'a', 'a' - 'a')
        val uuSyl = model.syllable('u' - 'a', 'u' - 'a')
        val taCtx = model.context(model.find("ta"))
        val sheCtx = model.context(model.find("nv"))
        Assert.assertTrue(taCtx >= 0 && sheCtx >= 0 && taCtx != sheCtx)

        // Primary aux entry ('他' under "ta")
        Assert.assertTrue(model.isPrimaryAuxEntry(taSyl, 'r' - 'a'))
        Assert.assertTrue(model.isPrimaryAuxEntry(taSyl, 'r' - 'a', 'y' - 'a'))
        Assert.assertFalse(model.isPrimaryAuxEntry(taSyl, 'r' - 'a', 'z' - 'a'))
        Assert.assertEquals(taCtx, model.auxEntryContext(taSyl, 'r' - 'a'))
        Assert.assertEquals(taCtx, model.auxEntryContext(taSyl, 'r' - 'a', 'y' - 'a'))

        // Non-primary aux entry whose character ('她') has a 1-char context node in the trie;
        // 1-aux 'n' picks '她' (1.12f) over '塌' (2.40f)
        Assert.assertFalse(model.isPrimaryAuxEntry(taSyl, 'n' - 'a'))
        Assert.assertFalse(model.isPrimaryAuxEntry(taSyl, 'n' - 'a', 'y' - 'a'))
        Assert.assertEquals(sheCtx, model.auxEntryContext(taSyl, 'n' - 'a'))
        Assert.assertEquals(sheCtx, model.auxEntryContext(taSyl, 'n' - 'a', 'y' - 'a'))
        // Explicit 2-aux 'nn' selects '塌', which has no 1-char context node -> -1
        Assert.assertEquals(-1, model.auxEntryContext(taSyl, 'n' - 'a', 'n' - 'a'))

        // Non-primary aux entry ('它') without a 1-char context node -> -1
        Assert.assertFalse(model.isPrimaryAuxEntry(taSyl, 'b' - 'a'))
        Assert.assertEquals(-1, model.auxEntryContext(taSyl, 'b' - 'a'))
        Assert.assertEquals(-1, model.auxEntryContext(taSyl, 'b' - 'a', 'b' - 'a'))

        // Absent aux codes and out-of-range arguments
        Assert.assertFalse(model.isPrimaryAuxEntry(taSyl, 'z' - 'a'))
        Assert.assertFalse(model.isPrimaryAuxEntry(uuSyl, 'a' - 'a'))
        Assert.assertFalse(model.isPrimaryAuxEntry(-1, 'r' - 'a'))
        Assert.assertEquals(-1, model.auxEntryContext(taSyl, 'z' - 'a'))
        Assert.assertEquals(-1, model.auxEntryContext(uuSyl, 'a' - 'a'))
        Assert.assertEquals(-1, model.auxEntryContext(-1, 'r' - 'a'))
        Assert.assertEquals(-1, model.auxEntryContext(taSyl, -1))
        Assert.assertEquals(-1, model.auxEntryContext(taSyl, 26))
        Assert.assertEquals(-1, model.auxEntryContext(taSyl, 'r' - 'a', 26))
    }

    @Test
    fun findCompoundCostResolvesTrieAndV3Homophones() {
        val v2Bytes = TestLexicon()
            .word("ta", "他", 4.40f)
            .word("mf", "们", 5.20f)
            .word("tamf", "他们", 5.92f)
            .word("na", "那", 4.56f)
            .word("ge", "个", 4.24f)
            .word("nage", "那个", 6.96f)
            .word("li", "里", 4.80f)
            .word("ji", "及", 5.04f)
            .word("liji", "立即", 8.16f)
            .word("xt", "学", 5.12f)
            .word("xi", "习", 5.60f)
            .word("xtxi", "学习", 7.36f)
            .word("buvi", "不知", 7.60f)
            .word("buvidc", "不知道", 6.80f)
            .word("vidc", "知道", 6.40f)
            .aux("ta", "ry", '他', 0.64f)
            .aux("ta", "ny", '她', 1.12f)
            .aux("ta", "bb", '它', 1.28f)
            .aux("mf", "rm", '们', 0.40f)
            .aux("na", "er", '那', 0.56f)
            .aux("na", "ke", '哪', 1.04f)
            .aux("ge", "rl", '个', 0.40f)
            .aux("li", "ub", '立', 1.36f)
            .aux("ji", "ge", '即', 1.20f)
            .aux("xt", "xz", '学', 0.64f)
            .aux("xi", "vd", '习', 0.72f)
            .aux("bu", "gi", '不', 0.40f)
            .aux("vi", "uk", '知', 0.72f)
            .aux("dc", "zz", '道', 0.64f)
            .toBytes()
        val v2 = GlideModel.load(v2Bytes.inputStream())
        val tamfNode = v2.find("tamf")
        val nageNode = v2.find("nage")
        val v3Bytes = appendV3Homophones(
            v2Bytes,
            listOf(
                Triple(tamfNode, 1.92f, "它们"),
                Triple(tamfNode, 2.72f, "她们"),
                Triple(nageNode, 1.28f, "哪个")
            )
        )
        val model = GlideModel.load(v3Bytes.inputStream())

        // v3 homophone compounds: "她" + "们" -> "她们", "哪" + "个" -> "哪个"
        Assert.assertEquals(5.92f + 2.72f, model.findCompoundCost("她", "们"), TestLexicon.COST_UNIT)
        Assert.assertEquals(5.92f + 2.72f, model.findCompoundCost("找她", "们"), TestLexicon.COST_UNIT)
        Assert.assertEquals(6.96f + 1.28f, model.findCompoundCost("哪", "个"), TestLexicon.COST_UNIT)

        // Primary trie compounds: "立" + "即" -> "立即", "学" + "习" -> "学习"
        Assert.assertEquals(8.16f, model.findCompoundCost("立", "即"), TestLexicon.COST_UNIT)
        Assert.assertEquals(7.36f, model.findCompoundCost("学", "习"), TestLexicon.COST_UNIT)

        // Multi-suffix minimum: "不知" + "道" checks both "不知道" (6.80f) and "知道" (6.40f), picking 6.40f
        Assert.assertEquals(6.40f, model.findCompoundCost("不知", "道"), TestLexicon.COST_UNIT)

        // Non-existent pairs and invalid lengths return Float.NaN
        Assert.assertTrue(model.findCompoundCost("立", "们").isNaN())
        Assert.assertTrue(model.findCompoundCost("她", "习").isNaN())
        Assert.assertTrue(model.findCompoundCost("", "们").isNaN())
        Assert.assertTrue(model.findCompoundCost("她", "").isNaN())
        Assert.assertTrue(model.findCompoundCost("她", "们们们们").isNaN())
    }

    private fun decodeAll(model: GlideModel) {
        val decoder = GlideDecoder(model)
        for (keys in listOf("nihc", "nirx", "uu")) {
            decoder.decode(TestFinger.draw(keys), TestFinger.layout, GlideContext(GlideAux.Direct, previousText = "你好"))
        }
    }
}
