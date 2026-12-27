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
import kotlin.math.pow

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
    syllableCodes: IntArray,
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
    private val pairCost: ByteArray
) {
    /** Children of a node are consecutive and ordered by letter, this is the index of the first one */
    internal val firstChild = IntArray(childMask.size)

    /** Lowest word cost in the subtree of a node, the node itself included */
    private val bestCost = ByteArray(childMask.size)

    /** Number of words before every [BLOCK]th node, and text length before every [BLOCK]th word */
    private val wordsBefore: IntArray
    private val textBefore: IntArray

    private val syllableCount = syllableCodes.size
    private val syllableIndex = ShortArray(LETTERS * LETTERS) { -1 }

    /** Context of each syllable, or -1 */
    private val syllableContext = IntArray(syllableCodes.size) { -1 }
    private val contextOfText = HashMap<String, Int>(2 * contextNodes.size)
    private val charToSyllableContext = HashMap<Char, Int>()

    /** Minimum pair cost (capped at <= 0) for each context */
    private val minPairCost = FloatArray(contextNodes.size)

    /** Reweighted auxiliary code costs that flatten frequency skew and dampen the #1 homophone */
    private val auxScoreCost = FloatArray(auxCost.size)

    /** Top-K homophone characters and their relative prior penalties per syllable */
    private val homophoneChars = Array(syllableCodes.size) { EMPTY_CHARS }
    private val homophoneCosts = Array(syllableCodes.size) { EMPTY_FLOATS }

    val nodeCount get() = childMask.size
    val wordCount get() = textLength.size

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
            var best = cost[i].toInt() and 0xff
            for (child in firstChild[i] until firstChild[i] + Integer.bitCount(childMask[i])) {
                best = minOf(best, bestCost[child].toInt() and 0xff)
            }
            bestCost[i] = best.toByte()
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

        for (i in syllableCodes.indices) {
            val code = syllableCodes[i]
            check(code < syllableIndex.size && (i == 0 || code > syllableCodes[i - 1])) { "bad syllable $code" }
            syllableIndex[code] = i.toShort()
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
                val node = syllableNode(syllableCodes[i] / LETTERS, syllableCodes[i] % LETTERS)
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

        val bestCharCost = if (contextNodes.isNotEmpty()) HashMap<Char, Int>() else null
        val tempChars = CharArray(MAX_HOMOPHONES)
        val tempCosts = FloatArray(MAX_HOMOPHONES)
        for (s in 0 until syllableCount) {
            val code = syllableCodes[s]
            val node = syllableNode(code / LETTERS, code % LETTERS)
            val primaryChar = if (node >= 0 && isWord(node)) {
                val t = text(node)
                if (t.length == 1) t[0] else '\u0000'
            } else {
                '\u0000'
            }

            val start = auxStart[s]
            val end = auxStart[s + 1]
            val count = end - start

            if (count > 0) {
                var sumRaw = 0.0
                var maxNonPrimaryWeight = 0.0
                val wAdj = DoubleArray(count)
                for (k in 0 until count) {
                    val e = start + k
                    val w = exp(-auxCost(e).toDouble())
                    sumRaw += w
                    val adj = w.pow(AUX_FLATTEN_POWER)
                    wAdj[k] = adj
                    if (auxChar[e] != primaryChar && adj > maxNonPrimaryWeight) {
                        maxNonPrimaryWeight = adj
                    }
                }
                var sumAdj = 0.0
                val primaryFloor = maxNonPrimaryWeight * AUX_PRIMARY_MIN_RATIO
                for (k in 0 until count) {
                    val e = start + k
                    var adj = wAdj[k]
                    if (count >= 2 && auxChar[e] == primaryChar) {
                        val floor = minOf(adj, primaryFloor)
                        adj = maxOf(adj * AUX_PRIMARY_DAMPEN, floor)
                        wAdj[k] = adj
                    }
                    sumAdj += adj
                }
                val targetMass = if (sumRaw < 0.9) sumRaw else 1.0
                for (k in 0 until count) {
                    val e = start + k
                    val p = if (sumAdj > 0.0) wAdj[k] / sumAdj * targetMass else 0.0
                    auxScoreCost[e] = if (p > 0.0) (-ln(p)).toFloat().coerceAtLeast(0f) else auxCost(e)
                }
            }

            var hSize = 0
            if (primaryChar != '\u0000') {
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

            if (bestCharCost != null) {
                val ctx = syllableContext[s]
                if (ctx >= 0) {
                    for (e in start until end) {
                        val ch = auxChar[e]
                        val c = auxCost[e].toInt() and 0xff
                        val old = bestCharCost[ch]
                        if (old == null || c < old) {
                            bestCharCost[ch] = c
                            charToSyllableContext[ch] = ctx
                        }
                    }
                }
            }
        }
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

    /** Most frequent text of the word that ends in [node] */
    internal fun text(node: Int): String {
        var word = wordsBefore[node / BLOCK]
        for (i in node / BLOCK * BLOCK until node) {
            if (cost[i] != NO_WORD) word++
        }
        var start = textBefore[word / BLOCK]
        for (i in word / BLOCK * BLOCK until word) {
            start += textLength[i].toInt() and 0xff
        }
        return String(textPool, start, textLength[word].toInt() and 0xff)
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
        if (text.isNotEmpty()) {
            charToSyllableContext[text.last()]?.let { return it }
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

    /** Top homophone characters for [syllable], starting with the primary character when present */
    internal fun topHomophones(syllable: Int): CharArray = homophoneChars[syllable]

    /** Relative prior cost penalties (>= 0) corresponding to [topHomophones] */
    internal fun topHomophoneCosts(syllable: Int): FloatArray = homophoneCosts[syllable]

    companion object {
        internal const val LETTERS = 26

        /** second letter of an auxiliary code that has only one */
        internal const val NO_LETTER: Byte = -1

        private const val MAGIC = 0x31444C47 // "GLD1"
        private const val VERSION = 2
        private const val HEADER_SIZE = 64
        private const val NO_WORD: Byte = -1

        private const val MAX_CONTEXT_CHARACTERS = 4

        private const val AUX_FLATTEN_POWER = 0.75
        private const val AUX_PRIMARY_DAMPEN = 0.55
        private const val AUX_PRIMARY_MIN_RATIO = 0.85
        private const val MAX_HOMOPHONES = 5
        private const val HOMOPHONE_COST_SCALE = 1.4f
        private const val MAX_HOMOPHONE_DELTA = 3.0f
        private val EMPTY_CHARS = CharArray(0)
        private val EMPTY_FLOATS = FloatArray(0)

        /** Distance of the entries in the tables that find the text of a word */
        private const val BLOCK = 64

        // far more than a phone should load, only there to recognize a corrupt header
        private const val MAX_NODES = 1 shl 22
        private const val MAX_TEXT = 1 shl 24
        private const val MAX_PAIRS = 1 shl 22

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
                // version 1 has zeros where the numbers of word pairs are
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
                val pairStarts = if (contexts == 0) 0 else contexts + 1

                val size = 5 * nodes + words + 2 * text +
                        2 * syllables + syllables * syllables + 2 * (syllables + 1) + 5 * aux +
                        7 * contexts + 4 * pairStarts + 4 * nextWords + 3 * pairs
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
                    pairCost = body.bytes(pairs)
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
