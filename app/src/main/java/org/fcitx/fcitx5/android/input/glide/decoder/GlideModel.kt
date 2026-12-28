/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Language data for [GlideDecoder]: a letter trie with word costs, costs of neighbouring syllables and words, and
 * auxiliary codes. Immutable, so it can be shared between threads. `tools/glide` has the description of
 * the file format and the scripts that produce it.
 *
 * Costs are `-ln P`, stored as multiples of [costUnit] nats.
 */
class GlideModel private constructor(
    internal val costUnit: Float,
    /** bit c is set when the node has a child for the letter 'a'+c */
    internal val childMask: IntArray,
    private val cost: ByteArray,
    private val textLength: ByteArray,
    private val textPool: CharArray,
    private val syllableCodes: IntArray,
    private val bigram: ByteArray,
    internal val auxStart: IntArray,
    internal val auxFirst: ByteArray,
    internal val auxSecond: ByteArray,
    private val auxCost: ByteArray,
    private val auxChar: CharArray,
    /** Nodes of words with a list of words that often follow them, ascending. An index in here is called context */
    private val contextNodes: IntArray,
    private val contextCost: ByteArray,
    private val contextEnd: ByteArray,
    private val contextMore: ByteArray,
    private val pairStart: IntArray,
    /** Nodes of the words in the lists, ascending. The lists contain indices in here, ascending */
    private val nextNodes: IntArray,
    private val pairNext: CharArray,
    private val pairCost: ByteArray,
    /** Secondary homophones of multi-syllable words, grouped by trie node ascending */
    private val homNode: IntArray,
    private val homDelta: ByteArray,
    private val homLen: ByteArray,
    private val homText: CharArray
) {
    /** Children of a node are consecutive and ordered by letter, this is the index of the first one */
    internal val firstChild = IntArray(childMask.size)

    /** Lowest word cost in the subtree of a node, the node itself included */
    private val bestCost = ByteArray(childMask.size)

    /** Lowest word cost among proper descendants of a node (excluding the node itself) */
    private val minChildCost = ByteArray(childMask.size)

    /** Number of words before every [BLOCK]th node, and text length before every [BLOCK]th word */
    private val wordsBefore: IntArray
    private val textBefore: IntArray
    private val homTextBefore: IntArray

    private val syllableCount = syllableCodes.size
    private val syllableIndex = ShortArray(LETTERS * LETTERS) { -1 }

    /** Trie node of each two-letter syllable, or -1 */
    private val syllableNodes = IntArray(syllableCodes.size) { -1 }
    private val syllablePrimaryChar = CharArray(syllableCodes.size)
    private val syllableHasPrimary = BooleanArray(syllableCodes.size)

    /** Context of each syllable, or -1 */
    private val syllableContext = IntArray(syllableCodes.size) { -1 }
    private val contextOfText = HashMap<String, Int>(2 * contextNodes.size)

    /** Context of the 1-character word corresponding to each auxiliary entry, or -1 */
    private val auxEntryCtx = IntArray(auxCost.size) { -1 }

    /** Minimum pair cost (capped at <= 0) for each context */
    private val minPairCost = FloatArray(contextNodes.size)

    /** Reweighted auxiliary code costs that flatten frequency skew and dampen the #1 homophone */
    private val auxScoreCost = FloatArray(auxCost.size)

    /** Precomputed 1-letter auxiliary code lookup tables per syllable */
    private val auxFirstMask = IntArray(syllableCodes.size)
    private val auxFirstOffset = IntArray(syllableCodes.size + 1)
    private val auxFirstCost: FloatArray
    private val auxFirstBest: IntArray
    private val auxFirstEntryStart: IntArray

    /** Lazily cached [inWordAuxFirstMask] for sylIdx == 0 per syllable (-1 if uncomputed) */
    private val syl0InWordAuxMask = IntArray(syllableCodes.size) { -1 }

    /** Top-K homophone characters and their relative prior penalties per syllable */
    private val homophoneChars = Array(syllableCodes.size) { EMPTY_CHARS }
    private val homophoneCosts = Array(syllableCodes.size) { EMPTY_FLOATS }

    /** Compact open-addressing map from Char -> up to 6 packed 10-bit syllable IDs (count in bits 60..63) */
    private val charSylKeys: CharArray
    private val charSylPacked: LongArray

    val nodeCount get() = childMask.size
    val wordCount get() = textLength.size
    internal val hasWordHomophones: Boolean get() = homNode.isNotEmpty()
    internal val wordHomophoneCount: Int get() = homNode.size

    init {
        var next = 1
        for (i in childMask.indices) {
            // a parent always comes before its children, this also rules out cycles and unreachable nodes
            check(next > i) { "node $i has no parent" }
            check(childMask[i] ushr LETTERS == 0) { "node $i has a child that is not a letter" }
            firstChild[i] = next
            next += Integer.bitCount(childMask[i])
        }
        check(next == childMask.size) { "$next nodes in the trie instead of ${childMask.size}" }

        for (i in childMask.indices.reversed()) {
            var bestChild = NO_WORD.toInt() and 0xff
            for (child in firstChild[i] until firstChild[i] + Integer.bitCount(childMask[i])) {
                bestChild = minOf(bestChild, bestCost[child].toInt() and 0xff)
            }
            minChildCost[i] = bestChild.toByte()
            bestCost[i] = minOf(bestChild, cost[i].toInt() and 0xff).toByte()
        }

        wordsBefore = IntArray(cost.size / BLOCK + 1)
        var words = 0
        for (i in cost.indices) {
            if (i % BLOCK == 0) wordsBefore[i / BLOCK] = words
            if (cost[i] != NO_WORD) words++
        }
        check(words == textLength.size) { "$words words in the trie instead of ${textLength.size}" }

        textBefore = IntArray(textLength.size / BLOCK + 1)
        var units = 0
        for (i in textLength.indices) {
            if (i % BLOCK == 0) textBefore[i / BLOCK] = units
            units += textLength[i].toInt() and 0xff
        }
        check(units == textPool.size) { "$units characters of text instead of ${textPool.size}" }

        check(homNode.size == homDelta.size && homNode.size == homLen.size) { "bad word homophone tables" }
        for (i in homNode.indices) {
            check(i == 0 || homNode[i - 1] <= homNode[i]) { "bad order of word homophones" }
            check(homNode[i] in childMask.indices && isWord(homNode[i])) { "bad word homophone node" }
            check((homLen[i].toInt() and 0xff) > 0) { "empty word homophone text" }
        }
        homTextBefore = IntArray(homLen.size / BLOCK + 1)
        var homUnits = 0
        for (i in homLen.indices) {
            if (i % BLOCK == 0) homTextBefore[i / BLOCK] = homUnits
            homUnits += homLen[i].toInt() and 0xff
        }
        check(homUnits == homText.size) { "$homUnits homophone characters instead of ${homText.size}" }

        for (i in syllableCodes.indices) {
            val code = syllableCodes[i]
            check(code < syllableIndex.size && (i == 0 || code > syllableCodes[i - 1])) { "bad syllable $code" }
            syllableIndex[code] = i.toShort()
            val node = syllableNode(code / LETTERS, code % LETTERS)
            syllableNodes[i] = node
            if (node >= 0 && isWord(node)) {
                val wIdx = wordIndex(node)
                if ((textLength[wIdx].toInt() and 0xff) == 1) {
                    syllablePrimaryChar[i] = textPool[wordStart(wIdx)]
                    syllableHasPrimary[i] = true
                }
            }
        }

        if (contextNodes.isNotEmpty()) {
            check(isAscending(contextNodes)) { "bad order of contexts" }
            check(contextNodes.all { it in childMask.indices && isWord(it) }) { "bad context" }
            check(isAscending(nextNodes) && nextNodes.all { it in childMask.indices && isWord(it) }) { "bad next word" }
            check(pairStart[0] == 0 && pairStart[contextNodes.size] == pairNext.size) { "bad range of word pairs" }
            for (i in contextNodes.indices) {
                check(pairStart[i] <= pairStart[i + 1]) { "bad range of word pairs" }
                // several words can have the same text when a character has more than one reading
                val text = text(contextNodes[i])
                val old = contextOfText[text]
                if (old == null || wordCost(contextNodes[i]) < wordCost(contextNodes[old])) contextOfText[text] = i
            }
            for (i in contextNodes.indices) {
                var min = 0f
                for (p in pairStart[i] until pairStart[i + 1]) {
                    val c = pairCost[p] * costUnit
                    if (c < min) min = c
                }
                minPairCost[i] = min
            }
            for (i in syllableCodes.indices) {
                val node = syllableNodes[i]
                if (node >= 0) syllableContext[i] = context(node)
            }
        }
        check(auxStart[0] == 0 && auxStart[syllableCount] == auxFirst.size) { "bad range of auxiliary codes" }
        for (i in 0 until syllableCount) {
            check(auxStart[i] <= auxStart[i + 1]) { "bad range of auxiliary codes" }
        }
        for (i in auxFirst.indices) {
            check(auxFirst[i] in 0 until LETTERS && (auxSecond[i] == NO_LETTER || auxSecond[i] in 0 until LETTERS)) {
                "auxiliary code $i is not made of letters"
            }
        }
        for (i in 0 until syllableCount) {
            for (e in auxStart[i] + 1 until auxStart[i + 1]) {
                check(auxFirst[e - 1] <= auxFirst[e]) { "bad order of auxiliary codes" }
            }
        }

        if (contextNodes.isNotEmpty() && auxChar.isNotEmpty()) {
            val oneCharCtx = IntArray(0x10000) { -1 }
            for (i in contextNodes.indices) {
                val cNode = contextNodes[i]
                val wIdx = wordIndex(cNode)
                if ((textLength[wIdx].toInt() and 0xff) == 1) {
                    val chCode = textPool[wordStart(wIdx)].code
                    val prev = oneCharCtx[chCode]
                    if (prev < 0 || wordCost(cNode) < wordCost(contextNodes[prev])) {
                        oneCharCtx[chCode] = i
                    }
                }
            }
            for (s in 0 until syllableCount) {
                val sCtx = syllableContext[s]
                val hasPri = syllableHasPrimary[s]
                val priCh = syllablePrimaryChar[s]
                for (e in auxStart[s] until auxStart[s + 1]) {
                    auxEntryCtx[e] = if (sCtx >= 0 && hasPri && auxChar[e] == priCh) {
                        sCtx
                    } else {
                        oneCharCtx[auxChar[e].code]
                    }
                }
            }
        }

        // Precompute compact primitive Char -> syllables table (and 1-pass lexicon marginal character prior on full models)
        val calibrateLexicon = textLength.size >= LEXICON_CALIBRATION_MIN_WORDS &&
            auxCost.isNotEmpty() && syllableCount > 0
        val csSize = if (syllableCount == 0) {
            0
        } else if (!calibrateLexicon && auxChar.size < 2048) {
            nextPowerOfTwo(maxOf(16, (auxChar.size + minOf(textLength.size, 2048) * 4) * 2)).coerceAtMost(CHAR_SYL_TABLE_SIZE)
        } else if (auxChar.size > 20_000) {
            CHAR_SYL_TABLE_SIZE * 2
        } else {
            CHAR_SYL_TABLE_SIZE
        }
        val csKeys = CharArray(csSize)
        val csPacked = LongArray(csSize)
        val csMask = csSize - 1
        val csMaxFill = csSize - (csSize ushr 3)
        var csDistinct = 0

        fun addCharSyllable(ch: Char, syl: Int) {
            if (csSize == 0 || syl !in 0 until syllableCount) return
            var slot = charHash(ch, csMask)
            while (true) {
                val packed = csPacked[slot]
                if (packed == 0L) {
                    if (csDistinct >= csMaxFill) return
                    csKeys[slot] = ch
                    csPacked[slot] = (1L shl 60) or syl.toLong()
                    csDistinct++
                    return
                }
                if (csKeys[slot] == ch) {
                    val cnt = (packed ushr 60).toInt()
                    for (k in 0 until cnt) {
                        if (((packed ushr (10 * k)) and 0x3ffL).toInt() == syl) return
                    }
                    if (cnt < MAX_PACKED_SYLLABLES_PER_CHAR) {
                        csPacked[slot] = ((cnt + 1).toLong() shl 60) or
                            (packed and 0x0fff_ffff_ffff_ffffL) or
                            (syl.toLong() shl (10 * cnt))
                    }
                    return
                }
                slot = (slot + 1) and csMask
            }
        }

        for (s in 0 until syllableCount) {
            if (syllableHasPrimary[s]) {
                addCharSyllable(syllablePrimaryChar[s], s)
            }
            for (e in auxStart[s] until auxStart[s + 1]) {
                addCharSyllable(auxChar[e], s)
            }
        }

        var lexEntryMass: DoubleArray? = null
        var lexSylTotal: DoubleArray? = null
        var canonHead: IntArray? = null
        var sameCharCount: ByteArray? = null

        if (syllableCount > 0 && textLength.isNotEmpty() && Integer.bitCount(childMask[0]) > 0) {
            val htSize = if (calibrateLexicon) nextPowerOfTwo(maxOf(16, auxCost.size * 2)) else 0
            val htMask = htSize - 1
            val htKeys = if (calibrateLexicon) IntArray(htSize) { -1 } else EMPTY_INTS
            val htHead = if (calibrateLexicon) IntArray(htSize) { -1 } else EMPTY_INTS
            val cHead = if (calibrateLexicon) IntArray(auxCost.size) else EMPTY_INTS
            val sCount = if (calibrateLexicon) ByteArray(auxCost.size) else EMPTY_BYTES
            val lMass = if (calibrateLexicon) DoubleArray(auxCost.size) else EMPTY_DOUBLES
            val lSylTot = if (calibrateLexicon) DoubleArray(syllableCount) else EMPTY_DOUBLES

            if (calibrateLexicon) {
                for (s in 0 until syllableCount) {
                    for (e in auxStart[s] until auxStart[s + 1]) {
                        val key = (s shl 16) or auxChar[e].code
                        var slot = sylCharHash(key, htMask)
                        while (true) {
                            val cur = htKeys[slot]
                            if (cur == -1) {
                                htKeys[slot] = key
                                htHead[slot] = e
                                cHead[e] = e
                                sCount[e] = 1
                                break
                            }
                            if (cur == key) {
                                val head = htHead[slot]
                                cHead[e] = head
                                val curCnt = sCount[head].toInt() and 0xff
                                if (curCnt < 255) sCount[head] = (curCnt + 1).toByte()
                                break
                            }
                            slot = (slot + 1) and htMask
                        }
                    }
                }
            }

            val hasHomBitset = if (homNode.isNotEmpty()) {
                IntArray((childMask.size + 31) ushr 5).also { bits ->
                    for (hn in homNode) {
                        bits[hn ushr 5] = bits[hn ushr 5] or (1 shl (hn and 31))
                    }
                }
            } else {
                EMPTY_INTS
            }

            val maxDescentDepth = if (calibrateLexicon) Int.MAX_VALUE else MAX_COMPOUND_CHARS * 2
            var stackNode = IntArray(256)
            var stackDepth = IntArray(256)
            var stackLetter = IntArray(256)
            var letterPath = IntArray(32)
            var sylStack = IntArray(16)
            var top = 0

            var rootMask = childMask[0]
            var rootChild = firstChild[0]
            while (rootMask != 0) {
                val letter = Integer.numberOfTrailingZeros(rootMask)
                stackNode[top] = rootChild++
                stackDepth[top] = 1
                stackLetter[top] = letter
                top++
                rootMask = rootMask and (rootMask - 1)
            }

            while (top > 0) {
                top--
                val d = stackNode[top]
                val depth = stackDepth[top]
                val letter = stackLetter[top]
                if (depth > letterPath.size) {
                    letterPath = letterPath.copyOf(maxOf(letterPath.size * 2, depth + 2))
                    sylStack = sylStack.copyOf(maxOf(sylStack.size * 2, (depth ushr 1) + 2))
                }
                letterPath[depth - 1] = letter
                if ((depth and 1) == 0) {
                    val nSyls = depth ushr 1
                    sylStack[nSyls - 1] = syllable(letterPath[depth - 2], letter)
                    if (isWord(d)) {
                        val wIdx = wordIndex(d)
                        val tLen = textLength[wIdx].toInt() and 0xff
                        if (tLen == nSyls) {
                            val wCost = wordCost(d)
                            val tStart = wordStart(wIdx)
                            val indexCompound = !calibrateLexicon ||
                                (nSyls in 2..MAX_COMPOUND_CHARS && wCost <= COMPOUND_POLYPHONE_MAX_COST)
                            if (calibrateLexicon) {
                                val pNode = exp(-wCost.toDouble())
                                for (m in 0 until nSyls) {
                                    val sm = sylStack[m]
                                    if (sm < 0) continue
                                    val ch = textPool[tStart + m]
                                    if (indexCompound) addCharSyllable(ch, sm)
                                    val key = (sm shl 16) or ch.code
                                    var slot = sylCharHash(key, htMask)
                                    while (true) {
                                        val cur = htKeys[slot]
                                        if (cur == -1) break
                                        if (cur == key) {
                                            lMass[htHead[slot]] += pNode
                                            lSylTot[sm] += pNode
                                            break
                                        }
                                        slot = (slot + 1) and htMask
                                    }
                                }
                            } else if (nSyls in 2..MAX_COMPOUND_CHARS) {
                                for (m in 0 until nSyls) {
                                    val sm = sylStack[m]
                                    if (sm >= 0) addCharSyllable(textPool[tStart + m], sm)
                                }
                            }

                            if (hasHomBitset.isNotEmpty() && ((hasHomBitset[d ushr 5] ushr (d and 31)) and 1) != 0) {
                                val hit = Arrays.binarySearch(homNode, d)
                                if (hit >= 0) {
                                    var lo = hit
                                    while (lo > 0 && homNode[lo - 1] == d) lo--
                                    var hi = hit + 1
                                    while (hi < homNode.size && homNode[hi] == d) hi++
                                    var hPos = homStart(lo)
                                    for (h in lo until hi) {
                                        val hLen = homLen[h].toInt() and 0xff
                                        if (hLen == nSyls) {
                                            val hCost = wCost + (homDelta[h].toInt() and 0xff) * costUnit
                                            val idxHomCompound = !calibrateLexicon ||
                                                (nSyls in 2..MAX_COMPOUND_CHARS && hCost <= COMPOUND_POLYPHONE_MAX_COST)
                                            if (calibrateLexicon) {
                                                val pHom = exp(-hCost.toDouble())
                                                for (m in 0 until nSyls) {
                                                    val sm = sylStack[m]
                                                    if (sm < 0) continue
                                                    val ch = homText[hPos + m]
                                                    if (idxHomCompound) addCharSyllable(ch, sm)
                                                    val key = (sm shl 16) or ch.code
                                                    var slot = sylCharHash(key, htMask)
                                                    while (true) {
                                                        val cur = htKeys[slot]
                                                        if (cur == -1) break
                                                        if (cur == key) {
                                                            lMass[htHead[slot]] += pHom
                                                            lSylTot[sm] += pHom
                                                            break
                                                        }
                                                        slot = (slot + 1) and htMask
                                                    }
                                                }
                                            } else if (nSyls in 2..MAX_COMPOUND_CHARS) {
                                                for (m in 0 until nSyls) {
                                                    val sm = sylStack[m]
                                                    if (sm >= 0) addCharSyllable(homText[hPos + m], sm)
                                                }
                                            }
                                        }
                                        hPos += hLen
                                    }
                                }
                            }
                        }
                    }
                }
                if (depth < maxDescentDepth) {
                    var cMask = childMask[d]
                    if (cMask != 0) {
                        val cc = Integer.bitCount(cMask)
                        if (top + cc > stackNode.size) {
                            val newCap = maxOf(stackNode.size * 2, top + cc)
                            stackNode = stackNode.copyOf(newCap)
                            stackDepth = stackDepth.copyOf(newCap)
                            stackLetter = stackLetter.copyOf(newCap)
                        }
                        var cIdx = firstChild[d]
                        val nextDepth = depth + 1
                        while (cMask != 0) {
                            val cLetter = Integer.numberOfTrailingZeros(cMask)
                            stackNode[top] = cIdx++
                            stackDepth[top] = nextDepth
                            stackLetter[top] = cLetter
                            top++
                            cMask = cMask and (cMask - 1)
                        }
                    }
                }
            }

            if (calibrateLexicon) {
                lexEntryMass = lMass
                lexSylTotal = lSylTot
                canonHead = cHead
                sameCharCount = sCount
            }
        }
        charSylKeys = csKeys
        charSylPacked = csPacked

        val tempChars = CharArray(MAX_HOMOPHONES)
        val tempCosts = FloatArray(MAX_HOMOPHONES)
        val maxFirstEntries = minOf(auxFirst.size, syllableCount * LETTERS)
        val tmpFirstCost = FloatArray(maxFirstEntries)
        val tmpFirstBest = IntArray(maxFirstEntries)
        val tmpFirstEntryStart = IntArray(maxFirstEntries)
        val firstW1Buf = DoubleArray(LETTERS)
        val firstBestRaw1Buf = FloatArray(LETTERS)
        val firstBestBuf = IntArray(LETTERS)
        val firstEntryStartBuf = IntArray(LETTERS)
        var firstTotal = 0

        for (s in 0 until syllableCount) {
            val hasPrimary = syllableHasPrimary[s]
            val primaryChar = if (hasPrimary) syllablePrimaryChar[s] else '\u0000'

            val start = auxStart[s]
            val end = auxStart[s + 1]
            val count = end - start

            if (count > 0) {
                var sumRaw = 0.0
                var sumU = 0.0
                val wRaw = DoubleArray(count)
                val uZi = DoubleArray(count)
                val cEff = FloatArray(count)
                for (k in 0 until count) {
                    val e = start + k
                    val rc = auxCost(e)
                    cEff[k] = rc
                    val w = exp(-rc.toDouble())
                    wRaw[k] = w
                    sumRaw += w
                    val u = w * w
                    uZi[k] = u
                    sumU += u
                }

                if (calibrateLexicon && count >= 2 && sumU > 0.0 && sumRaw > 0.0) {
                    val sylLexTot = lexSylTotal!![s]
                    if (sylLexTot > 0.0) {
                        val lMass = lexEntryMass!!
                        val cHead = canonHead!!
                        val sCnt = sameCharCount!!
                        var priLexMass = 0.0
                        var priZiU = 0.0
                        if (hasPrimary) {
                            for (k in 0 until count) {
                                val e = start + k
                                if (auxChar[e] == primaryChar) {
                                    val head = cHead[e]
                                    priLexMass += lMass[head] / (sCnt[head].toInt() and 0xff)
                                    priZiU += uZi[k]
                                }
                            }
                        }
                        val priLexShare = priLexMass / sylLexTot
                        val priZiShare = priZiU / sumU
                        val funcDom = maxOf(priLexShare, priZiShare) > AUX_LEX_FUNC_DOM_SHARE

                        var minPriRawByte = Int.MAX_VALUE
                        var minNpRawByte = Int.MAX_VALUE
                        for (k in 0 until count) {
                            val e = start + k
                            val rc = cEff[k]
                            val isPri = hasPrimary && auxChar[e] == primaryChar
                            val rawByte = auxCost[e].toInt() and 0xff
                            if (isPri) {
                                if (rawByte < minPriRawByte) minPriRawByte = rawByte
                            } else {
                                if (rawByte < minNpRawByte) minNpRawByte = rawByte
                            }
                            val pZi = if (funcDom) {
                                uZi[k] / sumU
                            } else {
                                0.5 * (uZi[k] / sumU) + 0.5 * (wRaw[k] / sumRaw)
                            }
                            val head = cHead[e]
                            val lm = lMass[head] / (sCnt[head].toInt() and 0xff)
                            val pLex = (lm + AUX_LEX_SMOOTH) / (sylLexTot + AUX_LEX_SMOOTH * count)
                            var rawShift = AUX_LEX_BLEND * ln(pZi / pLex)
                            if (rawShift > 0.0) {
                                if (isPri) {
                                    rawShift = 0.0
                                } else {
                                    val ratioM = lm / AUX_LEX_TAPER_MASS
                                    rawShift /= (1.0 + ratioM * ratioM)
                                }
                            }
                            val shift = rawShift.coerceIn(AUX_LEX_CLAMP_LO, AUX_LEX_CLAMP_HI)
                            var calibrated = maxOf(0f, rc + shift.toFloat())
                            if (lm == 0.0 && funcDom && !isPri) {
                                calibrated = maxOf(calibrated, AUX_LEX_ZERO_FUNC_FLOOR)
                            }
                            cEff[k] = calibrated
                        }

                        if (minPriRawByte <= minNpRawByte && minNpRawByte < Int.MAX_VALUE) {
                            var minNpCeff = Float.POSITIVE_INFINITY
                            var bestPriK = -1
                            var bestPriCeff = Float.POSITIVE_INFINITY
                            for (k in 0 until count) {
                                if (hasPrimary && auxChar[start + k] == primaryChar) {
                                    if (cEff[k] < bestPriCeff) {
                                        bestPriCeff = cEff[k]
                                        bestPriK = k
                                    }
                                } else if (cEff[k] < minNpCeff) {
                                    minNpCeff = cEff[k]
                                }
                            }
                            if (bestPriK >= 0 && bestPriCeff > minNpCeff) {
                                cEff[bestPriK] = minNpCeff
                            }
                        }
                    }
                }

                var maxNonPrimaryWeight = 0.0
                val wAdj = DoubleArray(count)
                for (k in 0 until count) {
                    val e = start + k
                    val adj = exp(-hingedAuxCost(cEff[k]))
                    wAdj[k] = adj
                    if (!(hasPrimary && auxChar[e] == primaryChar)) {
                        if (adj > maxNonPrimaryWeight) maxNonPrimaryWeight = adj
                    }
                }
                var sumAdj = 0.0
                val primaryFloor = maxNonPrimaryWeight * AUX_PRIMARY_MIN_RATIO
                for (k in 0 until count) {
                    val e = start + k
                    var adj = wAdj[k]
                    if (count >= 2 && hasPrimary && auxChar[e] == primaryChar) {
                        val floor = minOf(adj, primaryFloor)
                        adj = maxOf(adj * AUX_PRIMARY_DAMPEN, floor)
                        wAdj[k] = adj
                    }
                    sumAdj += adj
                }
                val targetMass = if (sumRaw < 0.9) sumRaw else 1.0
                for (k in 0 until count) {
                    val e = start + k
                    val effCost = cEff[k]
                    val p = if (sumAdj > 0.0) wAdj[k] / sumAdj * targetMass else 0.0
                    auxScoreCost[e] = if (p > 0.0) {
                        (-ln(p)).toFloat().coerceAtLeast(0f) +
                            maxOf(0f, effCost - AUX_TWO_RARE_THRESHOLD) * AUX_TWO_RARE_SLOPE
                    } else {
                        effCost
                    }
                }

                // Precompute 1-letter aux tables grouped by distinct 1st-aux letter using L2 norm on hinged weights
                val primaryFloor1 = maxNonPrimaryWeight * AUX_FIRST_PRIMARY_MIN_RATIO
                var mask = 0
                var distinctCount = 0
                var sumFirstW1 = 0.0
                var e = start
                while (e < end) {
                    val c = auxFirst[e].toInt()
                    mask = mask or (1 shl c)
                    var maxW1 = 0.0
                    var sumW1Sq = 0.0
                    var bestRaw1 = Float.POSITIVE_INFINITY
                    var bestE = e
                    var bestC = auxScoreCost[e]
                    val runStart = e
                    while (e < end && auxFirst[e].toInt() == c) {
                        val ce = cEff[e - start]
                        if (ce < bestRaw1) bestRaw1 = ce
                        val hw = exp(-hingedAuxCost(ce))
                        val wAdj1 = if (count >= 2 && hasPrimary && auxChar[e] == primaryChar) {
                            val floor1 = minOf(hw, primaryFloor1)
                            maxOf(hw * AUX_FIRST_PRIMARY_DAMPEN, floor1)
                        } else {
                            hw
                        }
                        if (wAdj1 > maxW1) maxW1 = wAdj1
                        sumW1Sq += wAdj1 * wAdj1
                        val sc = auxScoreCost[e]
                        if (sc < bestC) {
                            bestC = sc
                            bestE = e
                        }
                        e++
                    }
                    val w1 = AUX_FIRST_MAX_WEIGHT * maxW1 + AUX_FIRST_L2_WEIGHT * sqrt(sumW1Sq)
                    firstW1Buf[distinctCount] = w1
                    firstBestRaw1Buf[distinctCount] = bestRaw1
                    firstBestBuf[distinctCount] = bestE
                    firstEntryStartBuf[distinctCount] = runStart
                    sumFirstW1 += w1
                    distinctCount++
                }
                auxFirstMask[s] = mask
                for (k in 0 until distinctCount) {
                    val p = if (sumFirstW1 > 0.0) firstW1Buf[k] / sumFirstW1 * targetMass else 0.0
                    val bestE = firstBestBuf[k]
                    val idx = firstTotal++
                    tmpFirstBest[idx] = bestE
                    tmpFirstEntryStart[idx] = firstEntryStartBuf[k]
                    tmpFirstCost[idx] = if (p > 0.0) {
                        val bestRaw1 = firstBestRaw1Buf[k]
                        (-ln(p) * AUX_FIRST_COST_SCALE).toFloat().coerceAtLeast(0f) +
                            maxOf(0f, bestRaw1 - AUX_FIRST_RARE_THRESHOLD) * AUX_FIRST_RARE_SLOPE
                    } else {
                        auxScoreCost[bestE]
                    }
                }
            }
            auxFirstOffset[s + 1] = firstTotal

            var hSize = 0
            if (hasPrimary) {
                tempChars[0] = primaryChar
                tempCosts[0] = 0f
                hSize = 1
            }
            if (count > 0) {
                val packed = IntArray(count) { k ->
                    val e = start + k
                    ((auxCost[e].toInt() and 0xff) shl 16) or e
                }
                Arrays.sort(packed)
                val bestRawAuxCost = auxCost(packed[0] and 0xffff)
                for (p in packed) {
                    val e = p and 0xffff
                    val deltaCost = (auxCost(e) - bestRawAuxCost) * HOMOPHONE_COST_SCALE
                    if (hSize > 0 && deltaCost > MAX_HOMOPHONE_DELTA) break
                    val ch = auxChar[e]
                    var dup = false
                    for (j in 0 until hSize) {
                        if (tempChars[j] == ch) {
                            dup = true
                            break
                        }
                    }
                    if (!dup) {
                        tempChars[hSize] = ch
                        tempCosts[hSize] = deltaCost.coerceAtLeast(0f)
                        hSize++
                        if (hSize == MAX_HOMOPHONES) break
                    }
                }
            }
            if (hSize > 0) {
                homophoneChars[s] = tempChars.copyOf(hSize)
                homophoneCosts[s] = tempCosts.copyOf(hSize)
            }
        }
        auxFirstCost = tmpFirstCost.copyOf(firstTotal)
        auxFirstBest = tmpFirstBest.copyOf(firstTotal)
        auxFirstEntryStart = tmpFirstEntryStart.copyOf(firstTotal)
    }

    /** @return index of the child, or -1 */
    internal fun child(node: Int, letter: Int): Int {
        val mask = childMask[node]
        if (mask ushr letter and 1 == 0) return -1
        return firstChild[node] + Integer.bitCount(mask and ((1 shl letter) - 1))
    }

    /** @return the node two letters after [node], or -1 */
    internal fun syllableNode(first: Int, second: Int, node: Int = 0): Int {
        val middle = child(node, first)
        return if (middle < 0) -1 else child(middle, second)
    }

    /** @return node of the word with these letters, or -1 */
    internal fun find(keys: String): Int {
        var node = 0
        for (letter in keys) {
            node = if (letter in 'a'..'z') child(node, letter - 'a') else -1
            if (node < 0) return -1
        }
        return if (isWord(node)) node else -1
    }

    internal fun isWord(node: Int) = cost[node] != NO_WORD

    /** Cost of the word that ends in [node], in nats. Only meaningful if [isWord] */
    internal fun wordCost(node: Int) = (cost[node].toInt() and 0xff) * costUnit

    /** Lowest cost of the words that start with the letters of [node], in nats */
    internal fun prefixCost(node: Int) = (bestCost[node].toInt() and 0xff) * costUnit

    /** Lowest cost of the words strictly extending [node] (excluding [node] itself), in nats */
    internal fun minChildPrefixCost(node: Int) = (minChildCost[node].toInt() and 0xff) * costUnit

    private fun wordIndex(node: Int): Int {
        var word = wordsBefore[node / BLOCK]
        for (i in node / BLOCK * BLOCK until node) {
            if (cost[i] != NO_WORD) word++
        }
        return word
    }

    private fun wordStart(word: Int): Int {
        var start = textBefore[word / BLOCK]
        for (i in word / BLOCK * BLOCK until word) {
            start += textLength[i].toInt() and 0xff
        }
        return start
    }

    private fun homStart(index: Int): Int {
        var start = homTextBefore[index / BLOCK]
        for (i in index / BLOCK * BLOCK until index) {
            start += homLen[i].toInt() and 0xff
        }
        return start
    }

    /** Most frequent text of the word that ends in [node] */
    internal fun text(node: Int): String {
        val word = wordIndex(node)
        return String(textPool, wordStart(word), textLength[word].toInt() and 0xff)
    }

    /** @return index of a two letter syllable, or -1 */
    internal fun syllable(first: Int, second: Int) = syllableIndex[first * LETTERS + second].toInt()

    internal fun isSyllable(first: Int, second: Int): Boolean = syllable(first, second) >= 0

    /** Added to the cost of a word that starts with syllable [next] when it follows syllable [previous] */
    internal fun bigramCost(previous: Int, next: Int) = bigram[previous * syllableCount + next] * costUnit

    /** @return context (a number for the functions below) of the word that ends in [node], or -1 */
    internal fun context(node: Int) = Arrays.binarySearch(contextNodes, node).coerceAtLeast(-1)

    /** Context of a one syllable word, or -1 */
    internal fun syllableContext(syllable: Int) = syllableContext[syllable]

    /** Context of the longest word at the end of [text], or -1 */
    internal fun contextOfText(text: String): Int {
        for (length in minOf(text.length, MAX_CONTEXT_CHARACTERS) downTo 1) {
            contextOfText[text.substring(text.length - length)]?.let { return it }
        }
        return -1
    }

    /** Added to the cost of a word after [context] that is not in its list */
    internal fun contextCost(context: Int) = contextCost[context] * costUnit

    /** Cost of [context] at the end of what is said, compared with other words */
    internal fun endCost(context: Int) = contextEnd[context] * costUnit

    /** The same for another word after it, whichever it is */
    internal fun moreCost(context: Int) = contextMore[context] * costUnit

    /** Minimum pair cost after [context], capped at <= 0 */
    internal fun minPairCost(context: Int): Float = minPairCost[context]

    /** Added to the cost of the word that ends in [node] after [context], or NaN if it is not in the list */
    internal fun pairCost(context: Int, node: Int): Float {
        val next = Arrays.binarySearch(nextNodes, node)
        if (next < 0) return Float.NaN
        val pair = Arrays.binarySearch(pairNext, pairStart[context], pairStart[context + 1], next.toChar())
        return if (pair < 0) Float.NaN else pairCost[pair] * costUnit
    }

    /** Cost of auxiliary code [entry] (see [auxStart]) in nats, given its syllable */
    internal fun auxCost(entry: Int) = (auxCost[entry].toInt() and 0xff) * costUnit

    /** Reweighted cost of auxiliary code [entry] for decoding, flattening skew and dampening the #1 homophone */
    internal fun auxScoreCost(entry: Int): Float = auxScoreCost[entry]

    internal fun auxText(entry: Int) = auxChar[entry]

    /** Bitmask of distinct 1st auxiliary letters available for [syllable] */
    internal fun auxFirstMask(syllable: Int): Int = auxFirstMask[syllable]

    /** Precomputed reweighted 1-letter auxiliary cost for [letter] under [syllable], or +Infinity if absent */
    internal fun auxFirstCost(syllable: Int, letter: Int): Float {
        val mask = auxFirstMask[syllable]
        if (letter !in 0 until LETTERS || mask ushr letter and 1 == 0) return Float.POSITIVE_INFINITY
        val idx = auxFirstOffset[syllable] + Integer.bitCount(mask and ((1 shl letter) - 1))
        return auxFirstCost[idx]
    }

    /** Best auxiliary entry index (lowest [auxScoreCost]) for 1st aux [letter] under [syllable], or -1 if absent */
    internal fun auxFirstBest(syllable: Int, letter: Int): Int {
        val mask = auxFirstMask[syllable]
        if (letter !in 0 until LETTERS || mask ushr letter and 1 == 0) return -1
        val idx = auxFirstOffset[syllable] + Integer.bitCount(mask and ((1 shl letter) - 1))
        return auxFirstBest[idx]
    }

    /** First auxiliary entry index for 1st aux [first] under [syllable], or -1 if absent */
    internal fun auxFirstRangeStart(syllable: Int, first: Int): Int {
        if (syllable !in 0 until syllableCount || first !in 0 until LETTERS) return -1
        val mask = auxFirstMask[syllable]
        if (mask ushr first and 1 == 0) return -1
        return auxFirstEntryStart[auxFirstOffset[syllable] + Integer.bitCount(mask and ((1 shl first) - 1))]
    }

    /** True if [ch] under [syllable] has an auxiliary code starting with [aux1] (and matching [aux2] if >= 0) */
    internal fun charMatchesAux(syllable: Int, ch: Char, aux1: Int, aux2: Int = -1): Boolean {
        if (syllable !in 0 until syllableCount || aux1 !in 0 until LETTERS || aux2 >= LETTERS) return false
        val mask = auxFirstMask[syllable]
        if (mask ushr aux1 and 1 == 0) return false
        val idx = auxFirstOffset[syllable] + Integer.bitCount(mask and ((1 shl aux1) - 1))
        val end = auxStart[syllable + 1]
        var e = auxFirstEntryStart[idx]
        val b1 = aux1.toByte()
        val b2 = aux2.toByte()
        while (e < end && auxFirst[e] == b1) {
            if (auxChar[e] == ch && (aux2 < 0 || auxSecond[e] == b2)) return true
            e++
        }
        return false
    }

    /**
     * Checks whether the primary text or any v3 secondary homophone of [node] matches the auxiliary code
     * ([aux1], optional [aux2]) at character index [sylIdx] with reading [syllable].
     *
     * @return `0f` if primary text matches; `>= 0f` minimum delta cost if a v3 secondary homophone matches;
     * `-1f` if primary did not match and this model has no v3 homophone table; `Float.NaN` if no dictionary
     * homophone of [node] matches.
     */
    internal fun wordAuxMatchCost(node: Int, sylIdx: Int, syllable: Int, aux1: Int, aux2: Int = -1): Float {
        if (node !in childMask.indices || !isWord(node) || sylIdx < 0) return Float.NaN
        val word = wordIndex(node)
        val pStart = wordStart(word)
        val pLen = textLength[word].toInt() and 0xff
        if (sylIdx < pLen && charMatchesAux(syllable, textPool[pStart + sylIdx], aux1, aux2)) return 0f
        if (!hasWordHomophones) return -1f
        val hit = Arrays.binarySearch(homNode, node)
        if (hit < 0) return Float.NaN
        var lo = hit
        while (lo > 0 && homNode[lo - 1] == node) lo--
        var hi = hit + 1
        while (hi < homNode.size && homNode[hi] == node) hi++
        var hStart = homStart(lo)
        var minDelta = Float.NaN
        for (h in lo until hi) {
            val hLen = homLen[h].toInt() and 0xff
            if (sylIdx < hLen && charMatchesAux(syllable, homText[hStart + sylIdx], aux1, aux2)) {
                val delta = (homDelta[h].toInt() and 0xff) * costUnit
                if (minDelta.isNaN() || delta < minDelta) minDelta = delta
            }
            hStart += hLen
        }
        return minDelta
    }

    /**
     * Returns the best-matching dictionary word text for [node] whose character at [sylIdx] (reading [syllable])
     * matches auxiliary code ([aux1], optional [aux2]): primary text if it matches, else lowest-delta v3
     * secondary homophone, or `null` if none matches.
     */
    internal fun wordAuxText(node: Int, sylIdx: Int, syllable: Int, aux1: Int, aux2: Int = -1): String? {
        if (node !in childMask.indices || !isWord(node) || sylIdx < 0) return null
        val word = wordIndex(node)
        val pStart = wordStart(word)
        val pLen = textLength[word].toInt() and 0xff
        if (sylIdx < pLen && charMatchesAux(syllable, textPool[pStart + sylIdx], aux1, aux2)) {
            return String(textPool, pStart, pLen)
        }
        if (!hasWordHomophones) return null
        val hit = Arrays.binarySearch(homNode, node)
        if (hit < 0) return null
        var lo = hit
        while (lo > 0 && homNode[lo - 1] == node) lo--
        var hi = hit + 1
        while (hi < homNode.size && homNode[hi] == node) hi++
        var hStart = homStart(lo)
        var bestStart = -1
        var bestLen = 0
        var bestDelta = Int.MAX_VALUE
        for (h in lo until hi) {
            val hLen = homLen[h].toInt() and 0xff
            if (sylIdx < hLen && charMatchesAux(syllable, homText[hStart + sylIdx], aux1, aux2)) {
                val delta = homDelta[h].toInt() and 0xff
                if (delta < bestDelta) {
                    bestDelta = delta
                    bestStart = hStart
                    bestLen = hLen
                }
            }
            hStart += hLen
        }
        return if (bestStart >= 0) String(homText, bestStart, bestLen) else null
    }

    /**
     * Bitmask of 1st auxiliary letters under [syllable] matching the primary text or any v3 secondary homophone
     * of [node] at character index [sylIdx]. Returns [auxFirstMask] when the model has no v3 homophone table.
     */
    internal fun wordAuxFirstMask(node: Int, sylIdx: Int, syllable: Int): Int {
        if (node !in childMask.indices || !isWord(node) || sylIdx < 0 || syllable !in 0 until syllableCount) return 0
        if (!hasWordHomophones) return auxFirstMask[syllable]
        val start = auxStart[syllable]
        val end = auxStart[syllable + 1]
        if (start == end) return 0
        val word = wordIndex(node)
        val pStart = wordStart(word)
        val pLen = textLength[word].toInt() and 0xff
        val hit = Arrays.binarySearch(homNode, node)
        if (hit < 0) {
            if (sylIdx >= pLen) return 0
            val primaryChar = textPool[pStart + sylIdx]
            var resultMask = 0
            for (e in start until end) {
                if (auxChar[e] == primaryChar) {
                    resultMask = resultMask or (1 shl auxFirst[e].toInt())
                }
            }
            return resultMask
        }
        var lo = hit
        while (lo > 0 && homNode[lo - 1] == node) lo--
        var hi = hit + 1
        while (hi < homNode.size && homNode[hi] == node) hi++
        val chars = CharArray((hi - lo) + 1)
        var charCount = 0
        if (sylIdx < pLen) chars[charCount++] = textPool[pStart + sylIdx]
        var hStart = homStart(lo)
        for (h in lo until hi) {
            val hLen = homLen[h].toInt() and 0xff
            if (sylIdx < hLen) {
                val ch = homText[hStart + sylIdx]
                var dup = false
                for (j in 0 until charCount) {
                    if (chars[j] == ch) {
                        dup = true
                        break
                    }
                }
                if (!dup) chars[charCount++] = ch
            }
            hStart += hLen
        }
        if (charCount == 0) return 0
        if (charCount == 1) {
            val only = chars[0]
            var resultMask = 0
            for (e in start until end) {
                if (auxChar[e] == only) {
                    resultMask = resultMask or (1 shl auxFirst[e].toInt())
                }
            }
            return resultMask
        }
        var resultMask = 0
        for (e in start until end) {
            val ch = auxChar[e]
            for (j in 0 until charCount) {
                if (ch == chars[j]) {
                    resultMask = resultMask or (1 shl auxFirst[e].toInt())
                    break
                }
            }
        }
        return resultMask
    }

    /**
     * Bitmask of 1st auxiliary letters under [syllable] matching at least one proper descendant word of [node]
     * (excluding [node] itself) at character index [sylIdx]. Returns [auxFirstMask] when the model has no v3
     * homophone table or when the bounded DFS for [sylIdx] >= 1 exceeds [IN_WORD_DFS_LIMIT].
     */
    internal fun inWordAuxFirstMask(node: Int, sylIdx: Int, syllable: Int): Int {
        if (node !in childMask.indices || sylIdx < 0 || syllable !in 0 until syllableCount) return 0
        val allMask = auxFirstMask[syllable]
        if (!hasWordHomophones) return allMask
        if (allMask == 0) return 0
        if (sylIdx == 0) {
            val useCache = node == syllableNodes[syllable]
            if (useCache) {
                val cached = syl0InWordAuxMask[syllable]
                if (cached >= 0) return cached
            }
            var mask = 0
            val rootChildCount = Integer.bitCount(childMask[node])
            if (rootChildCount > 0) {
                var stack = IntArray(maxOf(64, rootChildCount))
                var top = 0
                val fc = firstChild[node]
                for (c in fc until fc + rootChildCount) {
                    stack[top++] = c
                }
                while (top > 0) {
                    val d = stack[--top]
                    if (isWord(d)) {
                        mask = mask or wordAuxFirstMask(d, 0, syllable)
                        if (mask == allMask) break
                    }
                    val cc = Integer.bitCount(childMask[d])
                    if (cc > 0) {
                        if (top + cc > stack.size) {
                            stack = stack.copyOf(maxOf(stack.size * 2, top + cc))
                        }
                        val dfc = firstChild[d]
                        for (c in dfc until dfc + cc) {
                            stack[top++] = c
                        }
                    }
                }
            }
            if (useCache) syl0InWordAuxMask[syllable] = mask
            return mask
        }
        val rootChildCount = Integer.bitCount(childMask[node])
        if (rootChildCount == 0) return 0
        if (rootChildCount > IN_WORD_DFS_LIMIT) return allMask
        val stack = IntArray(IN_WORD_DFS_LIMIT)
        var top = 0
        val fc = firstChild[node]
        for (c in fc until fc + rootChildCount) {
            stack[top++] = c
        }
        var visited = 0
        var mask = 0
        while (top > 0) {
            if (++visited > IN_WORD_DFS_LIMIT) return allMask
            val d = stack[--top]
            if (isWord(d)) {
                mask = mask or wordAuxFirstMask(d, sylIdx, syllable)
                if (mask == allMask) return allMask
            }
            val cc = Integer.bitCount(childMask[d])
            if (cc > 0) {
                if (top + cc > stack.size || visited + top + cc > IN_WORD_DFS_LIMIT) return allMask
                val dfc = firstChild[d]
                for (c in dfc until dfc + cc) {
                    stack[top++] = c
                }
            }
        }
        return mask
    }

    /** Top homophone characters for [syllable], starting with the primary character when present */
    internal fun topHomophones(syllable: Int): CharArray = homophoneChars[syllable]

    /** Relative prior cost penalties (>= 0) corresponding to [topHomophones] */
    internal fun topHomophoneCosts(syllable: Int): FloatArray = homophoneCosts[syllable]

    /**
     * Context ID (`0 until contextCount`, or `-1` if none) for the 1-character word of the best
     * (lowest calibrated cost) auxiliary entry under [syllable] matching [first] (and [second] if `>= 0`).
     */
    internal fun auxEntryContext(syllable: Int, first: Int, second: Int = -1): Int {
        val e = bestAuxEntry(syllable, first, second)
        return if (e >= 0) auxEntryCtx[e] else -1
    }

    /**
     * True iff the best auxiliary entry under [syllable] matching [first] (and [second] if `>= 0`)
     * has the same character as the primary 1-character word of [syllable].
     */
    internal fun isPrimaryAuxEntry(syllable: Int, first: Int, second: Int = -1): Boolean {
        val e = bestAuxEntry(syllable, first, second)
        return e >= 0 && syllableHasPrimary[syllable] && auxChar[e] == syllablePrimaryChar[syllable]
    }

    private fun bestAuxEntry(syllable: Int, first: Int, second: Int): Int {
        if (syllable !in 0 until syllableCount || first !in 0 until LETTERS || second < -1 || second >= LETTERS) {
            return -1
        }
        if (second < 0) return auxFirstBest(syllable, first)
        val start = auxFirstRangeStart(syllable, first)
        if (start < 0) return -1
        val end = auxStart[syllable + 1]
        val b1 = first.toByte()
        val b2 = second.toByte()
        var bestE = -1
        var bestC = Float.POSITIVE_INFINITY
        var e = start
        while (e < end && auxFirst[e] == b1) {
            if (auxSecond[e] == b2) {
                val c = auxScoreCost[e]
                if (bestE < 0 || c < bestC) {
                    bestC = c
                    bestE = e
                }
            }
            e++
        }
        return bestE
    }

    /**
     * Zero-String-alloc lexical compound lookup in the Wanxiang trie and v3 secondary homophones
     * across suffix lengths `1..2` of [prevText] concatenated with [nextWord] (total length `2..4` chars).
     *
     * @return minimum compound word cost in nats, or [Float.NaN] if no lexical compound exists.
     */
    internal fun findCompoundCost(prevText: String, nextWord: String): Float {
        if (prevText.isEmpty() || nextWord.isEmpty() || nextWord.length > 3 || charSylPacked.isEmpty()) {
            return Float.NaN
        }
        var best = Float.NaN
        val maxPLen = minOf(2, prevText.length, MAX_COMPOUND_CHARS - nextWord.length)
        for (pLen in maxPLen downTo 1) {
            val totalChars = pLen + nextWord.length
            val pStart = prevText.length - pLen
            best = searchCompound(prevText, pStart, pLen, nextWord, totalChars, 0, 0, best)
        }
        return best
    }

    private fun lookupCharSyllables(ch: Char): Long {
        if (charSylPacked.isEmpty()) return 0L
        val mask = charSylPacked.size - 1
        var slot = charHash(ch, mask)
        while (true) {
            val packed = charSylPacked[slot]
            if (packed == 0L) return 0L
            if (charSylKeys[slot] == ch) return packed
            slot = (slot + 1) and mask
        }
    }

    private fun searchCompound(
        prevText: String,
        pStart: Int,
        pLen: Int,
        nextWord: String,
        totalChars: Int,
        idx: Int,
        node: Int,
        bestSoFar: Float
    ): Float {
        var best = bestSoFar
        if (idx == totalChars) {
            if (!isWord(node)) return best
            val wCost = wordCost(node)
            if (!best.isNaN() && wCost >= best) return best
            val wIdx = wordIndex(node)
            val tLen = textLength[wIdx].toInt() and 0xff
            if (tLen == totalChars && matchesCompound(textPool, wordStart(wIdx), prevText, pStart, pLen, nextWord)) {
                return wCost
            }
            if (hasWordHomophones) {
                val hit = Arrays.binarySearch(homNode, node)
                if (hit >= 0) {
                    var lo = hit
                    while (lo > 0 && homNode[lo - 1] == node) lo--
                    var hi = hit + 1
                    while (hi < homNode.size && homNode[hi] == node) hi++
                    var hPos = homStart(lo)
                    for (h in lo until hi) {
                        val hLen = homLen[h].toInt() and 0xff
                        if (hLen == totalChars) {
                            val hCost = wCost + (homDelta[h].toInt() and 0xff) * costUnit
                            if ((best.isNaN() || hCost < best) &&
                                matchesCompound(homText, hPos, prevText, pStart, pLen, nextWord)
                            ) {
                                best = hCost
                            }
                        }
                        hPos += hLen
                    }
                }
            }
            return best
        }
        if (!best.isNaN() && minChildPrefixCost(node) >= best) return best
        val ch = if (idx < pLen) prevText[pStart + idx] else nextWord[idx - pLen]
        val packed = lookupCharSyllables(ch)
        if (packed == 0L) return best
        val count = (packed ushr 60).toInt()
        for (k in 0 until count) {
            val syl = ((packed ushr (10 * k)) and 0x3ffL).toInt()
            val code = syllableCodes[syl]
            val nextNode = syllableNode(code / LETTERS, code % LETTERS, node)
            if (nextNode >= 0) {
                best = searchCompound(prevText, pStart, pLen, nextWord, totalChars, idx + 1, nextNode, best)
            }
        }
        return best
    }

    private fun matchesCompound(
        pool: CharArray,
        poolStart: Int,
        prevText: String,
        pStart: Int,
        pLen: Int,
        nextWord: String
    ): Boolean {
        for (i in 0 until pLen) {
            if (pool[poolStart + i] != prevText[pStart + i]) return false
        }
        for (i in nextWord.indices) {
            if (pool[poolStart + pLen + i] != nextWord[i]) return false
        }
        return true
    }

    companion object {
        internal const val LETTERS = 26

        /** second letter of an auxiliary code that has only one */
        internal const val NO_LETTER: Byte = -1

        private const val MAGIC = 0x31444C47 // "GLD1"
        private const val VERSION = 3
        private const val HEADER_SIZE = 64
        private const val NO_WORD: Byte = -1

        private const val MAX_CONTEXT_CHARACTERS = 4
        private const val MAX_COMPOUND_CHARS = 4
        private const val CHAR_SYL_TABLE_SIZE = 16384
        private const val MAX_PACKED_SYLLABLES_PER_CHAR = 6
        private const val COMPOUND_POLYPHONE_MAX_COST = 10.5f

        private const val LEXICON_CALIBRATION_MIN_WORDS = 10_000
        private const val AUX_LEX_SMOOTH = 5e-7
        private const val AUX_LEX_BLEND = 0.38
        private const val AUX_LEX_CLAMP_LO = -0.38
        private const val AUX_LEX_CLAMP_HI = 0.85
        private const val AUX_LEX_TAPER_MASS = 2e-5
        private const val AUX_LEX_FUNC_DOM_SHARE = 0.82
        private const val AUX_LEX_ZERO_FUNC_FLOOR = 5.05f

        private const val AUX_HINGE_THRESHOLD = 3.75f
        private const val AUX_HINGE_LOW_SLOPE = 0.88
        private const val AUX_HINGE_HIGH_SLOPE = 1.30
        private const val AUX_PRIMARY_DAMPEN = 0.78
        private const val AUX_PRIMARY_MIN_RATIO = 0.95
        private const val AUX_TWO_RARE_THRESHOLD = 4.30f
        private const val AUX_TWO_RARE_SLOPE = 0.75f
        private const val AUX_FIRST_PRIMARY_DAMPEN = 0.65
        private const val AUX_FIRST_PRIMARY_MIN_RATIO = 0.90
        private const val AUX_FIRST_MAX_WEIGHT = 0.82
        private const val AUX_FIRST_L2_WEIGHT = 0.18
        private const val AUX_FIRST_COST_SCALE = 0.92
        private const val AUX_FIRST_RARE_THRESHOLD = 3.95f
        private const val AUX_FIRST_RARE_SLOPE = 1.10f
        private const val IN_WORD_DFS_LIMIT = 32
        private const val MAX_HOMOPHONES = 5
        private const val HOMOPHONE_COST_SCALE = 1.4f
        private const val MAX_HOMOPHONE_DELTA = 3.0f
        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_CHARS = CharArray(0)
        private val EMPTY_INTS = IntArray(0)
        private val EMPTY_FLOATS = FloatArray(0)
        private val EMPTY_DOUBLES = DoubleArray(0)

        private fun hingedAuxCost(c: Float): Double =
            if (c <= AUX_HINGE_THRESHOLD) {
                AUX_HINGE_LOW_SLOPE * c.toDouble()
            } else {
                AUX_HINGE_LOW_SLOPE * AUX_HINGE_THRESHOLD + AUX_HINGE_HIGH_SLOPE * (c - AUX_HINGE_THRESHOLD).toDouble()
            }

        private fun charHash(ch: Char, mask: Int): Int {
            val h = ch.code * -0x61c88647
            return (h xor (h ushr 16)) and mask
        }

        private fun sylCharHash(key: Int, mask: Int): Int {
            val h = key * -0x61c88647
            return (h xor (h ushr 16)) and mask
        }

        private fun nextPowerOfTwo(v: Int): Int {
            val highest = Integer.highestOneBit((v - 1).coerceAtLeast(1))
            return highest shl 1
        }

        /** Distance of the entries in the tables that find the text of a word */
        private const val BLOCK = 64

        // far more than a phone should load, only there to recognize a corrupt header
        private const val MAX_NODES = 1 shl 22
        private const val MAX_TEXT = 1 shl 24
        private const val MAX_PAIRS = 1 shl 22
        private const val MAX_WORD_HOMOPHONES = 1 shl 20

        /**
         * Reads a model, [input] is not closed.
         * @throws IOException if the data is truncated or not a valid model
         */
        @Throws(IOException::class)
        fun load(input: InputStream): GlideModel {
            val header = ByteBuffer.wrap(readUpTo(input, HEADER_SIZE)).order(ByteOrder.LITTLE_ENDIAN)
            try {
                check(header.limit() == HEADER_SIZE) { "header is truncated" }
                check(header.getInt() == MAGIC) { "wrong magic number" }
                val version = header.getInt()
                // version 1 has zeros for pairs; versions 1 and 2 have zeros for word homophones
                check(version in 1..VERSION) { "version $version is not supported" }
                val nodes = header.count("nodes", 1..MAX_NODES)
                val words = header.count("words", 0..nodes)
                val text = header.count("characters", 0..MAX_TEXT)
                val syllables = header.count("syllables", 0..LETTERS * LETTERS)
                val aux = header.count("auxiliary codes", 0..0xffff)
                val costUnit = header.getFloat()
                check(costUnit > 0f && costUnit <= 1f) { "bad cost unit $costUnit" }
                val contexts = header.count("words before others", 0..words)
                val nextWords = header.count("words after others", 0..minOf(words, 0xffff))
                val pairs = header.count("word pairs", 0..MAX_PAIRS)
                val homophones = header.count("word homophones", 0..MAX_WORD_HOMOPHONES)
                val homText = header.count("word homophone characters", 0..MAX_TEXT)
                if (version < 3) {
                    check(homophones == 0 && homText == 0) { "word homophones require version 3" }
                }
                val pairStarts = if (contexts == 0) 0 else contexts + 1

                val size = 5 * nodes + words + 2 * text +
                        2 * syllables + syllables * syllables + 2 * (syllables + 1) + 5 * aux +
                        7 * contexts + 4 * pairStarts + 4 * nextWords + 3 * pairs +
                        6 * homophones + 2 * homText
                val body = ByteBuffer.wrap(readUpTo(input, size)).order(ByteOrder.LITTLE_ENDIAN)
                check(body.limit() == size) { "${body.limit()} bytes of data instead of $size" }
                // arguments are evaluated in the order of the sections in the file
                return GlideModel(
                    costUnit,
                    childMask = body.ints(nodes),
                    cost = body.bytes(nodes),
                    textLength = body.bytes(words),
                    textPool = body.chars(text),
                    syllableCodes = body.shorts(syllables),
                    bigram = body.bytes(syllables * syllables),
                    auxStart = body.shorts(syllables + 1),
                    auxFirst = body.bytes(aux),
                    auxSecond = body.bytes(aux),
                    auxCost = body.bytes(aux),
                    auxChar = body.chars(aux),
                    contextNodes = body.ints(contexts),
                    contextCost = body.bytes(contexts),
                    contextEnd = body.bytes(contexts),
                    contextMore = body.bytes(contexts),
                    pairStart = body.ints(pairStarts),
                    nextNodes = body.ints(nextWords),
                    pairNext = body.chars(pairs),
                    pairCost = body.bytes(pairs),
                    homNode = body.ints(homophones),
                    homDelta = body.bytes(homophones),
                    homLen = body.bytes(homophones),
                    homText = body.chars(homText)
                )
            } catch (e: IllegalStateException) {
                throw IOException("Not a valid glide typing model: ${e.message}", e)
            }
        }

        private fun isAscending(values: IntArray) = (1 until values.size).all { values[it - 1] < values[it] }

        private fun ByteBuffer.count(name: String, range: IntRange): Int {
            val value = getInt()
            check(value in range) { "bad number of $name: ${value.toUInt()}" }
            return value
        }

        private fun ByteBuffer.bytes(count: Int) = ByteArray(count).also { get(it) }

        private fun ByteBuffer.shorts(count: Int) = IntArray(count) { getShort().toInt() and 0xffff }

        private fun ByteBuffer.ints(count: Int): IntArray {
            val result = IntArray(count)
            asIntBuffer().get(result)
            position(position() + 4 * count)
            return result
        }

        private fun ByteBuffer.chars(count: Int): CharArray {
            val result = CharArray(count)
            asCharBuffer().get(result)
            position(position() + 2 * count)
            return result
        }

        /** Memory use depends on the data that is really there, not on [size] */
        private fun readUpTo(input: InputStream, size: Int): ByteArray {
            val output = ByteArrayOutputStream(minOf(size, 1 shl 16))
            val buffer = ByteArray(1 shl 16)
            while (output.size() < size) {
                val read = input.read(buffer, 0, minOf(buffer.size, size - output.size()))
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }
}
