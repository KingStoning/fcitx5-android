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
        private const val MAX_CHARACTER_BYTES = 6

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
