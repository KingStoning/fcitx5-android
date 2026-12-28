/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import org.fcitx.fcitx5.android.input.glide.GlideComposition
import org.junit.Assert
import org.junit.Assume
import org.junit.Test
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Random
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exports decomposed top-20 candidate lattices on the **40% Dev split ONLY** (strictly excluding
 * all 60% Held-Out items from `GlideMultiFingerBenchmark`) into a compact `.jsonl.gz` tensor
 * archive for batched PyTorch CUDA GPU joint optimization on Google Colab.
 *
 * Skips immediately (`0 ms`) unless `-Dglide.exportColab=true` is passed.
 */
class GlideColabDatasetExporter {

    private enum class FingerStyle(val id: Int, val shortName: String) {
        FINGER_A(0, "F-A"),
        FINGER_B(1, "F-B"),
        FINGER_C(2, "F-C")
    }

    private enum class RepeatStyle { DWELL, CIRCLE, OUT_AND_BACK }

    private data class LayoutVariant(
        val id: Int,
        val tag: String,
        val layout: GlideLayout,
        val thumb: GlideThumb?,
        val narrow: Boolean
    )

    private data class WordEntry(val keys: String, val label: String)

    private data class ContextEntry(
        val previousText: String,
        val previousSyllable: String,
        val keys: String,
        val label: String
    )

    private data class AuxEntry(
        val keys: String,
        val label: String,
        val collidesWithSyllable: Boolean,
        val collidesWithWord: Boolean
    )

    private data class GramOption(
        val weight: Float,
        val len: Int,
        val fullMatch: Boolean,
        val homDelta: Float
    )

    private data class GramBoundaryObs(
        val options: List<GramOption>,
        val compoundSaving: Float,
        val auxCompFlag: Int = 0
    )

    private data class CandidateLatticeRow(
        val keys: String,
        val text: String,
        val keyLen: Int,
        val charLen: Int,
        val isExactText: Boolean,
        val isExactKeys: Boolean,
        val hasAux: Boolean,
        val baseCost: Float,
        val shapeCost: Float,
        val restCost075: Float,
        val restCostBase: Float,
        val restCost135: Float,
        val searchLangBase: Float,
        val aux1Count: Int,
        val aux2Count: Int,
        val auxAfterSylCount: Int,
        val wordFinalAuxCount: Int,
        val inlineAuxCount: Int,
        val auxBeforeNextWordCount: Int,
        val auxOneBeforeNextWordCount: Int,
        val wordCount: Int,
        val unscoredGramBoundaries: Int,
        val gramBoundaries: List<GramBoundaryObs>
    )

    private object DevSimulator {
        private const val SCREEN_WIDTH = 1080f
        private const val FULL_KEY_WIDTH = 108f
        private const val FULL_KEY_HEIGHT = 162f
        private const val NARROW_KEY_WIDTH = 84f
        private const val NARROW_KEY_HEIGHT = 162f
        private val POLL_RATES_MS = intArrayOf(8, 11, 16)

        val fullLayout: GlideLayout = createQwertyLayout(FULL_KEY_WIDTH, FULL_KEY_HEIGHT, 0f)
        private val narrowRightLayout: GlideLayout = createQwertyLayout(
            NARROW_KEY_WIDTH, NARROW_KEY_HEIGHT, SCREEN_WIDTH - 10f * NARROW_KEY_WIDTH
        )
        private val narrowLeftLayout: GlideLayout = createQwertyLayout(
            NARROW_KEY_WIDTH, NARROW_KEY_HEIGHT, 0f
        )

        private val fullRightThumb = GlideThumb(SCREEN_WIDTH, 4.3f * FULL_KEY_HEIGHT, SCREEN_WIDTH)
        private val fullLeftThumb = GlideThumb(0f, 4.3f * FULL_KEY_HEIGHT, SCREEN_WIDTH)
        private val narrowRightThumb = GlideThumb(SCREEN_WIDTH, 4.3f * NARROW_KEY_HEIGHT, SCREEN_WIDTH)
        private val narrowLeftThumb = GlideThumb(0f, 4.3f * NARROW_KEY_HEIGHT, SCREEN_WIDTH)

        val standardVariant = LayoutVariant(0, "Full", fullLayout, thumb = null, narrow = false)
        val thumbVariants: List<LayoutVariant> = listOf(
            LayoutVariant(0, "Full-R", fullLayout, fullRightThumb, narrow = false),
            LayoutVariant(1, "Full-L", fullLayout, fullLeftThumb, narrow = false),
            LayoutVariant(2, "Nar-R", narrowRightLayout, narrowRightThumb, narrow = true),
            LayoutVariant(3, "Nar-L", narrowLeftLayout, narrowLeftThumb, narrow = true)
        )

        fun variantFor(finger: FingerStyle, counter: Int): LayoutVariant =
            if (finger == FingerStyle.FINGER_C) thumbVariants[Math.floorMod(counter, thumbVariants.size)]
            else standardVariant

        private fun createQwertyLayout(keyWidth: Float, keyHeight: Float, offsetX: Float): GlideLayout {
            val x = FloatArray(26)
            val y = FloatArray(26)
            listOf("qwertyuiop" to 0f, "asdfghjkl" to 0.5f, "zxcvbnm" to 1.5f).forEachIndexed { row, (keys, indent) ->
                keys.forEachIndexed { col, c ->
                    x[c - 'a'] = offsetX + (col + indent + 0.5f) * keyWidth
                    y[c - 'a'] = (row + 0.5f) * keyHeight
                }
            }
            return GlideLayout(x, y, keyWidth, keyHeight)
        }

        private data class KeyRun(val letter: Int, val count: Int, val preAuxRestMs: Int)

        fun simulate(
            keys: String,
            finger: FingerStyle,
            variant: LayoutVariant,
            pauseBeforeAux: Boolean,
            random: Random
        ): GlidePath {
            val activeLayout = variant.layout
            val kw = activeLayout.keyWidth
            val kh = activeLayout.keyHeight
            val pollMs = POLL_RATES_MS[random.nextInt(POLL_RATES_MS.size)]
            val restBeforeAuxMs = if (pauseBeforeAux) 250 + random.nextInt(101) else 0

            val keyNoise: Float
            val noiseX: Float
            val noiseY: Float
            val traceOffsetSigma: Float
            val touchOffsetY: Float
            val xBias: Float
            val cornerCut: Float
            val cornerCutCap: Float
            val cornerSlowdown: Float
            val endpointSlow: Float
            val turnSlowFactor: Float
            val easeStrengthBase: Float
            val turnDwellBase: Float
            val turnDwellAngle: Float
            val startAlongMean: Float
            val startAlongSigma: Float
            val endAlongMean: Float
            val endAlongSigma: Float
            val hairpinOvershoot: Float
            val paceMsPerKw: Float
            val polarArcBlend: Float
            val thumbPull: Float
            val thumbComfortable: Float
            val thumbSoftness: Float

            when (finger) {
                FingerStyle.FINGER_A -> {
                    keyNoise = uniform(random, 0.17f, 0.20f)
                    noiseX = keyNoise * kw
                    noiseY = keyNoise * kw
                    traceOffsetSigma = 0.08f
                    touchOffsetY = uniform(random, 0.04f, 0.09f)
                    xBias = 0f
                    cornerCut = 0.18f
                    cornerCutCap = 0.40f
                    cornerSlowdown = 1.15f
                    endpointSlow = 0.60f
                    turnSlowFactor = 0.32f
                    easeStrengthBase = 0.68f
                    turnDwellBase = 16f
                    turnDwellAngle = 28f
                    startAlongMean = -0.04f
                    startAlongSigma = 0.05f
                    endAlongMean = 0.07f
                    endAlongSigma = 0.06f
                    hairpinOvershoot = 0.06f
                    paceMsPerKw = 115f * uniform(random, 0.90f, 1.12f)
                    polarArcBlend = 0f
                    thumbPull = 0f
                    thumbComfortable = 0.70f
                    thumbSoftness = 0.15f
                }
                FingerStyle.FINGER_B -> {
                    keyNoise = uniform(random, 0.24f, 0.28f)
                    noiseX = keyNoise * kw
                    noiseY = 1.05f * keyNoise * kw
                    traceOffsetSigma = 0.14f
                    touchOffsetY = uniform(random, 0.08f, 0.14f)
                    xBias = if (random.nextBoolean()) 0.05f else -0.05f
                    cornerCut = 0.32f
                    cornerCutCap = 0.50f
                    cornerSlowdown = 0.35f
                    endpointSlow = 0.86f
                    turnSlowFactor = 0.10f
                    easeStrengthBase = 0.25f
                    turnDwellBase = 7f
                    turnDwellAngle = 10f
                    startAlongMean = -0.09f
                    startAlongSigma = 0.07f
                    endAlongMean = 0.16f
                    endAlongSigma = 0.09f
                    hairpinOvershoot = 0.13f
                    paceMsPerKw = 85f * uniform(random, 0.88f, 1.12f)
                    polarArcBlend = 0f
                    thumbPull = 0f
                    thumbComfortable = 0.70f
                    thumbSoftness = 0.15f
                }
                FingerStyle.FINGER_C -> {
                    keyNoise = uniform(random, 0.20f, 0.23f)
                    noiseX = keyNoise * kw
                    noiseY = if (variant.narrow) 0.24f * kh else keyNoise * kw
                    traceOffsetSigma = 0.11f
                    touchOffsetY = uniform(random, 0.05f, 0.12f)
                    xBias = 0f
                    cornerCut = 0.24f
                    cornerCutCap = 0.44f
                    cornerSlowdown = 0.72f
                    endpointSlow = 0.72f
                    turnSlowFactor = 0.22f
                    easeStrengthBase = 0.48f
                    turnDwellBase = 11f
                    turnDwellAngle = 20f
                    startAlongMean = -0.06f
                    startAlongSigma = 0.07f
                    endAlongMean = 0.11f
                    endAlongSigma = 0.08f
                    hairpinOvershoot = 0.09f
                    paceMsPerKw = 105f * uniform(random, 0.88f, 1.14f)
                    polarArcBlend = 0.28f
                    thumbPull = uniform(random, 0.35f, 0.45f)
                    thumbComfortable = uniform(random, 0.65f, 0.75f)
                    thumbSoftness = uniform(random, 0.12f, 0.18f)
                }
            }

            val runs = parseRuns(keys, restBeforeAuxMs)
            val m = runs.size
            val traceOffX = (xBias + clampedGaussian(random, 2.2f) * traceOffsetSigma) * kw
            val traceOffY = (touchOffsetY + clampedGaussian(random, 2.2f) * traceOffsetSigma) * kw

            val tx = FloatArray(m)
            val ty = FloatArray(m)
            for (i in 0 until m) {
                val c = runs[i].letter
                var px = activeLayout.centerX[c]
                var py = activeLayout.centerY[c]
                if (variant.thumb != null && thumbPull != 0f) {
                    val (pullX, pullY) = thumbPullShift(
                        px, py, variant.thumb, thumbPull, thumbComfortable, thumbSoftness
                    )
                    px += pullX
                    py += pullY
                }
                px += traceOffX + clampedGaussian(random, 2.2f) * noiseX
                py += traceOffY + clampedGaussian(random, 2.2f) * noiseY
                tx[i] = px
                ty[i] = py
            }

            if (m >= 2) {
                val dx0 = tx[1] - tx[0]
                val dy0 = ty[1] - ty[0]
                val d0 = hypot(dx0, dy0)
                if (d0 > 1e-3f) {
                    val shift0 = (startAlongMean + clampedGaussian(random, 2.0f) * startAlongSigma) * kw
                    tx[0] += dx0 / d0 * shift0
                    ty[0] += dy0 / d0 * shift0
                }
                val dx1 = tx[m - 1] - tx[m - 2]
                val dy1 = ty[m - 1] - ty[m - 2]
                val d1 = hypot(dx1, dy1)
                if (d1 > 1e-3f) {
                    val shift1 = (endAlongMean + clampedGaussian(random, 2.0f) * endAlongSigma) * kw
                    tx[m - 1] += dx1 / d1 * shift1
                    ty[m - 1] += dy1 / d1 * shift1
                }
            }

            val paceScale = paceMsPerKw / 100f
            val pxBuf = ArrayList<Float>(64)
            val pyBuf = ArrayList<Float>(64)
            val ptBuf = ArrayList<Int>(64)
            var time = 0

            fun appendPoint(x: Float, y: Float, dt: Int) {
                time += max(0, dt)
                pxBuf.add(x)
                pyBuf.add(y)
                ptBuf.add(time)
            }

            if (m == 1) {
                pxBuf.add(tx[0])
                pyBuf.add(ty[0])
                ptBuf.add(0)
                if (runs[0].count > 1) {
                    time = emitRepeatGestures(
                        pxBuf, pyBuf, ptBuf, tx[0], ty[0], time, runs[0].count - 1,
                        paceScale, pollMs, random, kw
                    )
                } else {
                    appendPoint(tx[0] + 0.02f * kw, ty[0], max(16, pollMs * 2))
                }
                if (runs[0].preAuxRestMs > 0) {
                    appendPoint(tx[0], ty[0], runs[0].preAuxRestMs)
                }
                return toPath(pxBuf, pyBuf, ptBuf)
            }

            val entryX = FloatArray(m) { tx[it] }
            val entryY = FloatArray(m) { ty[it] }
            val exitX = FloatArray(m) { tx[it] }
            val exitY = FloatArray(m) { ty[it] }
            val ctrlX = FloatArray(m) { tx[it] }
            val ctrlY = FloatArray(m) { ty[it] }
            val hasCurve = BooleanArray(m)
            val turnAngle = FloatArray(m)

            for (i in 1 until m - 1) {
                val inDx = tx[i] - tx[i - 1]
                val inDy = ty[i] - ty[i - 1]
                val outDx = tx[i + 1] - tx[i]
                val outDy = ty[i + 1] - ty[i]
                val lenIn = hypot(inDx, inDy)
                val lenOut = hypot(outDx, outDy)
                if (lenIn < 1e-3f || lenOut < 1e-3f) continue

                val uInX = inDx / lenIn
                val uInY = inDy / lenIn
                val uOutX = outDx / lenOut
                val uOutY = outDy / lenOut
                val dot = (uInX * uOutX + uInY * uOutY).coerceIn(-1f, 1f)
                val theta = acos(dot)
                turnAngle[i] = theta
                if (runs[i].count > 1 || runs[i].preAuxRestMs > 0) continue

                val minSeg = min(lenIn, lenOut)
                if (theta > 2.35f) {
                    val over = hairpinOvershoot * kw * (0.7f + 0.6f * random.nextFloat())
                    ctrlX[i] = tx[i] + uInX * over
                    ctrlY[i] = ty[i] + uInY * over
                    val r = min(minSeg * 0.14f, 0.20f * kw)
                    entryX[i] = tx[i] - uInX * r
                    entryY[i] = ty[i] - uInY * r
                    exitX[i] = tx[i] + uOutX * r
                    exitY[i] = ty[i] + uOutY * r
                    hasCurve[i] = true
                } else if (theta > 0.12f) {
                    val cutScale = cornerCut * (1f - 0.25f * (theta / PI.toFloat()))
                    val r = min(minSeg * min(cutScale, cornerCutCap), (cornerCutCap + 0.08f) * kw)
                    entryX[i] = tx[i] - uInX * r
                    entryY[i] = ty[i] - uInY * r
                    exitX[i] = tx[i] + uOutX * r
                    exitY[i] = ty[i] + uOutY * r
                    hasCurve[i] = true
                }
            }

            pxBuf.add(tx[0])
            pyBuf.add(ty[0])
            ptBuf.add(0)
            appendPoint(tx[0], ty[0], 10 + random.nextInt(16))
            if (runs[0].count > 1) {
                time = emitRepeatGestures(
                    pxBuf, pyBuf, ptBuf, tx[0], ty[0], time, runs[0].count - 1,
                    paceScale, pollMs, random, kw
                )
            }
            if (runs[0].preAuxRestMs > 0) {
                appendPoint(tx[0], ty[0], runs[0].preAuxRestMs)
            }

            for (i in 0 until m - 1) {
                val sx = exitX[i]
                val sy = exitY[i]
                val ex = entryX[i + 1]
                val ey = entryY[i + 1]
                val distKw = hypot(ex - sx, ey - sy) / kw

                val startSlow = if (i == 0 || runs[i].count > 1 || runs[i].preAuxRestMs > 0) {
                    endpointSlow
                } else {
                    1f - turnSlowFactor * (turnAngle[i] / PI.toFloat())
                }
                val endSlow = if (i + 1 == m - 1 || runs[i + 1].count > 1 || runs[i + 1].preAuxRestMs > 0) {
                    endpointSlow
                } else {
                    1f - turnSlowFactor * (turnAngle[i + 1] / PI.toFloat())
                }
                val avgSlow = (0.5f * (startSlow + endSlow)).coerceAtLeast(0.45f)
                val segMs = max(
                    pollMs * 2,
                    ((22f + distKw * (paceMsPerKw * 0.78f)) / avgSlow).roundToInt()
                )
                val steps = max(2, (segMs.toFloat() / pollMs).roundToInt())
                val easeStrength = if (startSlow < 0.78f || endSlow < 0.78f) easeStrengthBase else easeStrengthBase * 0.45f

                for (s in 1..steps) {
                    val u = s.toFloat() / steps
                    val smooth = u * u * (3f - 2f * u)
                    val p = u * (1f - easeStrength) + smooth * easeStrength
                    val (px, py) = interpolateSegment(sx, sy, ex, ey, p, variant.thumb, polarArcBlend)
                    val dt = max(4, (segMs.toFloat() / steps + (random.nextFloat() - 0.5f) * 2.5f).roundToInt())
                    appendPoint(px, py, dt)
                }

                val nextIdx = i + 1
                if (nextIdx < m - 1) {
                    if (hasCurve[nextIdx]) {
                        val arcKw = (
                            hypot(ctrlX[nextIdx] - entryX[nextIdx], ctrlY[nextIdx] - entryY[nextIdx]) +
                                hypot(exitX[nextIdx] - ctrlX[nextIdx], exitY[nextIdx] - ctrlY[nextIdx])
                            ) / kw
                        val turnSlow = 1f + cornerSlowdown * (turnAngle[nextIdx] / PI.toFloat())
                        val curveMs = max(
                            pollMs * 2,
                            ((14f + arcKw * (paceMsPerKw * 0.86f)) * turnSlow).roundToInt()
                        )
                        val cSteps = max(2, (curveMs.toFloat() / pollMs).roundToInt())
                        for (s in 1..cSteps) {
                            val u = s.toFloat() / cSteps
                            val inv = 1f - u
                            val px = inv * inv * entryX[nextIdx] + 2f * inv * u * ctrlX[nextIdx] + u * u * exitX[nextIdx]
                            val py = inv * inv * entryY[nextIdx] + 2f * inv * u * ctrlY[nextIdx] + u * u * exitY[nextIdx]
                            val dt = max(4, (curveMs.toFloat() / cSteps + (random.nextFloat() - 0.5f) * 2.5f).roundToInt())
                            appendPoint(px, py, dt)
                        }
                    } else {
                        val turnDwell = (turnDwellBase + turnDwellAngle * (turnAngle[nextIdx] / PI.toFloat())).roundToInt()
                        appendPoint(tx[nextIdx], ty[nextIdx], turnDwell)
                        if (runs[nextIdx].count > 1) {
                            time = emitRepeatGestures(
                                pxBuf, pyBuf, ptBuf, tx[nextIdx], ty[nextIdx], time, runs[nextIdx].count - 1,
                                paceScale, pollMs, random, kw
                            )
                        }
                        if (runs[nextIdx].preAuxRestMs > 0) {
                            appendPoint(tx[nextIdx], ty[nextIdx], runs[nextIdx].preAuxRestMs)
                        }
                    }
                } else {
                    if (runs[nextIdx].count > 1) {
                        time = emitRepeatGestures(
                            pxBuf, pyBuf, ptBuf, tx[nextIdx], ty[nextIdx], time, runs[nextIdx].count - 1,
                            paceScale, pollMs, random, kw
                        )
                    }
                    appendPoint(tx[nextIdx], ty[nextIdx], 12 + random.nextInt(18))
                }
            }

            return toPath(pxBuf, pyBuf, ptBuf)
        }

        private fun interpolateSegment(
            sx: Float, sy: Float, ex: Float, ey: Float, p: Float,
            thumb: GlideThumb?, polarBlend: Float
        ): Pair<Float, Float> {
            val linX = sx + (ex - sx) * p
            val linY = sy + (ey - sy) * p
            if (thumb == null || polarBlend <= 0f) return linX to linY
            val dx0 = sx - thumb.rootX
            val dy0 = sy - thumb.rootY
            val dx1 = ex - thumb.rootX
            val dy1 = ey - thumb.rootY
            val r0 = hypot(dx0, dy0)
            val r1 = hypot(dx1, dy1)
            if (r0 < 1e-3f || r1 < 1e-3f) return linX to linY
            val th0 = atan2(dy0, dx0)
            val th1 = atan2(dy1, dx1)
            var dth = th1 - th0
            val twoPi = (2.0 * PI).toFloat()
            val piF = PI.toFloat()
            while (dth > piF) dth -= twoPi
            while (dth < -piF) dth += twoPi
            val r = r0 + (r1 - r0) * p
            val th = th0 + dth * p
            val polX = thumb.rootX + r * cos(th)
            val polY = thumb.rootY + r * sin(th)
            val inv = 1f - polarBlend
            return (linX * inv + polX * polarBlend) to (linY * inv + polY * polarBlend)
        }

        private fun parseRuns(keys: String, restBeforeAuxMs: Int): List<KeyRun> {
            val firstAuxIdx = keys.indexOfFirst { it in 'A'..'Z' }
            val runs = ArrayList<KeyRun>(keys.length)
            var i = 0
            while (i < keys.length) {
                val c = keys[i].lowercaseChar() - 'a'
                var count = 1
                var endIdx = i
                while (endIdx + 1 < keys.length &&
                    keys[endIdx + 1].lowercaseChar() - 'a' == c &&
                    !(restBeforeAuxMs > 0 && endIdx + 1 == firstAuxIdx)
                ) {
                    count++
                    endIdx++
                }
                val restMs = if (restBeforeAuxMs > 0 && firstAuxIdx > 0 && endIdx == firstAuxIdx - 1) {
                    restBeforeAuxMs
                } else {
                    0
                }
                runs += KeyRun(c, count, restMs)
                i = endIdx + 1
            }
            return runs
        }

        private fun emitRepeatGestures(
            pxBuf: ArrayList<Float>,
            pyBuf: ArrayList<Float>,
            ptBuf: ArrayList<Int>,
            cx: Float,
            cy: Float,
            startTime: Int,
            extraHits: Int,
            paceScale: Float,
            pollMs: Int,
            random: Random,
            kw: Float
        ): Int {
            var t = startTime
            val style = when (random.nextInt(3)) {
                0 -> RepeatStyle.DWELL
                1 -> RepeatStyle.CIRCLE
                else -> RepeatStyle.OUT_AND_BACK
            }
            repeat(extraHits) {
                when (style) {
                    RepeatStyle.DWELL -> {
                        val dwellMs = ((145 + random.nextInt(70)) * paceScale).roundToInt()
                        t += dwellMs
                        pxBuf.add(cx)
                        pyBuf.add(cy)
                        ptBuf.add(t)
                    }
                    RepeatStyle.CIRCLE -> {
                        val radius = (0.24f + random.nextFloat() * 0.08f) * kw
                        val circleMs = max(pollMs * 6, (132f * paceScale).roundToInt())
                        val steps = max(8, (circleMs.toFloat() / pollMs).roundToInt())
                        val dir = if (random.nextBoolean()) 1f else -1f
                        val phase = random.nextFloat() * 2f * PI.toFloat()
                        val cosP = cos(phase)
                        val sinP = sin(phase)
                        for (s in 1..steps) {
                            val angle = dir * 2f * PI.toFloat() * s / steps
                            val lx = radius * (1f - cos(angle))
                            val ly = radius * sin(angle)
                            val rx = lx * cosP - ly * sinP
                            val ry = lx * sinP + ly * cosP
                            t += max(4, (circleMs.toFloat() / steps).roundToInt())
                            pxBuf.add(cx + rx)
                            pyBuf.add(cy + ry)
                            ptBuf.add(t)
                        }
                    }
                    RepeatStyle.OUT_AND_BACK -> {
                        val dist = (0.34f + random.nextFloat() * 0.16f) * kw
                        val angle = random.nextFloat() * 2f * PI.toFloat()
                        val dx = dist * cos(angle)
                        val dy = dist * sin(angle)
                        val half = max(4, (56f * paceScale / pollMs).roundToInt())
                        for (s in 1..half) {
                            val u = s.toFloat() / half
                            t += max(4, pollMs)
                            pxBuf.add(cx + dx * u)
                            pyBuf.add(cy + dy * u)
                            ptBuf.add(t)
                        }
                        for (s in half - 1 downTo 0) {
                            val u = s.toFloat() / half
                            t += max(4, pollMs)
                            pxBuf.add(cx + dx * u)
                            pyBuf.add(cy + dy * u)
                            ptBuf.add(t)
                        }
                    }
                }
            }
            return t
        }

        private fun thumbPullShift(
            px: Float,
            py: Float,
            thumb: GlideThumb,
            pull: Float,
            comfortable: Float,
            softness: Float
        ): Pair<Float, Float> {
            val dx = thumb.rootX - px
            val dy = thumb.rootY - py
            val distance = sqrt(dx * dx + dy * dy)
            if (distance < 1e-3f || thumb.screenWidth <= 0f) return 0f to 0f
            val beyond = distance / thumb.screenWidth - comfortable
            if (beyond <= 0f) return 0f to 0f
            val stretch = thumb.screenWidth * beyond * beyond / (beyond + softness)
            val mag = pull * stretch
            return (mag * dx / distance) to (mag * dy / distance)
        }

        private fun toPath(xs: ArrayList<Float>, ys: ArrayList<Float>, ts: ArrayList<Int>): GlidePath =
            GlidePath(
                FloatArray(xs.size) { xs[it] },
                FloatArray(ys.size) { ys[it] },
                IntArray(ts.size) { ts[it] }
            )

        private fun uniform(random: Random, lo: Float, hi: Float): Float =
            lo + random.nextFloat() * (hi - lo)

        private fun clampedGaussian(random: Random, maxAbs: Float): Float =
            random.nextGaussian().toFloat().coerceIn(-maxAbs, maxAbs)
    }

    private class AdaptedProfiles(
        val adaptedA: GlideProfile,
        val adaptedB: GlideProfile,
        val adaptedC: List<GlideProfile>
    ) {
        fun forVariant(finger: FingerStyle, variant: LayoutVariant): GlideProfile = when (finger) {
            FingerStyle.FINGER_A -> adaptedA
            FingerStyle.FINGER_B -> adaptedB
            FingerStyle.FINGER_C -> adaptedC[variant.id]
        }
    }

    private class LatticeExtractor(
        private val model: GlideModel,
        private val grammar: GlideGrammar?
    ) {
        val baseParams = GlideParameters()
        private val thumbParams = GlideParameters.forThumb()
        private val trace = GlideTrace()
        private val anchors = GlideAnchors(baseParams)
        private val search = GlideSearch(model, baseParams)
        private val stdMatcher = GlideMatcher(baseParams)
        private val thumbMatcher = GlideMatcher(thumbParams)
        private val letters = ByteArray(GlideSearch.MAX_LETTERS)
        private val preGramCost = FloatArray(GlideSearch.MAX_RESULTS)
        private val totalCost = FloatArray(GlideSearch.MAX_RESULTS)
        private val shapeBuf = FloatArray(GlideSearch.MAX_RESULTS)
        private val rest075Buf = FloatArray(GlideSearch.MAX_RESULTS)
        private val restBaseBuf = FloatArray(GlideSearch.MAX_RESULTS)
        private val rest135Buf = FloatArray(GlideSearch.MAX_RESULTS)

        var maxVerifyDiff = 0f
            private set
        var lastTraceLnSpeed = 0f
            private set
        var lastValidPoolSize = 0
            private set

        fun extractTopK(
            path: GlidePath,
            variant: LayoutVariant,
            profile: GlideProfile?,
            context: GlideContext,
            useGram: Boolean,
            targetKeys: String,
            targetText: String,
            topK: Int = TOP_K
        ): List<CandidateLatticeRow> {
            val thumb = variant.thumb
            val pull = if (thumb == null) 0f else profile?.effectiveThumbPull ?: GlideParameters.DEFAULT_THUMB_PULL
            if (!trace.load(path, variant.layout, thumb, pull)) return emptyList()
            lastTraceLnSpeed = trace.lnSpeed
            anchors.load(trace, profile)
            search.run(anchors, context, profile)

            val sorted = (0 until search.resultCount).sortedBy { search.resultCost[it] }
            val pool = ArrayList<Int>(min(sorted.size, baseParams.matchCount))
            val auxReserve = min(MIN_AUX_CANDIDATES, baseParams.matchCount)
            val nonAuxLimit = baseParams.matchCount - auxReserve
            val deferred = ArrayList<Int>(auxReserve)
            var auxCount = 0
            for (i in sorted) {
                val isAux = search.resultHasAux[i]
                if (isAux) {
                    if (pool.size < baseParams.matchCount) {
                        pool += i
                        auxCount++
                    }
                } else if (pool.size - auxCount < nonAuxLimit) {
                    pool += i
                } else if (deferred.size < auxReserve) {
                    deferred += i
                }
                if (pool.size >= baseParams.matchCount && auxCount >= auxReserve) break
            }
            for (i in deferred) {
                if (pool.size >= baseParams.matchCount) break
                pool += i
            }

            val activeMatcher = if (thumb != null) thumbMatcher else stdMatcher
            val activeParams = if (thumb != null) thumbParams else baseParams
            activeMatcher.load(trace, profile)
            val origRestW = activeParams.auxRestWeight
            val origEchoRestW = activeParams.auxEchoEndRestWeight

            val valid = ArrayList<Int>(pool.size)
            for (i in pool) {
                val count = search.letters(i, letters)
                val shape = activeMatcher.cost(letters, count)
                if (shape >= Float.MAX_VALUE) continue
                val beforeAux = if (search.resultHasAux[i]) search.lettersBeforeAux(i) else 0
                val auxMask = if (beforeAux != 0) search.auxMask(i) else 0
                val rBase = activeMatcher.restCost(letters, count, beforeAux, auxMask)
                val r075: Float
                val r135: Float
                if (beforeAux != 0 || auxMask != 0) {
                    activeParams.auxRestWeight = origRestW * 0.75f
                    activeParams.auxEchoEndRestWeight = origEchoRestW * 0.75f
                    r075 = activeMatcher.restCost(letters, count, beforeAux, auxMask)
                    activeParams.auxRestWeight = origRestW * 1.35f
                    activeParams.auxEchoEndRestWeight = origEchoRestW * 1.35f
                    r135 = activeMatcher.restCost(letters, count, beforeAux, auxMask)
                    activeParams.auxRestWeight = origRestW
                    activeParams.auxEchoEndRestWeight = origEchoRestW
                } else {
                    r075 = 0f
                    r135 = 0f
                }
                shapeBuf[i] = shape
                rest075Buf[i] = r075
                restBaseBuf[i] = rBase
                rest135Buf[i] = r135
                val c = shape + rBase + search.resultLanguage[i] * baseParams.matchLanguageWeight / baseParams.languageWeight
                preGramCost[i] = c
                totalCost[i] = c
                valid += i
            }
            if (valid.isEmpty()) return emptyList()
            lastValidPoolSize = valid.size

            val preRanked = valid.sortedBy { preGramCost[it] }
            val activeGram = if (useGram) grammar else null
            val gramBoundariesByCand = HashMap<Int, List<GramBoundaryObs>>(min(preRanked.size, MAX_GRAMMAR_RESULTS))
            val unscoredByCand = HashMap<Int, Int>()
            val wordsCache = HashMap<Int, List<String>>(preRanked.size)
            val wordKeysCache = HashMap<Int, List<String>>(preRanked.size)

            if (activeGram != null) {
                val grammarCount = min(preRanked.size, MAX_GRAMMAR_RESULTS)
                val prevText = context.previousText
                val p1AuxSyls = IntArray(MAX_GRAMMAR_RESULTS)
                var p1AuxSylCount = 0

                for (rank in 0 until grammarCount) {
                    val idx = preRanked[rank]
                    val ws = search.words(idx)
                    val wks = search.wordKeys(idx)
                    wordsCache[idx] = ws
                    wordKeysCache[idx] = wks
                    if (prevText.isNotEmpty() && ws[0].length == 1) {
                        val key0 = wks[0]
                        if (key0.length >= 3 && key0[0] in 'a'..'z' && key0[1] in 'a'..'z' && key0[2] in 'A'..'Z') {
                            val s = model.syllable(key0[0] - 'a', key0[1] - 'a')
                            if (s >= 0 && (0 until p1AuxSylCount).none { p1AuxSyls[it] == s }) {
                                p1AuxSyls[p1AuxSylCount++] = s
                            }
                        }
                    }
                }

                for (rank in 0 until grammarCount) {
                    val idx = preRanked[rank]
                    val ws = wordsCache[idx]!!
                    val wks = wordKeysCache[idx]!!
                    val bList = ArrayList<GramBoundaryObs>(ws.size)

                    if (prevText.isNotEmpty()) {
                        var syl0 = if (ws[0].length == 1) pureSyllableOf(wks[0]) else -1
                        if (syl0 >= 0 && (0 until p1AuxSylCount).any { p1AuxSyls[it] == syl0 }) {
                            syl0 = -1
                        }
                        val opts = queryBoundaryOptions(activeGram, prevText, ws[0], syl0)
                        val score0 = evalBoundaryScore(opts, baseParams)
                        val (rawSaving0, auxCompFlag0) = computeCompoundObs(prevText, ws[0], wks[0], syl0)
                        bList += GramBoundaryObs(opts, rawSaving0, auxCompFlag0)
                        totalCost[idx] += score0
                        val effSaving0 = rawSaving0 + if (auxCompFlag0 != 0) baseParams.compoundAuxRelief else 0f
                        if (effSaving0 > 0f) {
                            val bridge = (effSaving0 * baseParams.compoundBridgeWeight).coerceIn(0f, baseParams.compoundBridgeCap)
                            totalCost[idx] -= if (score0 >= baseParams.grammarMissingCost) bridge else COMPOUND_GRAM_BLEND * bridge
                        }
                    }

                    var textBefore = (prevText + ws[0]).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
                    for (w in 1 until ws.size) {
                        val word = ws[w]
                        if (textBefore.isNotEmpty()) {
                            val syl = if (word.length == 1) pureSyllableOf(wks[w]) else -1
                            val opts = queryBoundaryOptions(activeGram, textBefore, word, syl)
                            val scoreW = evalBoundaryScore(opts, baseParams)
                            bList += GramBoundaryObs(opts, 0f, 0)
                            totalCost[idx] += scoreW
                        }
                        textBefore = (textBefore + word).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
                    }
                    gramBoundariesByCand[idx] = bList
                }

                val hasPrev = prevText.isNotEmpty()
                for (rank in grammarCount until preRanked.size) {
                    val idx = preRanked[rank]
                    val boundaries = max(0, search.wordCount(idx) - if (hasPrev) 0 else 1)
                    unscoredByCand[idx] = boundaries
                    if (boundaries > 0) totalCost[idx] += boundaries * baseParams.grammarMissingCost
                }
            }

            // Cross-verify against live GlideDecoder so any drift is immediately visible
            val refDecoder = GlideDecoder(model, activeGram, profile, baseParams).also {
                it.thumb = thumb
            }
            val refResults = refDecoder.decode(path, variant.layout, context, topK)
            val refCostByKeys = HashMap<String, Float>(refResults.size * 2)
            for (r in refResults) refCostByKeys[r.keys] = r.cost

            val finalRanked = preRanked.sortedBy { totalCost[it] }
            val chosenIndices = ArrayList<Int>(min(topK, finalRanked.size))
            for (r in 0 until min(topK, finalRanked.size)) {
                chosenIndices += finalRanked[r]
            }
            // If exact target exists in the 64-candidate pool at rank >= topK, place it in the last
            // lattice slot so GPU ListNet/Margin loss receives exact gradient signal without altering top-1/top-4!
            if (chosenIndices.none { search.keys(it) == targetKeys }) {
                val oracleIdx = finalRanked.drop(topK).firstOrNull { search.keys(it) == targetKeys }
                if (oracleIdx != null && chosenIndices.isNotEmpty()) {
                    chosenIndices[chosenIndices.lastIndex] = oracleIdx
                }
            }

            val out = ArrayList<CandidateLatticeRow>(chosenIndices.size)
            for (idx in chosenIndices) {
                val kStr = search.keys(idx)
                val ws = wordsCache[idx] ?: search.words(idx)
                val wks = wordKeysCache[idx] ?: search.wordKeys(idx)
                val textStr = ws.joinToString("")
                val calcCost = totalCost[idx]
                val refCost = refCostByKeys[kStr]
                if (refCost != null) {
                    val diff = abs(refCost - calcCost)
                    if (diff > maxVerifyDiff) maxVerifyDiff = diff
                }
                val authoritativeBaseCost = refCost ?: calcCost

                var aux1 = 0
                var aux2 = 0
                var auxAfterSyl = 0
                var wordFinalAux = 0
                var inlineAux = 0
                var auxBeforeNextWord = 0
                for (w in wks.indices) {
                    val wk = wks[w]
                    val upper = wk.count { it in 'A'..'Z' }
                    if (upper == 0) continue
                    if (upper == 1) aux1++ else if (upper >= 2) aux2++
                    val nonAuxLen = wk.length - upper
                    val endsWithAux = wk.last() in 'A'..'Z'
                    if (endsWithAux) {
                        if (nonAuxLen <= 2) auxAfterSyl++ else wordFinalAux++
                        if (w == 0 && wks.size > 1) auxBeforeNextWord++
                    } else {
                        inlineAux++
                    }
                }
                val auxOneBeforeNextWord = if (
                    wks.size > 1 &&
                    wks[0].length == 3 &&
                    wks[0][0] in 'a'..'z' &&
                    wks[0][1] in 'a'..'z' &&
                    wks[0][2] in 'A'..'Z'
                ) 1 else 0

                out += CandidateLatticeRow(
                    keys = kStr,
                    text = textStr,
                    keyLen = kStr.length,
                    charLen = textStr.length,
                    isExactText = textStr == targetText,
                    isExactKeys = kStr == targetKeys,
                    hasAux = search.resultHasAux[idx],
                    baseCost = authoritativeBaseCost,
                    shapeCost = shapeBuf[idx],
                    restCost075 = rest075Buf[idx],
                    restCostBase = restBaseBuf[idx],
                    restCost135 = rest135Buf[idx],
                    searchLangBase = search.resultLanguage[idx],
                    aux1Count = aux1,
                    aux2Count = aux2,
                    auxAfterSylCount = auxAfterSyl,
                    wordFinalAuxCount = wordFinalAux,
                    inlineAuxCount = inlineAux,
                    auxBeforeNextWordCount = auxBeforeNextWord,
                    auxOneBeforeNextWordCount = auxOneBeforeNextWord,
                    wordCount = wks.size,
                    unscoredGramBoundaries = unscoredByCand[idx] ?: 0,
                    gramBoundaries = gramBoundariesByCand[idx] ?: emptyList()
                )
            }
            return out
        }

        private fun pureSyllableOf(wordKey: String): Int =
            if (wordKey.length == 2 && wordKey[0] in 'a'..'z' && wordKey[1] in 'a'..'z') {
                model.syllable(wordKey[0] - 'a', wordKey[1] - 'a')
            } else -1

        private fun queryBoundaryOptions(
            gram: GlideGrammar,
            ctxText: String,
            word: String,
            pureSyl: Int
        ): List<GramOption> {
            gram.prepareContext(ctxText)
            val opts = ArrayList<GramOption>(4)
            val w0 = gram.queryPrepared(word)
            opts += GramOption(w0, if (w0 > 0f) gram.lastLength else 0, w0 > 0f && gram.lastFullMatch, 0f)
            if (pureSyl >= 0 && word.length == 1) {
                val homs = model.topHomophones(pureSyl)
                val homCosts = model.topHomophoneCosts(pureSyl)
                val primaryChar = word[0]
                val limit = min(homs.size, MAX_GRAMMAR_HOMOPHONES)
                for (h in 0 until limit) {
                    val hc = homCosts[h]
                    if (hc > MAX_GRAMMAR_HOMOPHONE_DELTA) break
                    val ch = homs[h]
                    if (ch == primaryChar) continue
                    val w = gram.queryPrepared(ch.toString())
                    if (w <= 0f) continue
                    opts += GramOption(w, gram.lastLength, gram.lastFullMatch, hc)
                }
            }
            return opts
        }

        private fun evalBoundaryScore(opts: List<GramOption>, p: GlideParameters): Float {
            var best = Float.POSITIVE_INFINITY
            for (o in opts) {
                val gm = if (o.weight <= 0f) {
                    p.grammarMissingCost
                } else {
                    val neutral = when {
                        o.len <= 2 -> p.grammarNeutral2
                        o.len == 3 -> p.grammarNeutral3
                        o.len == 4 -> p.grammarNeutral4
                        else -> p.grammarNeutral5
                    }
                    val raw = (neutral - o.weight) * p.grammarSlope
                    val adj = if (o.fullMatch) raw else raw * 0.5f + p.grammarMissingCost * 0.5f
                    min(adj, p.grammarMissingCost)
                }
                val cand = gm + o.homDelta * HOMOPHONE_GRAMMAR_WEIGHT
                if (cand < best) best = cand
            }
            return if (best.isFinite()) best else p.grammarMissingCost
        }

        private fun computeCompoundObs(
            prevText: String,
            word0: String,
            wordKey0: String,
            pureSyl0: Int
        ): Pair<Float, Int> {
            var bestCompCost = model.findCompoundCost(prevText, word0)
            if (pureSyl0 >= 0 && word0.length == 1) {
                val homs = model.topHomophones(pureSyl0)
                val homCosts = model.topHomophoneCosts(pureSyl0)
                val primaryChar = word0[0]
                val limit = min(homs.size, MAX_GRAMMAR_HOMOPHONES)
                for (h in 0 until limit) {
                    val hc = homCosts[h]
                    if (hc > MAX_GRAMMAR_HOMOPHONE_DELTA) break
                    val ch = homs[h]
                    if (ch == primaryChar) continue
                    val c = model.findCompoundCost(prevText, ch.toString())
                    if (!c.isNaN()) {
                        val candCost = c + hc * HOMOPHONE_GRAMMAR_WEIGHT
                        if (bestCompCost.isNaN() || candCost < bestCompCost) {
                            bestCompCost = candCost
                        }
                    }
                }
            }
            if (bestCompCost.isNaN()) return 0f to 0
            val unigram = effectiveWordKeyCost(wordKey0)
            val rawSavingNoRelief = unigram + COMPOUND_BRIDGE_OFFSET - bestCompCost
            val isExplicitAux1Char = word0.length == 1 && wordKey0.length >= 3 && wordKey0[2] in 'A'..'Z'
            return rawSavingNoRelief to (if (isExplicitAux1Char) 1 else 0)
        }

        private fun effectiveWordKeyCost(wordKey: String): Float {
            var node = 0
            var baseLen = 0
            var firstLower = -1
            var secondLower = -1
            var aux1 = -1
            var aux2 = -1
            for (ch in wordKey) {
                if (ch in 'a'..'z') {
                    val c = ch - 'a'
                    if (baseLen == 0) firstLower = c
                    else if (baseLen == 1) secondLower = c
                    baseLen++
                    if (node >= 0) node = model.child(node, c)
                } else if (ch in 'A'..'Z') {
                    val a = ch - 'A'
                    if (aux1 < 0) aux1 = a
                    else if (aux2 < 0) aux2 = a
                }
            }
            val validWord = node >= 0 && model.isWord(node)
            val baseCost = if (validWord) model.wordCost(node) else COMPOUND_FALLBACK_WORD_COST
            if (aux1 < 0) return baseCost
            if (baseLen == 2) {
                val syl = model.syllable(firstLower, secondLower)
                val auxDelta = if (syl >= 0) {
                    if (aux2 >= 0) twoAuxScoreCost(syl, aux1, aux2)
                    else model.auxFirstCost(syl, aux1).let { if (it.isFinite()) it else 0f }
                } else 0f
                return max(baseCost, baseCost + auxDelta)
            }
            return if (validWord) max(baseCost, MULTI_SYL_AUX_RECENT_FLOOR) else COMPOUND_FALLBACK_WORD_COST
        }

        private fun twoAuxScoreCost(syl: Int, aux1: Int, aux2: Int): Float {
            val start = model.auxFirstRangeStart(syl, aux1)
            if (start < 0) return 0f
            val end = model.auxStart[syl + 1]
            val b1 = aux1.toByte()
            val b2 = aux2.toByte()
            var best = Float.POSITIVE_INFINITY
            for (entry in start until end) {
                if (model.auxFirst[entry] != b1) break
                if (model.auxSecond[entry] == b2) {
                    val c = model.auxScoreCost(entry)
                    if (c < best) best = c
                }
            }
            return if (best.isFinite()) best else 0f
        }
    }

    @Test
    fun exportDevLatticesForColabGpu() {
        val enabled = System.getProperty("glide.exportColab") == "true" ||
            System.getenv("GLIDE_EXPORT_COLAB") == "true"
        Assume.assumeTrue("Pass -Dglide.exportColab=true or GLIDE_EXPORT_COLAB=true to export Wanxiang Dev lattices", enabled)
        val outPath = System.getProperty("glide.exportPath")
            ?: System.getenv("GLIDE_EXPORT_PATH")
            ?: "/tmp/wanxiang_dev_lattices.jsonl.gz"
        val numSeeds = ((System.getProperty("glide.exportSeeds") ?: System.getenv("GLIDE_EXPORT_SEEDS"))?.toIntOrNull()
            ?: DEFAULT_SEEDS).coerceAtLeast(1)

        val model = loadModel()
        Assert.assertTrue("glide_flypy.bin loaded", model.wordCount > 10_000)
        val (grammar, grammarFile) = loadGrammar()
        Assert.assertNotNull("wanxiang-lts-zh-hans.gram must be available for Colab export", grammar)

        val outFile = File(outPath)
        outFile.parentFile?.mkdirs()

        try {
            val profiles = buildAdaptedProfiles()
            val extractor = LatticeExtractor(model, grammar)
            val bp = extractor.baseParams

            var totalTraces = 0
            val trackCounts = IntArray(5)
            val trackExact = IntArray(5)

            GZIPOutputStream(outFile.outputStream().buffered(1 shl 16)).use { gz ->
                BufferedWriter(OutputStreamWriter(gz, StandardCharsets.UTF_8), 1 shl 16).use { writer ->
                    writer.write(buildMetaJson(numSeeds, model.wordCount, grammar != null, bp))
                    writer.newLine()

                    fun emitTrace(
                        track: Int,
                        subtrack: String,
                        itemGroup: String,
                        finger: FingerStyle,
                        variant: LayoutVariant,
                        profile: GlideProfile?,
                        context: GlideContext,
                        useGram: Boolean,
                        hasPause: Boolean,
                        path: GlidePath,
                        targetKeys: String,
                        targetText: String
                    ) {
                        val rows = extractor.extractTopK(
                            path = path,
                            variant = variant,
                            profile = profile,
                            context = context,
                            useGram = useGram,
                            targetKeys = targetKeys,
                            targetText = targetText
                        )
                        if (rows.isEmpty()) return
                        totalTraces++
                        trackCounts[track]++
                        if (rows[0].isExactKeys) trackExact[track]++
                        writer.write(
                            buildTraceJson(
                                track = track,
                                subtrack = subtrack,
                                itemGroup = itemGroup,
                                finger = finger.id,
                                hasPause = hasPause,
                                hasCtx = context.previousText.isNotEmpty() || context.previousSyllable.isNotEmpty(),
                                hasPrevContext = context.previousText.isNotEmpty(),
                                useGram = useGram,
                                isAdapted = profile != null,
                                isThumb = variant.thumb != null,
                                userAuxCost = profile?.auxCost ?: 0f,
                                traceLnSpeed = extractor.lastTraceLnSpeed,
                                validPoolSize = extractor.lastValidPoolSize,
                                targetText = targetText,
                                targetKeys = targetKeys,
                                candidates = rows
                            )
                        )
                        writer.newLine()
                    }

                    for (seedIdx in 0 until numSeeds) {
                        val seedBase = 10_000L + seedIdx * 7_919L
                        for (finger in FingerStyle.values()) {
                            // =========================================================
                            // TRACK 1: Pure Flypy Firewall (DEV ONLY: idx % 5 < 2)
                            // =========================================================
                            run {
                                val rng = Random(seedBase + 1100L + finger.id * 97L)
                                var vc = seedIdx
                                T1A_ALL.forEachIndexed { idx, w ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vc++)
                                    val path = DevSimulator.simulate(w.keys, finger, variant, false, rng)
                                    val group = "T1a:$idx"
                                    emitTrace(1, "T1a_fresh", group, finger, variant, null, DIRECT, false, false, path, w.keys, w.label)
                                    val prof = profiles.forVariant(finger, variant)
                                    emitTrace(1, "T1a_adapted", group, finger, variant, prof, DIRECT, false, false, path, w.keys, w.label)
                                }
                            }
                            run {
                                val rngC = Random(seedBase + 1200L + finger.id * 97L)
                                var vcC = seedIdx
                                T1B_CLAUSES.forEachIndexed { idx, w ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vcC++)
                                    val path = DevSimulator.simulate(w.keys, finger, variant, false, rngC)
                                    val group = "T1b_clause:$idx"
                                    emitTrace(1, "T1b_clause_fresh", group, finger, variant, null, DIRECT, true, false, path, w.keys, w.label)
                                    val prof = profiles.forVariant(finger, variant)
                                    emitTrace(1, "T1b_clause_adapted", group, finger, variant, prof, DIRECT, true, false, path, w.keys, w.label)
                                }

                                val rngS = Random(seedBase + 1300L + finger.id * 97L)
                                var vcS = seedIdx
                                T1B_SENTENCES.forEachIndexed { sIdx, sentence ->
                                    if (!isDev(sIdx)) return@forEachIndexed
                                    check(sIdx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vcS++)
                                    val group = "T1b_sent:$sIdx"
                                    var prevText = ""
                                    var prevSyl = ""
                                    for (w in sentence) {
                                        val path = DevSimulator.simulate(w.keys, finger, variant, false, rngS)
                                        val ctx = GlideContext(GlideAux.Direct, previousSyllable = prevSyl, previousText = prevText)
                                        emitTrace(1, "T1b_sent_fresh", group, finger, variant, null, ctx, true, false, path, w.keys, w.label)
                                        val prof = profiles.forVariant(finger, variant)
                                        emitTrace(1, "T1b_sent_adapted", group, finger, variant, prof, ctx, true, false, path, w.keys, w.label)
                                        prevText = (prevText + w.label).takeLast(6)
                                        prevSyl = w.keys.takeLast(2)
                                    }
                                }
                            }

                            // =========================================================
                            // TRACK 2: 2-Letter Moqi Aux (DEV ONLY: (idx % 12) % 5 < 2)
                            // =========================================================
                            run {
                                val rng0 = Random(seedBase + 2100L + finger.id * 97L)
                                val rngP = Random(seedBase + 2200L + finger.id * 97L)
                                var vc = seedIdx
                                T2_MOQI_2AUX.forEachIndexed { idx, a ->
                                    val localIdx = idx % 12
                                    if (!isDev(localIdx)) return@forEachIndexed
                                    check(localIdx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vc++)
                                    val group = "T2:$localIdx"
                                    val sub0 = when {
                                        a.collidesWithWord -> "T2a_word_coll"
                                        a.collidesWithSyllable -> "T2a_syl_coll"
                                        else -> "T2a_non_coll"
                                    }
                                    val p0 = DevSimulator.simulate(a.keys, finger, variant, false, rng0)
                                    emitTrace(2, sub0, group, finger, variant, null, DIRECT, false, false, p0, a.keys, a.label)
                                    val prof = profiles.forVariant(finger, variant)
                                    emitTrace(2, "T2c_adapted", group, finger, variant, prof, DIRECT, false, false, p0, a.keys, a.label)

                                    val pP = DevSimulator.simulate(a.keys, finger, variant, true, rngP)
                                    emitTrace(2, "T2b_pause", group, finger, variant, null, DIRECT, false, true, pP, a.keys, a.label)
                                }

                                val rngCtx0 = Random(seedBase + 2300L + finger.id * 97L)
                                val rngCtxP = Random(seedBase + 2400L + finger.id * 97L)
                                var vcCtx = seedIdx
                                T2D_CTX_2AUX.forEachIndexed { idx, c ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vcCtx++)
                                    val group = "T2d:$idx"
                                    val ctx = GlideContext(GlideAux.Direct, previousSyllable = c.previousSyllable, previousText = c.previousText)
                                    val p0 = DevSimulator.simulate(c.keys, finger, variant, false, rngCtx0)
                                    emitTrace(2, "T2d_ctx_0ms", group, finger, variant, null, ctx, true, false, p0, c.keys, c.label)
                                    val pP = DevSimulator.simulate(c.keys, finger, variant, true, rngCtxP)
                                    emitTrace(2, "T2d_ctx_pause", group, finger, variant, null, ctx, true, true, pP, c.keys, c.label)
                                }
                            }

                            // =========================================================
                            // TRACK 3: 1-Letter Moqi Aux (DEV ONLY: idx % 5 < 2)
                            // =========================================================
                            run {
                                val rng0 = Random(seedBase + 3100L + finger.id * 97L)
                                val rngP = Random(seedBase + 3200L + finger.id * 97L)
                                var vc = seedIdx
                                T3_MOQI_1AUX.forEachIndexed { idx, w ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vc++)
                                    val group = "T3:$idx"
                                    val p0 = DevSimulator.simulate(w.keys, finger, variant, false, rng0)
                                    emitTrace(3, "T3a_0ms", group, finger, variant, null, DIRECT, false, false, p0, w.keys, w.label)
                                    val prof = profiles.forVariant(finger, variant)
                                    emitTrace(3, "T3c_adapted", group, finger, variant, prof, DIRECT, false, false, p0, w.keys, w.label)

                                    val pP = DevSimulator.simulate(w.keys, finger, variant, true, rngP)
                                    emitTrace(3, "T3b_pause", group, finger, variant, null, DIRECT, false, true, pP, w.keys, w.label)
                                }

                                val rngCtx0 = Random(seedBase + 3300L + finger.id * 97L)
                                val rngCtxP = Random(seedBase + 3400L + finger.id * 97L)
                                var vcCtx = seedIdx
                                T3D_CTX_1AUX.forEachIndexed { idx, c ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vcCtx++)
                                    val group = "T3d:$idx"
                                    val ctx = GlideContext(GlideAux.Direct, previousSyllable = c.previousSyllable, previousText = c.previousText)
                                    val p0 = DevSimulator.simulate(c.keys, finger, variant, false, rngCtx0)
                                    emitTrace(3, "T3d_ctx_0ms", group, finger, variant, null, ctx, true, false, p0, c.keys, c.label)
                                    val pP = DevSimulator.simulate(c.keys, finger, variant, true, rngCtxP)
                                    emitTrace(3, "T3d_ctx_pause", group, finger, variant, null, ctx, true, true, pP, c.keys, c.label)
                                }
                            }

                            // =========================================================
                            // TRACK 4: Inline Aux, Word-Final Aux, Sentences & Chains (DEV ONLY)
                            // =========================================================
                            run {
                                val rng4a0 = Random(seedBase + 4100L + finger.id * 97L)
                                val rng4aP = Random(seedBase + 4150L + finger.id * 97L)
                                var vc4a = seedIdx
                                T4A_MID_WORD_AUX.forEachIndexed { idx, w ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vc4a++)
                                    val group = "T4a:$idx"
                                    val p0 = DevSimulator.simulate(w.keys, finger, variant, false, rng4a0)
                                    emitTrace(4, "T4a_0ms", group, finger, variant, null, DIRECT, true, false, p0, w.keys, w.label)
                                    val prof = profiles.forVariant(finger, variant)
                                    emitTrace(4, "T4a_adapted", group, finger, variant, prof, DIRECT, true, false, p0, w.keys, w.label)

                                    val pP = DevSimulator.simulate(w.keys, finger, variant, true, rng4aP)
                                    emitTrace(4, "T4a_pause", group, finger, variant, null, DIRECT, true, true, pP, w.keys, w.label)
                                }

                                val rng4bP = Random(seedBase + 4200L + finger.id * 97L)
                                val rng4b0 = Random(seedBase + 4250L + finger.id * 97L)
                                var vc4b = seedIdx
                                T4B_FINAL_WORD_AUX.forEachIndexed { idx, w ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vc4b++)
                                    val group = "T4b:$idx"
                                    val pP = DevSimulator.simulate(w.keys, finger, variant, true, rng4bP)
                                    emitTrace(4, "T4b_pause", group, finger, variant, null, DIRECT, false, true, pP, w.keys, w.label)

                                    val p0 = DevSimulator.simulate(w.keys, finger, variant, false, rng4b0)
                                    val prof = profiles.forVariant(finger, variant)
                                    emitTrace(4, "T4b_adapted", group, finger, variant, prof, DIRECT, false, false, p0, w.keys, w.label)
                                }

                                val rng4cP = Random(seedBase + 4300L + finger.id * 97L)
                                val rng4c0 = Random(seedBase + 4350L + finger.id * 97L)
                                var vc4c = seedIdx
                                T4C_INLINE_SENTENCES.forEachIndexed { idx, w ->
                                    if (!isDev(idx)) return@forEachIndexed
                                    check(idx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vc4c++)
                                    val group = "T4c:$idx"
                                    val pP = DevSimulator.simulate(w.keys, finger, variant, true, rng4cP)
                                    emitTrace(4, "T4c_pause", group, finger, variant, null, DIRECT, true, true, pP, w.keys, w.label)

                                    val p0 = DevSimulator.simulate(w.keys, finger, variant, false, rng4c0)
                                    val prof = profiles.forVariant(finger, variant)
                                    emitTrace(4, "T4c_adapted", group, finger, variant, prof, DIRECT, true, false, p0, w.keys, w.label)
                                }

                                val rng4dP = Random(seedBase + 4400L + finger.id * 97L)
                                val rng4d0 = Random(seedBase + 4450L + finger.id * 97L)
                                var vc4d = seedIdx
                                T4D_CHAINS.forEachIndexed { cIdx, chain ->
                                    if (!isDev(cIdx)) return@forEachIndexed
                                    check(cIdx % 5 < 2)
                                    val variant = DevSimulator.variantFor(finger, vc4d++)
                                    val group = "T4d:$cIdx"

                                    run {
                                        val comp = GlideComposition()
                                        var sig = ""
                                        var prevText = ""
                                        for (step in chain) {
                                            val hasAux = step.keys.any { it in 'A'..'Z' }
                                            val path = DevSimulator.simulate(step.keys, finger, variant, hasAux, rng4dP)
                                            val ctx = comp.context(sig, GlideAux.Direct, prevText)
                                            emitTrace(4, "T4d_pause", group, finger, variant, null, ctx, true, hasAux, path, step.keys, step.label)
                                            val nextSig = sig + step.keys
                                            comp.onGlide(sig, GlideResult(step.keys, step.label, 0f, 1f), nextSig)
                                            sig = nextSig
                                            prevText = (prevText + step.label).takeLast(6)
                                        }
                                    }
                                    run {
                                        val comp = GlideComposition()
                                        var sig = ""
                                        var prevText = ""
                                        val prof = profiles.forVariant(finger, variant)
                                        for (step in chain) {
                                            val path = DevSimulator.simulate(step.keys, finger, variant, false, rng4d0)
                                            val ctx = comp.context(sig, GlideAux.Direct, prevText)
                                            emitTrace(4, "T4d_adapted", group, finger, variant, prof, ctx, true, false, path, step.keys, step.label)
                                            val nextSig = sig + step.keys
                                            comp.onGlide(sig, GlideResult(step.keys, step.label, 0f, 1f), nextSig)
                                            sig = nextSig
                                            prevText = (prevText + step.label).takeLast(6)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            println(
                String.format(
                    Locale.US,
                    "Exported %d DEV-ONLY traces (%d seeds, %.2f MB, maxCostDiff=%.6f) -> %s\n" +
                        "  T1=%d (%.1f%%) | T2=%d (%.1f%%) | T3=%d (%.1f%%) | T4=%d (%.1f%%)",
                    totalTraces,
                    numSeeds,
                    outFile.length() / (1024.0 * 1024.0),
                    extractor.maxVerifyDiff,
                    outFile.absolutePath,
                    trackCounts[1], 100.0 * trackExact[1] / max(1, trackCounts[1]),
                    trackCounts[2], 100.0 * trackExact[2] / max(1, trackCounts[2]),
                    trackCounts[3], 100.0 * trackExact[3] / max(1, trackCounts[3]),
                    trackCounts[4], 100.0 * trackExact[4] / max(1, trackCounts[4])
                )
            )
            Assert.assertTrue("exported >= 1000 dev traces", totalTraces >= 1000)
            Assert.assertTrue("cost reconstruction matches GlideDecoder (<1e-3)", extractor.maxVerifyDiff < 1e-3f)
        } finally {
            grammarFile?.close()
        }
    }

    private fun buildAdaptedProfiles(): AdaptedProfiles {
        fun trainOne(finger: FingerStyle, variant: LayoutVariant, seed: Long): GlideProfile {
            val profile = if (variant.thumb != null) GlideProfile().forThumb() else GlideProfile()
            val rng = Random(seed)
            for (r in 0 until 24) {
                val auxKeys = TRAIN_AUX[r % TRAIN_AUX.size]
                val auxPath = DevSimulator.simulate(auxKeys, finger, variant, false, rng)
                profile.observe(auxPath, variant.layout, auxKeys, true, 0.9f, variant.thumb)
                for (j in 0 until 3) {
                    val pureKeys = TRAIN_PURE[(r * 3 + j) % TRAIN_PURE.size]
                    val purePath = DevSimulator.simulate(pureKeys, finger, variant, false, rng)
                    profile.observe(purePath, variant.layout, pureKeys, true, 0.9f, variant.thumb)
                }
            }
            return profile
        }
        return AdaptedProfiles(
            adaptedA = trainOne(FingerStyle.FINGER_A, DevSimulator.standardVariant, 9001L),
            adaptedB = trainOne(FingerStyle.FINGER_B, DevSimulator.standardVariant, 9002L),
            adaptedC = DevSimulator.thumbVariants.mapIndexed { idx, v ->
                trainOne(FingerStyle.FINGER_C, v, 9100L + idx)
            }
        )
    }

    private fun buildMetaJson(
        seeds: Int,
        modelWords: Int,
        grammarLoaded: Boolean,
        p: GlideParameters
    ): String = buildString(512) {
        append("{\"meta\":true,\"split\":\"DEV_40PCT_ONLY\",\"seeds\":")
        append(seeds)
        append(",\"modelWords\":")
        append(modelWords)
        append(",\"grammarLoaded\":")
        append(grammarLoaded)
        append(",\"baseParams\":{")
        append("\"languageWeight\":").append(fmt(p.languageWeight))
        append(",\"matchLanguageWeight\":").append(fmt(p.matchLanguageWeight))
        append(",\"auxRestWeight\":").append(fmt(p.auxRestWeight))
        append(",\"auxEchoEndRestWeight\":").append(fmt(p.auxEchoEndRestWeight))
        append(",\"auxAfterSyllableCost\":").append(fmt(p.auxAfterSyllableCost))
        append(",\"auxAfterWordCost\":").append(fmt(p.auxAfterWordCost))
        append(",\"auxInWordVerifiedCost\":").append(fmt(p.auxInWordVerifiedCost))
        append(",\"auxBeforeNextWordCost\":").append(fmt(p.auxBeforeNextWordCost))
        append(",\"auxOneBeforeNextWordExtra\":").append(fmt(p.auxOneBeforeNextWordExtra))
        append(",\"auxOneLetterCost\":").append(fmt(p.auxOneLetterCost))
        append(",\"grammarNeutral2\":").append(fmt(p.grammarNeutral2))
        append(",\"grammarNeutral3\":").append(fmt(p.grammarNeutral3))
        append(",\"grammarNeutral4\":").append(fmt(p.grammarNeutral4))
        append(",\"grammarNeutral5\":").append(fmt(p.grammarNeutral5))
        append(",\"grammarSlope\":").append(fmt(p.grammarSlope))
        append(",\"grammarMissingCost\":").append(fmt(p.grammarMissingCost))
        append(",\"compoundBridgeWeight\":").append(fmt(p.compoundBridgeWeight))
        append(",\"compoundBridgeCap\":").append(fmt(p.compoundBridgeCap))
        append(",\"compoundAuxRelief\":").append(fmt(p.compoundAuxRelief))
        append(",\"temperature\":").append(fmt(p.temperature))
        append("}}")
    }

    private fun buildTraceJson(
        track: Int,
        subtrack: String,
        itemGroup: String,
        finger: Int,
        hasPause: Boolean,
        hasCtx: Boolean,
        hasPrevContext: Boolean,
        useGram: Boolean,
        isAdapted: Boolean,
        isThumb: Boolean,
        userAuxCost: Float,
        traceLnSpeed: Float,
        validPoolSize: Int,
        targetText: String,
        targetKeys: String,
        candidates: List<CandidateLatticeRow>
    ): String = buildString(2560) {
        append("{\"track\":").append(track)
        append(",\"subtrack\":\"").append(esc(subtrack)).append('"')
        append(",\"itemGroup\":\"").append(esc(itemGroup)).append('"')
        append(",\"finger\":").append(finger)
        append(",\"hasPause\":").append(hasPause)
        append(",\"hasCtx\":").append(hasCtx)
        append(",\"hasPrevContext\":").append(hasPrevContext)
        append(",\"useGram\":").append(useGram)
        append(",\"isAdapted\":").append(isAdapted)
        append(",\"isThumb\":").append(isThumb)
        append(",\"userAuxCost\":").append(fmt(userAuxCost))
        append(",\"traceLnSpeed\":").append(fmt(traceLnSpeed))
        append(",\"validPoolSize\":").append(validPoolSize)
        append(",\"targetText\":\"").append(esc(targetText)).append('"')
        append(",\"targetKeys\":\"").append(esc(targetKeys)).append('"')
        append(",\"candidates\":[")
        candidates.forEachIndexed { idx, c ->
            if (idx > 0) append(',')
            append("{\"keys\":\"").append(esc(c.keys)).append('"')
            append(",\"text\":\"").append(esc(c.text)).append('"')
            append(",\"keyLen\":").append(c.keyLen)
            append(",\"charLen\":").append(c.charLen)
            append(",\"isExactText\":").append(c.isExactText)
            append(",\"isExactKeys\":").append(c.isExactKeys)
            append(",\"hasAux\":").append(c.hasAux)
            append(",\"baseCost\":").append(fmt(c.baseCost))
            append(",\"shapeCost\":").append(fmt(c.shapeCost))
            append(",\"restCost075\":").append(fmt(c.restCost075))
            append(",\"restCostBase\":").append(fmt(c.restCostBase))
            append(",\"restCost135\":").append(fmt(c.restCost135))
            append(",\"searchLangBase\":").append(fmt(c.searchLangBase))
            append(",\"aux1Count\":").append(c.aux1Count)
            append(",\"aux2Count\":").append(c.aux2Count)
            append(",\"auxAfterSylCount\":").append(c.auxAfterSylCount)
            append(",\"wordFinalAuxCount\":").append(c.wordFinalAuxCount)
            append(",\"inlineAuxCount\":").append(c.inlineAuxCount)
            append(",\"auxBeforeNextWordCount\":").append(c.auxBeforeNextWordCount)
            append(",\"auxOneBeforeNextWordCount\":").append(c.auxOneBeforeNextWordCount)
            append(",\"wordCount\":").append(c.wordCount)
            append(",\"unscoredGramBoundaries\":").append(c.unscoredGramBoundaries)
            append(",\"gramBoundaries\":[")
            c.gramBoundaries.forEachIndexed { bIdx, b ->
                if (bIdx > 0) append(',')
                append("{\"cs\":").append(fmt(b.compoundSaving))
                append(",\"ac\":").append(b.auxCompFlag)
                append(",\"opts\":[")
                b.options.forEachIndexed { oIdx, o ->
                    if (oIdx > 0) append(',')
                    append('[')
                    append(fmt(o.weight)).append(',')
                    append(o.len).append(',')
                    append(if (o.fullMatch) 1 else 0).append(',')
                    append(fmt(o.homDelta))
                    append(']')
                }
                append("]}")
            }
            append("]}")
        }
        append("]}")
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.5f", v)

    private fun esc(s: String): String = buildString(s.length + 4) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun loadModel(): GlideModel {
        val candidates = listOf(
            File("src/main/res/raw/glide_flypy.bin"),
            File("app/src/main/res/raw/glide_flypy.bin")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("glide_flypy.bin not found from cwd=${File(".").absolutePath}")
        return file.inputStream().buffered().use { GlideModel.load(it) }
    }

    private fun loadGrammar(): Pair<GlideGrammar?, RandomAccessFile?> {
        val path = System.getProperty("glide.gramPath") ?: GRAMMAR_PATH
        val file = File(path)
        if (!file.isFile) return null to null
        val raf = RandomAccessFile(file, "r")
        val mapped = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())
        val grammar = GlideGrammar.open(mapped)
        if (grammar == null) {
            raf.close()
            return null to null
        }
        return grammar to raf
    }

    companion object {
        private const val TOP_K = 20
        private const val DEFAULT_SEEDS = 24
        private const val MAX_GRAMMAR_RESULTS = 16
        private const val MIN_AUX_CANDIDATES = 8
        private const val MAX_GRAMMAR_HOMOPHONES = 3
        private const val MAX_GRAMMAR_HOMOPHONE_DELTA = 2.0f
        private const val HOMOPHONE_GRAMMAR_WEIGHT = 0.70f
        private const val MULTI_SYL_AUX_RECENT_FLOOR = 7.5f
        private const val COMPOUND_FALLBACK_WORD_COST = 7.5f
        private const val COMPOUND_BRIDGE_OFFSET = 1.8f
        private const val COMPOUND_GRAM_BLEND = 0.45f

        private val DIRECT = GlideContext(GlideAux.Direct)

        private const val GRAMMAR_PATH =
            "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/1c30b631-9813-4e82-acee-294269804343/scratch/wanxiang-lts-zh-hans.gram"

        /** Exact 40% Dev / 60% Held-Out split matching `GlideMultiFingerBenchmark.splitFor` */
        private fun isDev(index: Int): Boolean = index % 5 < 2

        private val T1A_ALL = listOf(
            WordEntry("er", "而"), WordEntry("ui", "是"), WordEntry("de", "的"),
            WordEntry("fg", "疯"), WordEntry("jk", "经"), WordEntry("sd", "赛"),
            WordEntry("rf", "人"), WordEntry("tg", "疼"), WordEntry("yh", "杨"),
            WordEntry("uj", "山"), WordEntry("nm", "年"), WordEntry("yu", "与"),
            WordEntry("re", "热"), WordEntry("iu", "出"), WordEntry("gf", "跟"),
            WordEntry("wo", "我"), WordEntry("ni", "你"), WordEntry("ta", "他"),
            WordEntry("bu", "不"), WordEntry("zd", "在"), WordEntry("yz", "有"),
            WordEntry("qu", "去"), WordEntry("ld", "来"), WordEntry("hc", "好"),
            WordEntry("le", "了"),
            WordEntry("uuru", "输入"), WordEntry("llge", "两个"), WordEntry("kkdm", "快点"),
            WordEntry("buui", "不是"), WordEntry("ybww", "因为"), WordEntry("gssi", "公司"),
            WordEntry("wwle", "为了"), WordEntry("yixx", "一下"), WordEntry("iifj", "吃饭"),
            WordEntry("guui", "故事"),
            WordEntry("nihc", "你好"), WordEntry("jbtm", "今天"), WordEntry("vege", "这个"),
            WordEntry("vidc", "知道"), WordEntry("keyi", "可以"), WordEntry("womf", "我们"),
            WordEntry("ufme", "什么"), WordEntry("gszo", "工作"), WordEntry("xpxp", "谢谢"),
            WordEntry("vsgo", "中国"), WordEntry("qiui", "其实"), WordEntry("uihz", "时候"),
            WordEntry("wfti", "问题"), WordEntry("djui", "但是"), WordEntry("soyi", "所以"),
            WordEntry("rugo", "如果"), WordEntry("uijm", "时间"),
            WordEntry("buvidc", "不知道"), WordEntry("jquiuo", "就是说"), WordEntry("zfmeyh", "怎么样"),
            WordEntry("mwgrxi", "没关系"), WordEntry("uurufa", "输入法"), WordEntry("mwwfti", "没问题"),
            WordEntry("yzyisi", "有意思"), WordEntry("buhcyisi", "不好意思")
        )

        private val T1B_CLAUSES = listOf(
            WordEntry("niiilema", "你吃了吗"), WordEntry("wobuvidc", "我不知道"),
            WordEntry("jbtmtmqi", "今天天气"), WordEntry("nizdgjma", "你在干嘛"),
            WordEntry("woyejtde", "我也觉得"), WordEntry("vegewfti", "这个问题"),
            WordEntry("ufmeuihz", "什么时候"), WordEntry("keyibhwo", "可以帮我"),
            WordEntry("mwyzgrxi", "没有关系"), WordEntry("yiqiquba", "一起去吧"),
            WordEntry("xpxpnile", "谢谢你了"), WordEntry("vfdejxde", "真的假的"),
            WordEntry("womfyiqi", "我们一起"), WordEntry("buyskeqi", "不用客气"),
            WordEntry("jbtmwjuh", "今天晚上"), WordEntry("woxlxtxi", "我想学习")
        )

        private val T1B_SENTENCES = listOf(
            listOf(
                WordEntry("nihc", "你好"), WordEntry("jbtm", "今天"), WordEntry("tmqi", "天气"),
                WordEntry("vf", "真"), WordEntry("buco", "不错"), WordEntry("womf", "我们"),
                WordEntry("iuqu", "出去"), WordEntry("ba", "吧")
            ),
            listOf(
                WordEntry("vege", "这个"), WordEntry("wfti", "问题"), WordEntry("wo", "我"),
                WordEntry("yijk", "已经"), WordEntry("kj", "看"), WordEntry("go", "过"),
                WordEntry("le", "了"), WordEntry("qiui", "其实")
            ),
            listOf(
                WordEntry("wjuh", "晚上"), WordEntry("xl", "想"), WordEntry("ii", "吃"),
                WordEntry("ufme", "什么"), WordEntry("hogo", "火锅"), WordEntry("hove", "或者"),
                WordEntry("uckc", "烧烤"), WordEntry("keyi", "可以")
            ),
            listOf(
                WordEntry("uzji", "手机"), WordEntry("dmii", "电池"), WordEntry("kk", "快"),
                WordEntry("mwyz", "没有"), WordEntry("le", "了"), WordEntry("xm", "先"),
                WordEntry("ys", "用"), WordEntry("dmnc", "电脑")
            ),
            listOf(
                WordEntry("mktm", "明天"), WordEntry("uhwu", "上午"), WordEntry("uijm", "时间"),
                WordEntry("bijn", "比较"), WordEntry("jb", "紧"), WordEntry("xxwu", "下午"),
                WordEntry("kdhv", "开会"), WordEntry("zfmeyh", "怎么样")
            ),
            listOf(
                WordEntry("fwih", "非常"), WordEntry("gjxp", "感谢"), WordEntry("ni", "你"),
                WordEntry("bh", "帮"), WordEntry("wo", "我"), WordEntry("jpjt", "解决"),
                WordEntry("vege", "这个"), WordEntry("mafj", "麻烦")
            ),
            listOf(
                WordEntry("vzmo", "周末"), WordEntry("rugo", "如果"), WordEntry("bu", "不"),
                WordEntry("xxyu", "下雨"), WordEntry("womf", "我们"), WordEntry("qu", "去"),
                WordEntry("gsyr", "公园"), WordEntry("kj", "看")
            ),
            listOf(
                WordEntry("vege", "这个"), WordEntry("uurufa", "输入法"), WordEntry("ys", "用"),
                WordEntry("qild", "起来"), WordEntry("hf", "很"), WordEntry("fhbm", "方便"),
                WordEntry("sudu", "速度"), WordEntry("kk", "快")
            ),
            listOf(
                WordEntry("zvjb", "最近"), WordEntry("gszo", "工作"), WordEntry("bijn", "比较"),
                WordEntry("mh", "忙"), WordEntry("djui", "但是"), WordEntry("hd", "还"),
                WordEntry("yc", "要"), WordEntry("vuyi", "注意")
            ),
            listOf(
                WordEntry("mwtm", "每天"), WordEntry("jmii", "坚持"), WordEntry("xtxi", "学习"),
                WordEntry("yihv", "一会"), WordEntry("mjmj", "慢慢"), WordEntry("jq", "就"),
                WordEntry("hv", "会"), WordEntry("xigr", "习惯")
            )
        )

        private val T2_MOQI_2AUX = listOf(
            AuxEntry("niUB", "尼", false, false),
            AuxEntry("niDB", "泥", false, false),
            AuxEntry("niFR", "拟", false, false),
            AuxEntry("uiOZ", "是", false, false),
            AuxEntry("uiOC", "时", false, false),
            AuxEntry("uiAL", "十", false, false),
            AuxEntry("jbRB", "金", false, false),
            AuxEntry("viKB", "只", false, false),
            AuxEntry("woFT", "握", false, false),
            AuxEntry("gwSK", "给", false, false),
            AuxEntry("uoYX", "说", false, false),
            AuxEntry("hdZB", "还", false, false),
            AuxEntry("niRX", "你", true, false),
            AuxEntry("deRX", "德", true, false),
            AuxEntry("hcNZ", "好", true, false),
            AuxEntry("viUY", "支", true, false),
            AuxEntry("deBU", "的", true, false),
            AuxEntry("deRC", "得", true, false),
            AuxEntry("deTY", "地", true, false),
            AuxEntry("uiGY", "事", true, false),
            AuxEntry("dcNU", "岛", true, false),
            AuxEntry("tmKU", "田", true, false),
            AuxEntry("tmDX", "添", true, false),
            AuxEntry("woDN", "涡", true, false),
            AuxEntry("buLE", "部", true, true),
            AuxEntry("buVU", "步", true, true),
            AuxEntry("hcKK", "号", true, true),
            AuxEntry("hcWU", "豪", true, true),
            AuxEntry("dcZZ", "道", true, true),
            AuxEntry("dcDM", "盗", true, true),
            AuxEntry("maVA", "马", true, true),
            AuxEntry("jbZJ", "进", true, true),
            AuxEntry("xrZE", "选", true, true),
            AuxEntry("wwLD", "为", true, true),
            AuxEntry("jiGE", "即", true, true),
            AuxEntry("naVE", "那", true, true)
        )

        private val T2D_CTX_2AUX = listOf(
            ContextEntry("这件", "jm", "uiGY", "事"),
            ContextEntry("我觉", "jt", "deRC", "得"),
            ContextEntry("悄悄", "qn", "deTY", "地"),
            ContextEntry("第一", "yi", "buVU", "步"),
            ContextEntry("俱乐", "le", "buLE", "部"),
            ContextEntry("全", "qr", "buLE", "部"),
            ContextEntry("海南", "nj", "dcNU", "岛"),
            ContextEntry("小", "xn", "dcNU", "岛"),
            ContextEntry("不知", "vi", "dcZZ", "道"),
            ContextEntry("水", "uv", "niDB", "泥"),
            ContextEntry("模", "mo", "niFR", "拟"),
            ContextEntry("手机", "ji", "hcKK", "号"),
            ContextEntry("一匹", "pi", "maVA", "马"),
            ContextEntry("有把", "ba", "woFT", "握"),
            ContextEntry("漩", "xr", "woDN", "涡"),
            ContextEntry("道", "dc", "deRX", "德"),
            ContextEntry("当", "dh", "uiOC", "时"),
            ContextEntry("立", "li", "jiGE", "即")
        )

        private val T3_MOQI_1AUX = listOf(
            WordEntry("hdD", "海"), WordEntry("ycC", "药"), WordEntry("daA", "大"),
            WordEntry("jmM", "间"), WordEntry("nmM", "粘"), WordEntry("rhH", "穰"),
            WordEntry("xtX", "学"), WordEntry("uiG", "事"), WordEntry("uiO", "是"),
            WordEntry("uiA", "十"), WordEntry("deB", "的"), WordEntry("deR", "得"),
            WordEntry("deT", "地"), WordEntry("buA", "不"), WordEntry("buL", "部"),
            WordEntry("buV", "步"), WordEntry("niR", "你"), WordEntry("niU", "尼"),
            WordEntry("niD", "泥"), WordEntry("niF", "拟"), WordEntry("hcK", "号"),
            WordEntry("hcN", "好"), WordEntry("dcZ", "道"), WordEntry("dcN", "岛"),
            WordEntry("maV", "马"), WordEntry("rfP", "人"), WordEntry("viK", "只"),
            WordEntry("goK", "国"), WordEntry("xlM", "想"), WordEntry("yiK", "已")
        )

        private val T3D_CTX_1AUX = listOf(
            ContextEntry("这件", "jm", "uiG", "事"),
            ContextEntry("我觉", "jt", "deR", "得"),
            ContextEntry("悄悄", "qn", "deT", "地"),
            ContextEntry("第一", "yi", "buV", "步"),
            ContextEntry("俱乐", "le", "buL", "部"),
            ContextEntry("不知", "vi", "dcZ", "道"),
            ContextEntry("海南", "nj", "dcN", "岛"),
            ContextEntry("水", "uv", "niD", "泥"),
            ContextEntry("手机", "ji", "hcK", "号"),
            ContextEntry("一匹", "pi", "maV", "马"),
            ContextEntry("上", "uh", "hdD", "海"),
            ContextEntry("吃", "ii", "ycC", "药"),
            ContextEntry("时", "ui", "jmM", "间"),
            ContextEntry("中", "vs", "goK", "国"),
            ContextEntry("同", "ts", "xtX", "学"),
            ContextEntry("很", "hf", "daA", "大")
        )

        private val T4A_MID_WORD_AUX = listOf(
            WordEntry("xtXxi", "学习"), WordEntry("xtXZxi", "学习"),
            WordEntry("uiGjm", "事件"), WordEntry("uiGYjm", "事件"),
            WordEntry("uiOjm", "时间"), WordEntry("taNde", "她的"),
            WordEntry("taBde", "它的"), WordEntry("naKge", "哪个"),
            WordEntry("viUui", "知识"), WordEntry("viFdc", "指导"),
            WordEntry("uiBji", "实际"), WordEntry("jiPui", "及时"),
            WordEntry("deRdc", "得到"), WordEntry("niRhc", "你好"),
            WordEntry("buLmf", "部门"), WordEntry("hdZzi", "孩子")
        )

        private val T4B_FINAL_WORD_AUX = listOf(
            WordEntry("xtxiV", "学习"), WordEntry("xtxiVD", "学习"),
            WordEntry("uijmR", "事件"), WordEntry("uijmRN", "事件"),
            WordEntry("uijmM", "时间"), WordEntry("uijmMO", "时间"),
            WordEntry("nihcN", "你好"), WordEntry("jbtmA", "今天"),
            WordEntry("wftiO", "问题"), WordEntry("gszoR", "工作"),
            WordEntry("vidcZ", "知道"), WordEntry("vegeR", "这个")
        )

        private val T4C_INLINE_SENTENCES = listOf(
            WordEntry("woxtXxi", "我学习"), WordEntry("woxlxtXxi", "我想学习"),
            WordEntry("vegeuiGjm", "这个事件"), WordEntry("vegeuiOjm", "这个时间"),
            WordEntry("jbtmxtXxi", "今天学习"), WordEntry("womfxtXxi", "我们学习"),
            WordEntry("niuiOufme", "你是什么"), WordEntry("wodeuiG", "我的事"),
            WordEntry("wodeuiGY", "我的事"), WordEntry("diyibuV", "第一步"),
            WordEntry("diyibuVU", "第一步"), WordEntry("vejmuiG", "这件事"),
            WordEntry("vejmuiGY", "这件事"), WordEntry("womfuiGjm", "我们事件")
        )

        private val T4D_CHAINS = listOf(
            listOf(WordEntry("xtX", "学"), WordEntry("xi", "习")),
            listOf(WordEntry("uiG", "事"), WordEntry("jm", "件")),
            listOf(WordEntry("uiO", "时"), WordEntry("jm", "间")),
            listOf(WordEntry("wo", "我"), WordEntry("xtX", "学"), WordEntry("xi", "习")),
            listOf(WordEntry("woxl", "我想"), WordEntry("xtX", "学"), WordEntry("xi", "习")),
            listOf(WordEntry("vege", "这个"), WordEntry("uiG", "事"), WordEntry("jm", "件")),
            listOf(WordEntry("jbtm", "今天"), WordEntry("xtX", "学"), WordEntry("xi", "习")),
            listOf(WordEntry("taN", "她"), WordEntry("de", "的")),
            listOf(WordEntry("naK", "哪"), WordEntry("ge", "个")),
            listOf(WordEntry("viU", "知"), WordEntry("ui", "识"))
        )

        private val TRAIN_AUX = listOf(
            "niRX", "niDB", "uiOZ", "uiGY", "deBU", "deRC", "deTY", "hcNZ",
            "buLE", "buVU", "dcZZ", "dcNU", "woFT", "tmKU", "xtXZ", "viKB",
            "niR", "uiG", "deR", "buL", "hcK", "dcZ", "xtX", "rfP"
        )

        private val TRAIN_PURE = listOf(
            "nihc", "jbtm", "vege", "vidc", "keyi", "womf", "ufme", "yixx",
            "gszo", "uuru", "xpxp", "vsgo", "wfti", "djui", "ybww", "soyi",
            "rugo", "yijk", "fwih", "pgyz", "uijm", "ugho", "uzji", "dmnc",
            "mwyz", "xmzd", "jtde", "xihr", "mktm", "dajx", "bijn", "fhbm",
            "gssi", "buui", "wwle", "iifj"
        )
    }
}
