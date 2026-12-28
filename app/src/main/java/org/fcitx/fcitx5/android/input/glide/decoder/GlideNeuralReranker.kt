/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.tanh

/**
 * Compact, immutable, zero-heap-allocation neural lattice reranker over top-[MAX_RERANK_CANDIDATES]
 * candidates produced by [GlideDecoder]. Ensembles `numModels` fold-trained MLPs (`featDim -> H1 -> H2 -> 1`)
 * with SiLU hidden activations and bounded `maxDelta * tanh(raw / maxDelta)` residual cost adjustments.
 */
internal class GlideNeuralReranker private constructor(
    val numModels: Int,
    val featDim: Int,
    val h1: Int,
    val h2: Int,
    val maxDelta: Float,
    val blendWeight: Float,
    private val featMean: FloatArray,
    private val featInvStd: FloatArray,
    private val w1: FloatArray,
    private val b1: FloatArray,
    private val w2: FloatArray,
    private val b2: FloatArray,
    private val w3: FloatArray,
    private val b3: FloatArray
) {
    val isActive: Boolean = numModels > 0 && maxDelta > 0f && blendWeight > 0f

    val scratchSize: Int = featDim + h1 + h2 + numModels * h1

    /**
     * Writes what is to be added to the costs of [count] candidates to [output]. The network sees the first ones next to
     * the one it judges, because what matters is what makes them different: as many as the size of its input allows.
     *
     * @param features [FEATURE_DIM] numbers for each candidate, the one with the lowest cost first
     * @param scratch at least [scratchSize] numbers
     */
    fun score(features: FloatArray, count: Int, scratch: FloatArray, output: FloatArray) {
        output.fill(0f, 0, count)
        if (!isActive) return
        val d = featDim
        val h1Base = d
        val h2Base = h1Base + h1
        val sharedBase = h2Base + h2
        for (j in FEATURE_DIM until d) {
            val from = j - FEATURE_DIM
            scratch[j] = normalized(if (from / FEATURE_DIM < count) features[from] else 0f, j)
        }
        // what the first layer makes of the best candidates is the same for all
        for (i in 0 until numModels * h1) {
            var z = b1[i]
            for (j in FEATURE_DIM until d) z += w1[i * d + j] * scratch[j]
            scratch[sharedBase + i] = z
        }
        val invMaxDelta = 1f / maxDelta
        for (c in 0 until count) {
            for (j in 0 until FEATURE_DIM) scratch[j] = normalized(features[c * FEATURE_DIM + j], j)
            var sum = 0f
            for (m in 0 until numModels) {
                for (i in 0 until h1) {
                    val row = m * h1 + i
                    var z = scratch[sharedBase + row]
                    for (j in 0 until FEATURE_DIM) z += w1[row * d + j] * scratch[j]
                    scratch[h1Base + i] = silu(z)
                }
                for (i in 0 until h2) {
                    val row = m * h2 + i
                    var z = b2[row]
                    for (j in 0 until h1) z += w2[row * h1 + j] * scratch[h1Base + j]
                    scratch[h2Base + i] = silu(z)
                }
                var raw = b3[m]
                for (j in 0 until h2) raw += w3[m * h2 + j] * scratch[h2Base + j]
                sum += maxDelta * tanh(raw * invMaxDelta)
            }
            val change = blendWeight * sum / numModels
            output[c] = if (change.isFinite()) change else 0f
        }
    }

    private fun normalized(value: Float, j: Int) = if (value.isFinite()) (value - featMean[j]) * featInvStd[j] else 0f

    companion object {
        /** What [computeFeatures] writes, then [GlideMatcher.signs], the rarest words and the worst grammar cost */
        internal const val BASIC_FEATURES = 28
        internal const val FEATURE_DIM = BASIC_FEATURES + GlideMatcher.SIGNS + 3
        private const val MAX_PARTS = 4
        internal const val MAGIC = 0x4E524C47
        internal const val VERSION = 2
        internal const val MAX_RERANK_CANDIDATES = 16

        private const val HEADER_BYTES = 32
        private const val MAX_MODELS = 16
        private const val MAX_HIDDEN = 512

        internal val NOOP = GlideNeuralReranker(
            numModels = 0,
            featDim = FEATURE_DIM,
            h1 = 0,
            h2 = 0,
            maxDelta = 0f,
            blendWeight = 0f,
            featMean = FloatArray(0),
            featInvStd = FloatArray(0),
            w1 = FloatArray(0),
            b1 = FloatArray(0),
            w2 = FloatArray(0),
            b2 = FloatArray(0),
            w3 = FloatArray(0),
            b3 = FloatArray(0)
        )

        internal val defaultInstance: GlideNeuralReranker? by lazy { loadDefault() }

        private fun silu(z: Float): Float =
            if (z >= 0f) {
                z / (1f + exp(-z))
            } else {
                val ez = exp(z)
                (z * ez) / (1f + ez)
            }

        private fun loadDefault(): GlideNeuralReranker? {
            val resourcePaths = arrayOf(
                "res/raw/glide_reranker.bin",
                "/res/raw/glide_reranker.bin"
            )
            val cl = GlideNeuralReranker::class.java.classLoader
            for (res in resourcePaths) {
                val stream = cl?.getResourceAsStream(res.removePrefix("/"))
                    ?: GlideNeuralReranker::class.java.getResourceAsStream(res)
                if (stream != null) {
                    try {
                        return stream.use(::load)
                    } catch (_: IOException) {
                    }
                }
            }
            val filePaths = arrayOf(
                "app/src/main/res/raw/glide_reranker.bin",
                "src/main/res/raw/glide_reranker.bin"
            )
            for (path in filePaths) {
                val file = File(path)
                if (file.isFile) {
                    try {
                        return file.inputStream().buffered().use(::load)
                    } catch (_: IOException) {
                    }
                }
            }
            return null
        }

        internal fun load(input: InputStream): GlideNeuralReranker {
            val out = ByteArrayOutputStream(4096)
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return load(ByteBuffer.wrap(out.toByteArray()))
        }

        internal fun load(rawBuffer: ByteBuffer): GlideNeuralReranker {
            val buffer = rawBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
            if (buffer.remaining() < HEADER_BYTES) {
                throw IOException("Truncated glide reranker header: ${buffer.remaining()} bytes")
            }
            val magic = buffer.int
            if (magic != MAGIC) {
                throw IOException("Invalid glide reranker magic: 0x${Integer.toHexString(magic)}")
            }
            val version = buffer.int
            if (version != VERSION) {
                throw IOException("Unsupported glide reranker version: $version")
            }
            val numModels = buffer.int
            if (numModels !in 0..MAX_MODELS) {
                throw IOException("Invalid glide reranker numModels: $numModels")
            }
            val featDim = buffer.int
            if (featDim % FEATURE_DIM != 0 || featDim / FEATURE_DIM !in 1..MAX_PARTS) {
                throw IOException("Invalid glide reranker featDim: $featDim")
            }
            val h1 = buffer.int
            val h2 = buffer.int
            val maxDelta = buffer.float
            val blendWeight = buffer.float

            if (numModels == 0) {
                return GlideNeuralReranker(
                    numModels = 0,
                    featDim = featDim,
                    h1 = max(0, h1),
                    h2 = max(0, h2),
                    maxDelta = if (maxDelta.isFinite() && maxDelta >= 0f) maxDelta else 0f,
                    blendWeight = if (blendWeight.isFinite()) blendWeight.coerceIn(0f, 1f) else 0f,
                    featMean = FloatArray(0),
                    featInvStd = FloatArray(0),
                    w1 = FloatArray(0),
                    b1 = FloatArray(0),
                    w2 = FloatArray(0),
                    b2 = FloatArray(0),
                    w3 = FloatArray(0),
                    b3 = FloatArray(0)
                )
            }

            if (h1 !in 1..MAX_HIDDEN || h2 !in 1..MAX_HIDDEN) {
                throw IOException("Invalid glide reranker hidden dimensions: h1=$h1, h2=$h2")
            }
            if (!maxDelta.isFinite() || maxDelta < 0f || !blendWeight.isFinite() || blendWeight < 0f) {
                throw IOException("Invalid glide reranker hyperparameters: maxDelta=$maxDelta, blendWeight=$blendWeight")
            }

            val perModelFloats = h1 * featDim + h1 + h2 * h1 + h2 + h2 + 1
            val expectedBytes = (2 * featDim + numModels * perModelFloats) * 4
            if (buffer.remaining() < expectedBytes) {
                throw IOException("Truncated glide reranker weights: have ${buffer.remaining()}, need $expectedBytes")
            }

            val featMean = FloatArray(featDim) { buffer.float }
            val featInvStd = FloatArray(featDim) { buffer.float }

            val w1 = FloatArray(numModels * h1 * featDim)
            val b1 = FloatArray(numModels * h1)
            val w2 = FloatArray(numModels * h2 * h1)
            val b2 = FloatArray(numModels * h2)
            val w3 = FloatArray(numModels * h2)
            val b3 = FloatArray(numModels)

            val w1Stride = h1 * featDim
            val w2Stride = h2 * h1
            for (m in 0 until numModels) {
                val w1Base = m * w1Stride
                for (k in 0 until w1Stride) w1[w1Base + k] = buffer.float
                val b1Base = m * h1
                for (k in 0 until h1) b1[b1Base + k] = buffer.float
                val w2Base = m * w2Stride
                for (k in 0 until w2Stride) w2[w2Base + k] = buffer.float
                val b2Base = m * h2
                for (k in 0 until h2) b2[b2Base + k] = buffer.float
                val w3Base = m * h2
                for (k in 0 until h2) w3[w3Base + k] = buffer.float
                b3[m] = buffer.float
            }

            return GlideNeuralReranker(
                numModels = numModels,
                featDim = featDim,
                h1 = h1,
                h2 = h2,
                maxDelta = maxDelta,
                blendWeight = blendWeight.coerceIn(0f, 1f),
                featMean = featMean,
                featInvStd = featInvStd,
                w1 = w1,
                b1 = b1,
                w2 = w2,
                b2 = b2,
                w3 = w3,
                b3 = b3
            )
        }

        internal fun computeFeatures(
            rankInPool: Int,
            poolSize: Int,
            baseLinearCost: Float,
            bestLinearCost: Float,
            bestPureCost: Float,
            bestAuxCost: Float,
            shapeCost: Float,
            bestShapeCost: Float,
            restCost: Float,
            searchLangCost: Float,
            gramCost: Float,
            compoundBridgeApplied: Float,
            keyLen: Int,
            bestKeyLen: Int,
            wordCount: Int,
            charLen: Int,
            hasAux: Boolean,
            aux1Count: Int,
            aux2Count: Int,
            auxAfterSylCount: Int,
            wordFinalAuxCount: Int,
            inlineAuxCount: Int,
            auxBeforeNextWordCount: Int,
            isThumb: Boolean,
            isAdapted: Boolean,
            userAuxCost: Float,
            hasPrevContext: Boolean,
            traceLnSpeed: Float,
            out: FloatArray,
            offset: Int = 0
        ) {
            out[offset + 0] = (baseLinearCost - bestLinearCost).coerceIn(0f, 15f)
            out[offset + 1] = (rankInPool.toFloat() / max(1, poolSize - 1).toFloat()).coerceIn(0f, 1f)
            out[offset + 2] = (if (bestPureCost.isFinite()) baseLinearCost - bestPureCost else 0f).coerceIn(-10f, 10f)
            out[offset + 3] = (if (bestAuxCost.isFinite()) baseLinearCost - bestAuxCost else 0f).coerceIn(-10f, 10f)
            out[offset + 4] = (shapeCost - bestShapeCost).coerceIn(-8f, 12f)
            out[offset + 5] = (shapeCost / max(1, keyLen)).coerceIn(0f, 8f)
            out[offset + 6] = restCost.coerceIn(-6f, 6f)
            out[offset + 7] = if (restCost < -0.05f) 1f else 0f
            out[offset + 8] = (searchLangCost / max(1, charLen)).coerceIn(0f, 12f)
            out[offset + 9] = gramCost.coerceIn(-5f, 5f)
            out[offset + 10] = compoundBridgeApplied.coerceIn(0f, 3f)
            out[offset + 11] = (keyLen - bestKeyLen).toFloat().coerceIn(-6f, 6f)
            out[offset + 12] = ln(1f + max(0, keyLen).toFloat())
            out[offset + 13] = wordCount.toFloat().coerceIn(1f, 6f)
            out[offset + 14] = (charLen - wordCount).toFloat().coerceIn(0f, 6f)
            out[offset + 15] = if (hasAux) 1f else 0f
            out[offset + 16] = aux1Count.toFloat().coerceIn(0f, 3f)
            out[offset + 17] = aux2Count.toFloat().coerceIn(0f, 3f)
            out[offset + 18] = auxAfterSylCount.toFloat().coerceIn(0f, 3f)
            out[offset + 19] = wordFinalAuxCount.toFloat().coerceIn(0f, 3f)
            out[offset + 20] = inlineAuxCount.toFloat().coerceIn(0f, 3f)
            out[offset + 21] = auxBeforeNextWordCount.toFloat().coerceIn(0f, 3f)
            out[offset + 22] = if (isThumb) 1f else 0f
            out[offset + 23] = if (isAdapted) 1f else 0f
            out[offset + 24] = userAuxCost.coerceIn(-2f, 2f)
            out[offset + 25] = if (hasPrevContext) 1f else 0f
            out[offset + 26] = traceLnSpeed.coerceIn(-1.5f, 1.5f)
            out[offset + 27] = if (hasAux && restCost >= -0.05f && !hasPrevContext && !isAdapted) 1f else 0f
        }
    }
}
