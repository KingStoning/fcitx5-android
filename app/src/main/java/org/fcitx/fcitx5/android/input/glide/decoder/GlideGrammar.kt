/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The grammar model of Rime (librime-octagram, `*.gram`) that the user has installed for the schema.
 * Tells how well a word follows the text before it.
 *
 * The file is a header and a double array trie: strings of a few characters with the ln of their weight.
 * It comes from outside of the app, so every index is checked. Not thread safe.
 */
class GlideGrammar private constructor(
    private val data: ByteBuffer,
    /** Position of the trie in [data], and number of its 32 bit units */
    private val start: Int,
    private val size: Int
) {
    private val contextBytes = ByteArray(MAX_CHARACTERS * MAX_CHARACTER_BYTES)
    private val wordBytes = ByteArray(MAX_CHARACTERS * MAX_CHARACTER_BYTES)

    /** Start of each character of the context */
    private val contextStart = IntArray(MAX_CHARACTERS)

    /** End byte offset in [wordBytes] after each encoded character of the queried word */
    private val wordCharEnd = IntArray(MAX_WORD_CHARS)

    /** Cached trie node and character length for each context suffix in [prepareContext] */
    private val cachedContextNode = IntArray(MAX_CONTEXT_CHARS)
    private val cachedContextChars = IntArray(MAX_CONTEXT_CHARS)
    private var cachedContextCount = 0

    /** Separate scratch buffers for [endWeight] and [exactWeight] so they never disturb prepared context state */
    private val endBytes = ByteArray(MAX_GRAM_CHARS * MAX_CHARACTER_BYTES)
    private val endStart = IntArray(MAX_EOS_CHARS)

    /** Results of the latest [query] or [queryPrepared] call */
    internal var lastWeight: Float = 0f
        private set
    internal var lastLength: Int = 0
        private set
    internal var lastFullMatch: Boolean = false
        private set

    /**
     * @return ln of the weight of the best known combination of some last characters of [context] and
     * some first characters of [word], 0 if there is none
     */
    fun weight(context: String, word: String): Float {
        var from = context.length
        var characters = 0
        while (from > 0 && characters < MAX_CHARACTERS) {
            from = context.offsetByCodePoints(from, -1)
            characters++
        }
        var contextEnd = 0
        for (i in 0 until characters) {
            val character = context.codePointAt(from)
            contextStart[i] = contextEnd
            contextEnd = encode(character, contextBytes, contextEnd)
            from += Character.charCount(character)
        }
        var wordEnd = 0
        var next = 0
        var count = 0
        while (next < word.length && count < MAX_CHARACTERS) {
            val character = word.codePointAt(next)
            wordEnd = encode(character, wordBytes, wordEnd)
            next += Character.charCount(character)
            count++
        }
        var best = 0
        for (i in 0 until characters) {
            var node = 0
            var position = contextStart[i]
            while (position < contextEnd && node >= 0) node = child(node, contextBytes[position++])
            position = 0
            while (position < wordEnd && node >= 0) {
                node = child(node, wordBytes[position++])
                if (node >= 0) best = maxOf(best, value(node))
            }
        }
        return best / VALUE_SCALE
    }

    /**
     * Walks the trie once for each suffix of the last [MAX_CONTEXT_CHARS] code points of [context]
     * so repeated [queryPrepared] calls share the context prefix traversal.
     */
    internal fun prepareContext(context: String) {
        var from = context.length
        var count = 0
        while (from > 0 && count < MAX_CONTEXT_CHARS) {
            from = context.offsetByCodePoints(from, -1)
            count++
        }
        var contextEnd = 0
        for (i in 0 until count) {
            val character = context.codePointAt(from)
            contextStart[i] = contextEnd
            contextEnd = encode(character, contextBytes, contextEnd)
            from += Character.charCount(character)
        }
        cachedContextCount = count
        for (i in 0 until count) {
            var node = 0
            var pos = contextStart[i]
            while (pos < contextEnd && node >= 0) {
                node = child(node, contextBytes[pos++])
            }
            cachedContextNode[i] = node
            cachedContextChars[i] = count - i
        }
    }

    /**
     * Queries [word] against the context prepared by [prepareContext], preferring full-word matches
     * and checking trie values strictly at character boundaries.
     */
    internal fun queryPrepared(word: String): Float {
        lastWeight = 0f
        lastLength = 0
        lastFullMatch = false
        if (cachedContextCount == 0 || word.isEmpty()) return 0f

        var wordEnd = 0
        var next = 0
        var wordChars = 0
        while (next < word.length && wordChars < MAX_WORD_CHARS) {
            val character = word.codePointAt(next)
            wordEnd = encode(character, wordBytes, wordEnd)
            wordCharEnd[wordChars++] = wordEnd
            next += Character.charCount(character)
        }
        if (wordChars == 0) return 0f
        val isWholeWord = next == word.length

        var found = false
        var bestSurplus = Float.NEGATIVE_INFINITY
        var bestLen = 0
        var bestWeight = 0f

        // Pass 1: full word matches only (no partial-word leakage)
        if (isWholeWord) {
            for (i in 0 until cachedContextCount) {
                var node = cachedContextNode[i]
                if (node < 0) continue
                val totalLen = cachedContextChars[i] + wordChars
                if (totalLen > MAX_GRAM_CHARS) continue
                var pos = 0
                while (pos < wordEnd && node >= 0) {
                    node = child(node, wordBytes[pos++])
                }
                if (node >= 0) {
                    val raw = value(node)
                    if (raw > 0) {
                        val w = raw / VALUE_SCALE
                        val surplus = (w - NEUTRAL[totalLen]) + (totalLen - 2) * LENGTH_SPECIFICITY_BONUS
                        if (!found || isBetterMatch(surplus, totalLen, w, bestSurplus, bestLen, bestWeight)) {
                            found = true
                            bestSurplus = surplus
                            bestLen = totalLen
                            bestWeight = w
                        }
                    }
                }
            }
            if (found) {
                lastWeight = bestWeight
                lastLength = bestLen
                lastFullMatch = true
                return bestWeight
            }
        }

        // Pass 2: fallback to character-boundary prefix matches of [word]
        val maxPrefixChars = if (isWholeWord) wordChars - 1 else wordChars
        if (maxPrefixChars > 0) {
            for (i in 0 until cachedContextCount) {
                var node = cachedContextNode[i]
                if (node < 0) continue
                val ctxChars = cachedContextChars[i]
                var pos = 0
                for (c in 0 until maxPrefixChars) {
                    val totalLen = ctxChars + c + 1
                    if (totalLen > MAX_GRAM_CHARS) break
                    val end = wordCharEnd[c]
                    while (pos < end && node >= 0) {
                        node = child(node, wordBytes[pos++])
                    }
                    if (node < 0) break
                    val raw = value(node)
                    if (raw > 0) {
                        val w = raw / VALUE_SCALE
                        val surplus = (w - NEUTRAL[totalLen]) + (totalLen - 2) * LENGTH_SPECIFICITY_BONUS
                        if (!found || isBetterMatch(surplus, totalLen, w, bestSurplus, bestLen, bestWeight)) {
                            found = true
                            bestSurplus = surplus
                            bestLen = totalLen
                            bestWeight = w
                        }
                    }
                }
            }
            if (found) {
                lastWeight = bestWeight
                lastLength = bestLen
                lastFullMatch = false
                return bestWeight
            }
        }

        return 0f
    }

    internal fun query(context: String, word: String): Float {
        prepareContext(context)
        return queryPrepared(word)
    }

    /**
     * Queries end-of-sentence (`$`) weight for suffixes of [word] of length 1..3.
     * @return best ln weight found, or 0 if none
     */
    internal fun endWeight(word: String): Float {
        if (word.isEmpty()) return 0f
        var from = word.length
        var count = 0
        while (from > 0 && count < MAX_EOS_CHARS) {
            from = word.offsetByCodePoints(from, -1)
            count++
        }
        var endEnd = 0
        for (i in 0 until count) {
            val character = word.codePointAt(from)
            endStart[i] = endEnd
            endEnd = encode(character, endBytes, endEnd)
            from += Character.charCount(character)
        }
        var best = 0
        for (i in 0 until count) {
            var node = 0
            var pos = endStart[i]
            while (pos < endEnd && node >= 0) {
                node = child(node, endBytes[pos++])
            }
            if (node >= 0) {
                node = child(node, EOS_BYTE)
                if (node >= 0) best = maxOf(best, value(node))
            }
        }
        return best / VALUE_SCALE
    }

    /**
     * Queries the exact n-gram weight for [word] when it has 2..[MAX_GRAM_CHARS] code points,
     * walking from trie root 0 with [endBytes] so prepared context state is never clobbered.
     * @return ln weight if found, or 0 if not found or outside length bounds
     */
    internal fun exactWeight(word: String): Float {
        if (word.isEmpty()) return 0f
        var end = 0
        var next = 0
        var count = 0
        while (next < word.length) {
            if (count == MAX_GRAM_CHARS) return 0f
            val character = word.codePointAt(next)
            end = encode(character, endBytes, end)
            next += Character.charCount(character)
            count++
        }
        if (count < 2) return 0f
        var node = 0
        var pos = 0
        while (pos < end && node >= 0) {
            node = child(node, endBytes[pos++])
        }
        return if (node >= 0) value(node) / VALUE_SCALE else 0f
    }

    private fun isBetterMatch(
        surplus: Float, len: Int, weight: Float,
        bestSurplus: Float, bestLen: Int, bestWeight: Float
    ): Boolean {
        if (surplus != bestSurplus) return surplus > bestSurplus
        if (len != bestLen) return len > bestLen
        return weight > bestWeight
    }

    private fun unit(index: Int) = if (index in 0 until size) data.getInt(start + 4 * index) else 0

    /** @return the node after [node] with the label [byte], or -1 */
    private fun child(node: Int, byte: Byte): Int {
        val label = byte.toInt() and 0xff
        val next = node xor offset(unit(node)) xor label
        // the highest bit is only set in units with a value
        return if (unit(next) and LABEL_MASK == label) next else -1
    }

    private fun value(node: Int): Int {
        val unit = unit(node)
        return if (unit and HAS_VALUE != 0) unit(node xor offset(unit)) and Int.MAX_VALUE else 0
    }

    private fun offset(unit: Int) = (unit ushr 10) shl ((unit and (1 shl 9)) ushr 6)

    companion object {
        private const val FORMAT = "Rime::Grammar/"
        private const val SIZE_POSITION = 36
        private const val OFFSET_POSITION = 40
        private const val HEADER_SIZE = 44

        private const val VALUE_SCALE = 10000f
        private const val HAS_VALUE = 1 shl 8
        private const val LABEL_MASK = (1 shl 31) or 0xff

        /** Characters before and after the place where two words meet */
        internal const val MAX_CHARACTERS = 5
        private const val MAX_GRAM_CHARS = 5
        private const val MAX_CONTEXT_CHARS = 4
        private const val MAX_WORD_CHARS = MAX_GRAM_CHARS - 1
        private const val MAX_EOS_CHARS = 3
        private const val EOS_BYTE: Byte = '$'.code.toByte()
        private const val MAX_CHARACTER_BYTES = 6

        /** Baseline neutral ln-weights per n-gram character length for length-normalized selection */
        private val NEUTRAL = floatArrayOf(0f, 0f, 10.4f, 13.8f, 16.4f, 20.0f)
        private const val LENGTH_SPECIFICITY_BONUS = 0.65f

        /**
         * @param buffer the whole file, usually mapped into memory. It is only read, never copied.
         * @return null if this is not a grammar model
         */
        fun open(buffer: ByteBuffer): GlideGrammar? {
            val data = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val length = data.limit()
            if (length < HEADER_SIZE) return null
            if (FORMAT.indices.any { data.get(it) != FORMAT[it].code.toByte() }) return null
            val size = data.getInt(SIZE_POSITION)
            // stored relative to its own position
            val start = OFFSET_POSITION + data.getInt(OFFSET_POSITION).toLong()
            if (size <= 0 || start < HEADER_SIZE || start + 4L * size > length) return null
            return GlideGrammar(data, start.toInt(), size)
        }

        /** Two bytes for most Chinese characters. Writes [character] to [output], returns the new end. */
        private fun encode(character: Int, output: ByteArray, end: Int): Int {
            var position = end
            if (character == 0) {
                output[position++] = 0xe0.toByte()
            } else if (character < 0x80) {
                output[position++] = character.toByte()
            } else if (character in 0x4000 until 0xa000) {
                if (character and 0xff == 0) output[position++] = 0xe1.toByte()
                output[position++] = ((character ushr 8) + 0x40).toByte()
                if (character and 0xff != 0) output[position++] = character.toByte()
            } else {
                // a length and the 7 highest bits, which are repeated (that's how the files are made)
                val shift = Integer.numberOfLeadingZeros(character) / 7 * 7
                val length = (Integer.SIZE - shift + 6) / 7
                output[position++] = (0xe0 or length).toByte()
                repeat(length) { output[position++] = (character shl shift ushr 25 or 0x80).toByte() }
            }
            return position
        }
    }
}
