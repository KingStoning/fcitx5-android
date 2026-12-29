/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideMatcher
import org.fcitx.fcitx5.android.input.glide.decoder.GlideModel
import org.fcitx.fcitx5.android.input.glide.decoder.GlideNeuralReranker
import org.junit.Assert
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/** With the files that are part of the app, as they have to fit the decoder */
class GlideRerankerTest {
    private fun raw(name: String) = File("src/main/res/raw/$name").inputStream().buffered()

    @Test
    fun wordsWithRareHomophones() {
        val model = raw("glide_flypy.bin").use(GlideModel::load)
        val decoder = GlideDecoder(model)
        // 消逝 is much rarer than 小时, and 指导 less frequent than 知道
        for (keys in listOf("xnuiZ", "uijmdexnuiZ", "viFdc")) {
            val results = decoder.decode(TestFinger.draw(keys.lowercase()), TestFinger.layout, GlideContext(GlideAux.Direct), 4)
            Assert.assertTrue("$keys: ${results.map { it.keys }}", results.any { it.keys == keys })
        }
    }

    @Test
    fun plainWordsStayPlain() {
        val decoder = GlideDecoder(raw("glide_flypy.bin").use(GlideModel::load))
        for (keys in listOf("de", "wo", "nihc", "wjsv", "uijm", "womf", "keyi", "xnui")) {
            val path = TestFinger.draw(keys, 0.05f, Random(3))
            Assert.assertEquals(keys, decoder.decode(path, TestFinger.layout, GlideContext(GlideAux.Direct), 4)[0].keys)
        }
    }

    private fun network(input: Int, version: Int = GlideNeuralReranker.VERSION) =
        ByteBuffer.allocate(32 + 4 * (2 * input + input + 5)).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (v in listOf(GlideNeuralReranker.MAGIC, version, 1, input, 1, 1)) putInt(v)
            putFloat(2f)
            putFloat(1f)
            repeat(input) { putFloat(0f) }
            repeat(input) { putFloat(1f) }
            // only the first number of the candidate and that of the best one count
            repeat(input) { putFloat(if (it == 0) 1f else if (it == GlideNeuralReranker.FEATURE_DIM) -1f else 0f) }
            putFloat(0f)
            putFloat(1f)
            putFloat(0f)
            putFloat(1f)
            putFloat(0f)
            rewind()
        }

    @Test
    fun seesTheBestCandidate() {
        val size = GlideNeuralReranker.FEATURE_DIM
        val reranker = GlideNeuralReranker.load(network(2 * size))
        val features = FloatArray(16 * size).also { it[0] = 3f; it[size] = 5f }
        val changes = FloatArray(16) { 9f }
        reranker.score(features, 2, FloatArray(reranker.scratchSize), changes)
        Assert.assertEquals(0f, changes[0], 1e-6f)
        Assert.assertTrue(changes[1] > 0.5f)
        Assert.assertEquals(9f, changes[2], 0f)
    }

    /** One number of a key goes through all layers: the first one that describes it, or whatever [sign] says */
    private fun networkWithKeys(sign: Int, cut: Int = 0): ByteBuffer {
        val features = GlideNeuralReranker.FEATURE_DIM
        val signs = GlideMatcher.KEY_SIGNS
        val own = features + 2
        val floats = 2 * features + (signs + 1) + 2 + (own + 1) + 2 + 2
        return ByteBuffer.allocate(48 + 4 * floats - cut).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (v in listOf(GlideNeuralReranker.MAGIC, GlideNeuralReranker.VERSION_KEYS, 1, features, 1, 1)) putInt(v)
            putFloat(2f)
            putFloat(1f)
            for (v in listOf(signs, 1, 1, 1)) putInt(v)
            val weights = List(features) { 0f } + List(features) { 1f } +
                    List(signs) { if (it == sign) 1f else 0f } + listOf(0f, 1f, 0f) +
                    // the maximum of all keys comes last
                    List(own) { if (it == own - 1) 1f else 0f } + listOf(0f, 1f, 0f, 1f, 0f)
            weights.take(floats - cut / 4).forEach(::putFloat)
            rewind()
        }
    }

    @Test
    fun seesEveryKey() {
        val reranker = GlideNeuralReranker.load(networkWithKeys(2))
        Assert.assertTrue(reranker.readsKeys)
        val size = GlideNeuralReranker.KEYS_SIZE
        val keys = FloatArray(16 * size)
        // the second key of the second candidate, and one that does not count because it only has two
        keys[size + GlideMatcher.KEY_SIGNS + 2] = 3f
        keys[2 * GlideMatcher.KEY_SIGNS + 2] = 4f
        val changes = FloatArray(16)
        val features = FloatArray(16 * GlideNeuralReranker.FEATURE_DIM)
        reranker.score(features, 2, FloatArray(reranker.scratchSize), changes, keys, IntArray(16) { 2 })
        Assert.assertEquals(0f, changes[0], 0.01f)
        Assert.assertTrue(changes[1] > 1f)
        Assert.assertThrows(IOException::class.java) { GlideNeuralReranker.load(networkWithKeys(2, 4)) }
    }

    @Test
    fun rejectsOtherFiles() {
        Assert.assertThrows(IOException::class.java) { GlideNeuralReranker.load(network(GlideNeuralReranker.FEATURE_DIM, 1)) }
        Assert.assertThrows(IOException::class.java) { GlideNeuralReranker.load(network(GlideNeuralReranker.FEATURE_DIM + 1)) }
    }
}
