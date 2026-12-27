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

    private fun decodeAll(model: GlideModel) {
        val decoder = GlideDecoder(model)
        for (keys in listOf("nihc", "nirx", "uu")) {
            decoder.decode(TestFinger.draw(keys), TestFinger.layout, GlideContext(GlideAux.Direct, previousText = "你好"))
        }
    }
}
