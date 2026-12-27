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

/**
 * Language data for [GlideDecoder]: a letter trie with word costs, costs of neighbouring syllables, and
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
    private val auxChar: CharArray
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

        check(auxStart[0] == 0 && auxStart[syllableCount] == auxFirst.size) { "bad range of auxiliary codes" }
        for (i in 0 until syllableCount) {
            check(auxStart[i] <= auxStart[i + 1]) { "bad range of auxiliary codes" }
        }
        for (i in auxFirst.indices) {
            check(auxFirst[i] in 0 until LETTERS && (auxSecond[i] == NO_LETTER || auxSecond[i] in 0 until LETTERS)) {
                "auxiliary code $i is not made of letters"
            }
        }
    }

    /** @return index of the child, or -1 */
    internal fun child(node: Int, letter: Int): Int {
        val mask = childMask[node]
        if (mask ushr letter and 1 == 0) return -1
        return firstChild[node] + Integer.bitCount(mask and ((1 shl letter) - 1))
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

    /** Added to the cost of a word that starts with syllable [next] when it follows syllable [previous] */
    internal fun bigramCost(previous: Int, next: Int) = bigram[previous * syllableCount + next] * costUnit

    /** Cost of auxiliary code [entry] (see [auxStart]) in nats, given its syllable */
    internal fun auxCost(entry: Int) = (auxCost[entry].toInt() and 0xff) * costUnit

    internal fun auxText(entry: Int) = auxChar[entry]

    companion object {
        internal const val LETTERS = 26

        /** second letter of an auxiliary code that has only one */
        internal const val NO_LETTER: Byte = -1

        private const val MAGIC = 0x31444C47 // "GLD1"
        private const val VERSION = 1
        private const val HEADER_SIZE = 64
        private const val NO_WORD: Byte = -1

        /** Distance of the entries in the tables that find the text of a word */
        private const val BLOCK = 64

        // far more than a phone should load, only there to recognize a corrupt header
        private const val MAX_NODES = 1 shl 22
        private const val MAX_TEXT = 1 shl 24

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
                check(version == VERSION) { "version $version is not supported" }
                val nodes = header.count("nodes", 1..MAX_NODES)
                val words = header.count("words", 0..nodes)
                val text = header.count("characters", 0..MAX_TEXT)
                val syllables = header.count("syllables", 0..LETTERS * LETTERS)
                val aux = header.count("auxiliary codes", 0..0xffff)
                val costUnit = header.getFloat()
                check(costUnit > 0f && costUnit <= 1f) { "bad cost unit $costUnit" }

                val size = 5 * nodes + words + 2 * text +
                        2 * syllables + syllables * syllables + 2 * (syllables + 1) + 5 * aux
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
                    auxChar = body.chars(aux)
                )
            } catch (e: IllegalStateException) {
                throw IOException("Not a valid glide typing model: ${e.message}", e)
            }
        }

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
