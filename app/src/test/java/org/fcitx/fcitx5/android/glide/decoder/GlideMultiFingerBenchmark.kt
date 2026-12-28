/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.GlideAlternatives
import org.fcitx.fcitx5.android.input.glide.GlideComposition
import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideGrammar
import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlideModel
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideProfile
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult
import org.fcitx.fcitx5.android.input.glide.decoder.GlideThumb
import org.junit.Assert
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.Random
import kotlin.math.PI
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
 * Deterministic, unbiased 3-Finger Multi-Style Benchmark (~4,272 traces) for [GlideDecoder].
 *
 * Uses ONLY stable public APIs common to both `master` (`glide4`) and optimization branches
 * (`glide6`) so the exact same benchmark file compiles and runs cleanly for honest A/B comparisons.
 *
 * Design highlights:
 * - 3 distinct human finger models (Careful/Standard, Fast/Sloppy Casual, One-Handed Thumb with
 *   polar arc curvature & independent perturbed pull), with randomized `touchOffsetY`, touchscreen
 *   polling rate (`8 / 11 / 16 ms`), and pre-aux pauses (`U[250, 350] ms`). No parameters are locked
 *   to `GlideParameters` constants.
 * - 5 comprehensive tracks with stratified Dev (40%) / Held-Out (60%) reporting:
 *   - Track 1: Pure Flypy + Short Sentences Firewall (with `GlideAux.Direct` ON + paired tax check)
 *   - Track 2: 2-Letter Moqi Aux (non-colliding, syl-colliding, word-colliding + contextual `.gram`)
 *   - Track 3: 1-Letter Moqi Aux (echo-aux & standard + contextual `.gram`)
 *   - Track 4: Inline Aux Inside Words, Word-Final Aux, 3-4 Char Sentences, & `GlideComposition` Chains
 *   - Track 5: Speed / Latency Summary (post-200-decode JIT warmup, by length bucket, `.gram` OFF vs ON)
 *
 * Every Flypy word, syllable, Moqi auxiliary code, and grammar context pair is machine-verified
 * against `app/src/main/res/raw/glide_flypy.bin`, `rime-wanxiang-moqi-fuzhu.zip`, and
 * `wanxiang-lts-zh-hans.gram`.
 */
class GlideMultiFingerBenchmark {

    private enum class FingerStyle(val shortName: String, val displayName: String) {
        FINGER_A("F-A", "Careful/Standard"),
        FINGER_B("F-B", "Fast/Sloppy Casual"),
        FINGER_C("F-C", "One-Handed Thumb")
    }

    private enum class Split(val tag: String) {
        DEV("DEV"),
        HELDOUT("HO")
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

    private data class FailureRecord(
        val trackId: Int,
        val subTrack: String,
        val finger: FingerStyle,
        val split: Split,
        val expectedKeys: String,
        val label: String,
        val topResults: List<GlideResult>,
        val lowerMatched: Boolean,
        val falsePositiveAux: Boolean,
        val note: String = ""
    )

    /**
     * Multi-style realistic human glide simulator.
     *
     * Every trace independently samples noise, systematic touch offset, polling rate (`8/11/16ms`),
     * speed jitter, and (when requested) pre-aux pause (`U[250, 350]ms`). Finger C additionally
     * applies perturbed thumb reach shortfall and polar `(r, theta)` arc curvature around the thumb root.
     */
    private object MultiFingerSimulator {
        private const val SCREEN_WIDTH = 1080f
        private const val FULL_KEY_WIDTH = 108f
        private const val FULL_KEY_HEIGHT = 162f
        private const val NARROW_KEY_WIDTH = 84f
        private const val NARROW_KEY_HEIGHT = 162f

        private val POLL_RATES_MS = intArrayOf(8, 11, 16)

        val fullLayout: GlideLayout = createQwertyLayout(FULL_KEY_WIDTH, FULL_KEY_HEIGHT, offsetX = 0f)
        private val narrowRightLayout: GlideLayout = createQwertyLayout(
            NARROW_KEY_WIDTH, NARROW_KEY_HEIGHT, offsetX = SCREEN_WIDTH - 10f * NARROW_KEY_WIDTH
        )
        private val narrowLeftLayout: GlideLayout = createQwertyLayout(
            NARROW_KEY_WIDTH, NARROW_KEY_HEIGHT, offsetX = 0f
        )

        private val fullRightThumb = GlideThumb(SCREEN_WIDTH, 4.3f * FULL_KEY_HEIGHT, SCREEN_WIDTH)
        private val fullLeftThumb = GlideThumb(0f, 4.3f * FULL_KEY_HEIGHT, SCREEN_WIDTH)
        private val narrowRightThumb = GlideThumb(SCREEN_WIDTH, 4.3f * NARROW_KEY_HEIGHT, SCREEN_WIDTH)
        private val narrowLeftThumb = GlideThumb(0f, 4.3f * NARROW_KEY_HEIGHT, SCREEN_WIDTH)

        val standardVariant = LayoutVariant(0, "Full", fullLayout, thumb = null, narrow = false)

        // Balanced 4-way split for Finger C: 50% R / 50% L and 50% Full / 50% Narrow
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

        private data class KeyRun(
            val letter: Int,
            val count: Int,
            val preAuxRestMs: Int
        )

        fun simulate(
            keys: String,
            finger: FingerStyle,
            variant: LayoutVariant,
            pauseBeforeAux: Boolean,
            random: Random
        ): GlidePath {
            require(keys.isNotEmpty()) { "keys must not be empty" }
            val activeLayout = variant.layout
            val kw = activeLayout.keyWidth
            val kh = activeLayout.keyHeight
            val pollMs = POLL_RATES_MS[random.nextInt(POLL_RATES_MS.size)]
            val restBeforeAuxMs = if (pauseBeforeAux) 250 + random.nextInt(101) else 0

            // Per-finger kinematics (randomized per trace; none locked to GlideParameters)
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

            // Per-trace systematic drift & bias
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

            // Touch-down & lift-off overshoot along travel direction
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

            // Single unique key edge case (e.g., "ii" or "aa")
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

            // Precompute interior corner Bezier geometry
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

                // Never cut a corner where the finger repeats or deliberately pauses before aux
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

            // Touch-down & brief initial contact dwell
            pxBuf.add(tx[0])
            pyBuf.add(ty[0])
            ptBuf.add(0)
            appendPoint(tx[0], ty[0], (10 + random.nextInt(16)))
            if (runs[0].count > 1) {
                time = emitRepeatGestures(
                    pxBuf, pyBuf, ptBuf, tx[0], ty[0], time, runs[0].count - 1,
                    paceScale, pollMs, random, kw
                )
            }
            if (runs[0].preAuxRestMs > 0) {
                appendPoint(tx[0], ty[0], runs[0].preAuxRestMs)
            }

            // Traverse segments and corners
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
                    // Brief lift-off dwell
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
                // Merge consecutive identical letters unless a pre-aux pause sits right at the boundary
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

    /** Accumulates exact accuracy, false-positive aux, and latency metrics. */
    private class MetricBucket {
        var total = 0
        var top1Exact = 0
        var top1Lower = 0
        var top4Exact = 0
        var alt4Exact = 0
        var pureExpected = 0
        var falsePositiveAux = 0
        val latenciesNs = ArrayList<Long>()

        fun record(
            expectedKeys: String,
            results: List<GlideResult>,
            elapsedNs: Long
        ): Triple<Boolean, Boolean, Boolean> {
            total++
            latenciesNs.add(elapsedNs)
            val best = results.firstOrNull()
            val exact1 = best?.keys == expectedKeys
            val lower1 = best?.keys?.equals(expectedKeys, ignoreCase = true) == true
            val inTop4 = results.take(4).any { it.keys == expectedKeys }
            val shown = if (results.isEmpty()) {
                emptyList()
            } else {
                listOf(results[0]) + GlideAlternatives.choose(results, 3)
            }
            val inAlt4 = shown.any { it.keys == expectedKeys }

            val isPureExpected = expectedKeys.none { it in 'A'..'Z' }
            val isFpAux = isPureExpected && best != null && best.keys.any { it in 'A'..'Z' }
            if (isPureExpected) pureExpected++
            if (isFpAux) falsePositiveAux++

            if (exact1) top1Exact++
            if (lower1) top1Lower++
            if (inTop4) top4Exact++
            if (inAlt4) alt4Exact++
            return Triple(exact1, lower1, isFpAux)
        }

        fun recordBinary(exact: Boolean, elapsedNs: Long) {
            total++
            latenciesNs.add(elapsedNs)
            if (exact) {
                top1Exact++
                top1Lower++
                top4Exact++
                alt4Exact++
            }
        }

        fun mergeFrom(other: MetricBucket) {
            total += other.total
            top1Exact += other.top1Exact
            top1Lower += other.top1Lower
            top4Exact += other.top4Exact
            alt4Exact += other.alt4Exact
            pureExpected += other.pureExpected
            falsePositiveAux += other.falsePositiveAux
            latenciesNs.addAll(other.latenciesNs)
        }

        fun pct(count: Int, denom: Int = total): Float = if (denom == 0) 0f else 100f * count / denom

        fun fpAuxStr(): String = if (pureExpected == 0) "  -  " else String.format(Locale.US, "%4.1f%%", pct(falsePositiveAux, pureExpected))

        fun percentileMs(p: Double): Double {
            if (latenciesNs.isEmpty()) return 0.0
            val sorted = latenciesNs.sorted()
            val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.lastIndex)
            return sorted[idx] / 1_000_000.0
        }

        fun maxMs(): Double = if (latenciesNs.isEmpty()) 0.0 else latenciesNs.max() / 1_000_000.0

        fun meanMs(): Double = if (latenciesNs.isEmpty()) 0.0 else latenciesNs.average() / 1_000_000.0
    }

    /** Per-sub-track container holding per-finger, combined, and Dev/Held-Out metrics. */
    private class SubTrackStats(
        val trackId: Int,
        val name: String,
        val includeInTrackSummary: Boolean = true,
        val isChainSummary: Boolean = false,
        val isDiagnosticSubset: Boolean = false
    ) {
        val byFinger = Array(FingerStyle.values().size) { MetricBucket() }
        val combined = MetricBucket()
        val dev = MetricBucket()
        val heldOut = MetricBucket()
        val failures = ArrayList<FailureRecord>()
        var skippedReason: String? = null

        fun record(
            finger: FingerStyle,
            split: Split,
            expectedKeys: String,
            label: String,
            results: List<GlideResult>,
            elapsedNs: Long,
            note: String = ""
        ) {
            byFinger[finger.ordinal].record(expectedKeys, results, elapsedNs)
            val (exact1, lower1, fpAux) = combined.record(expectedKeys, results, elapsedNs)
            if (split == Split.DEV) {
                dev.record(expectedKeys, results, elapsedNs)
            } else {
                heldOut.record(expectedKeys, results, elapsedNs)
            }
            if (!exact1) {
                failures.add(
                    FailureRecord(
                        trackId = trackId,
                        subTrack = name,
                        finger = finger,
                        split = split,
                        expectedKeys = expectedKeys,
                        label = label,
                        topResults = results.take(3),
                        lowerMatched = lower1,
                        falsePositiveAux = fpAux,
                        note = note
                    )
                )
            }
        }

        fun recordChainResult(finger: FingerStyle, split: Split, exactChain: Boolean, totalElapsedNs: Long) {
            byFinger[finger.ordinal].recordBinary(exactChain, totalElapsedNs)
            combined.recordBinary(exactChain, totalElapsedNs)
            if (split == Split.DEV) {
                dev.recordBinary(exactChain, totalElapsedNs)
            } else {
                heldOut.recordBinary(exactChain, totalElapsedNs)
            }
        }
    }

    /** Holds fresh and 25%-aux / 75%-pure adapted profiles for all 3 fingers (including 4 Finger C thumb sub-variants). */
    private class FingerProfileSet(
        val adaptedA: GlideProfile,
        val adaptedB: GlideProfile,
        val adaptedC: List<GlideProfile>
    ) {
        fun adaptedFor(finger: FingerStyle, variant: LayoutVariant): GlideProfile = when (finger) {
            FingerStyle.FINGER_A -> adaptedA
            FingerStyle.FINGER_B -> adaptedB
            FingerStyle.FINGER_C -> adaptedC[variant.id]
        }
    }

    @Test
    fun runMultiFingerBenchmark() {
        val model = loadModel()
        Assert.assertTrue("glide_flypy.bin loaded", model.wordCount > 10_000)
        val (grammar, grammarFile) = loadGrammar()

        try {
            // =====================================================================
            // 200-decode JIT warmup before any timing or evaluation
            // =====================================================================
            runJitWarmup(model, grammar)

            // =====================================================================
            // Build per-finger Aux-Adapted Profiles (25% aux / 75% pure Flypy)
            // Uses ONLY 6-arg GlideProfile.observe(...) for master/glide4 compat!
            // =====================================================================
            val profiles = buildAdaptedProfiles()

            val allRows = ArrayList<SubTrackStats>()
            val decodersFreshNoGram = Array(3) { GlideDecoder(model) }
            val decodersAdaptedNoGram = Array(3) { GlideDecoder(model) }
            val decodersFreshGram = grammar?.let { g -> Array(3) { GlideDecoder(model, g) } }
            val decodersAdaptedGram = grammar?.let { g -> Array(3) { GlideDecoder(model, g) } }

            fun decodeWith(
                decoder: GlideDecoder,
                path: GlidePath,
                variant: LayoutVariant,
                profile: GlideProfile?,
                context: GlideContext
            ): Pair<List<GlideResult>, Long> {
                decoder.profile = profile
                decoder.thumb = variant.thumb
                val t0 = System.nanoTime()
                val res = decoder.decode(path, variant.layout, context, GlideAlternatives.RESULTS)
                val dt = System.nanoTime() - t0
                assertContract(res, GlideAlternatives.RESULTS)
                return res to dt
            }

            // =====================================================================
            // TRACK 1: Pure Flypy + Short Sentences Firewall (GlideAux.Direct ON)
            // =====================================================================
            // T1a: 60 verified pure Flypy words (15 adj, 10 single, 10 repeat, 17 2-char, 8 3-4 char)
            //      x 3 fingers x 2 trials x 2 states (Fresh vs Adapted) = 360 fresh + 360 adapted = 720
            val t1aFresh = SubTrackStats(1, "T1a: Pure Flypy fresh (Direct)")
            val t1aAdapted = SubTrackStats(1, "T1a: Pure Flypy adapted (Direct)")
            val t1aAdjFresh = SubTrackStats(1, "  T1a-adj 2-key fresh", includeInTrackSummary = false, isDiagnosticSubset = true)
            val t1aRepFresh = SubTrackStats(1, "  T1a-repeat fresh", includeInTrackSummary = false, isDiagnosticSubset = true)
            for (finger in FingerStyle.values()) {
                val rng = Random(1100L + finger.ordinal * 97L)
                var variantCounter = 0
                repeat(2) { trial ->
                    T1A_ALL.forEachIndexed { idx, w ->
                        val variant = MultiFingerSimulator.variantFor(finger, variantCounter++)
                        val split = splitFor(idx)
                        val path = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rng)
                        val note = "${variant.tag},t$trial"

                        val (resF, dtF) = decodeWith(decodersFreshNoGram[finger.ordinal], path, variant, null, DIRECT)
                        t1aFresh.record(finger, split, w.keys, w.label, resF, dtF, note)
                        if (idx < T1A_ADJ_END) t1aAdjFresh.record(finger, split, w.keys, w.label, resF, dtF, note)
                        if (idx in T1A_REP_START until T1A_REP_END) t1aRepFresh.record(finger, split, w.keys, w.label, resF, dtF, note)

                        val prof = profiles.adaptedFor(finger, variant)
                        val (resA, dtA) = decodeWith(decodersAdaptedNoGram[finger.ordinal], path, variant, prof, DIRECT)
                        t1aAdapted.record(finger, split, w.keys, w.label, resA, dtA, "$note,ad")
                    }
                }
            }
            allRows += listOf(t1aFresh, t1aAdapted, t1aAdjFresh, t1aRepFresh)

            // T1b: 16 continuous clauses x 3 fingers x 2 trials x 2 states (96 + 96 = 192)
            //      + 10 sequential sentences (80 chunks) x 3 fingers x 2 states (240 + 240 = 480)
            val t1bClauseFresh = SubTrackStats(1, "T1b: Clauses fresh (Dir+gram)")
            val t1bClauseAdapted = SubTrackStats(1, "T1b: Clauses adapted (Dir+gram)")
            val t1bSentFresh = SubTrackStats(1, "T1b: Sentences fresh (Dir+gram)")
            val t1bSentAdapted = SubTrackStats(1, "T1b: Sentences adapted (Dir+gram)")
            val clauseFreshDecs = decodersFreshGram ?: decodersFreshNoGram
            val clauseAdDecs = decodersAdaptedGram ?: decodersAdaptedNoGram
            for (finger in FingerStyle.values()) {
                val rngC = Random(1200L + finger.ordinal * 97L)
                var variantCounterC = 0
                repeat(2) { trial ->
                    T1B_CLAUSES.forEachIndexed { idx, w ->
                        val variant = MultiFingerSimulator.variantFor(finger, variantCounterC++)
                        val split = splitFor(idx)
                        val path = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rngC)
                        val note = "${variant.tag},t$trial"
                        val (resF, dtF) = decodeWith(clauseFreshDecs[finger.ordinal], path, variant, null, DIRECT)
                        t1bClauseFresh.record(finger, split, w.keys, w.label, resF, dtF, note)
                        val prof = profiles.adaptedFor(finger, variant)
                        val (resA, dtA) = decodeWith(clauseAdDecs[finger.ordinal], path, variant, prof, DIRECT)
                        t1bClauseAdapted.record(finger, split, w.keys, w.label, resA, dtA, "$note,ad")
                    }
                }

                val rngS = Random(1300L + finger.ordinal * 97L)
                var variantCounterS = 0
                T1B_SENTENCES.forEachIndexed { sIdx, sentence ->
                    val split = splitFor(sIdx)
                    val variant = MultiFingerSimulator.variantFor(finger, variantCounterS++)
                    var prevText = ""
                    var prevSyl = ""
                    for (w in sentence) {
                        val path = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rngS)
                        val ctx = GlideContext(
                            aux = GlideAux.Direct,
                            previousSyllable = prevSyl,
                            previousText = prevText
                        )
                        val lbl = if (prevText.isEmpty()) w.label else "${prevText.takeLast(2)}|${w.label}"
                        val (resF, dtF) = decodeWith(clauseFreshDecs[finger.ordinal], path, variant, null, ctx)
                        t1bSentFresh.record(finger, split, w.keys, lbl, resF, dtF, "${variant.tag},s$sIdx")
                        val prof = profiles.adaptedFor(finger, variant)
                        val (resA, dtA) = decodeWith(clauseAdDecs[finger.ordinal], path, variant, prof, ctx)
                        t1bSentAdapted.record(finger, split, w.keys, lbl, resA, dtA, "${variant.tag},s$sIdx,ad")
                        prevText = (prevText + w.label).takeLast(6)
                        prevSyl = w.keys.takeLast(2)
                    }
                }
            }
            allRows += listOf(t1bClauseFresh, t1bClauseAdapted, t1bSentFresh, t1bSentAdapted)

            // T1c: Paired aux=Off vs aux=Direct (fresh) vs aux=Direct (adapted) on 120 identical traces (40/finger)
            val t1cOff = SubTrackStats(1, "T1c: Paired tax aux=Off (120)", includeInTrackSummary = false)
            val t1cDirFresh = SubTrackStats(1, "T1c: Paired tax Dir-fresh (120)", includeInTrackSummary = false)
            val t1cDirAdapted = SubTrackStats(1, "T1c: Paired tax Dir-adapt (120)", includeInTrackSummary = false)
            for (finger in FingerStyle.values()) {
                val rng = Random(1400L + finger.ordinal * 97L)
                var variantCounter = 0
                for (wordIdx in T1C_WORD_INDICES) {
                    val w = T1A_ALL[wordIdx]
                    val split = splitFor(wordIdx)
                    val variant = MultiFingerSimulator.variantFor(finger, variantCounter++)
                    val path = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rng)
                    val note = variant.tag

                    val (resOff, dtOff) = decodeWith(decodersFreshNoGram[finger.ordinal], path, variant, null, OFF)
                    t1cOff.record(finger, split, w.keys, w.label, resOff, dtOff, note)

                    val (resF, dtF) = decodeWith(decodersFreshNoGram[finger.ordinal], path, variant, null, DIRECT)
                    t1cDirFresh.record(finger, split, w.keys, w.label, resF, dtF, note)

                    val prof = profiles.adaptedFor(finger, variant)
                    val (resA, dtA) = decodeWith(decodersAdaptedNoGram[finger.ordinal], path, variant, prof, DIRECT)
                    t1cDirAdapted.record(finger, split, w.keys, w.label, resA, dtA, "$note,ad")
                }
            }
            allRows += listOf(t1cOff, t1cDirFresh, t1cDirAdapted)

            // =====================================================================
            // TRACK 2: 2-Letter Moqi Aux (36 codes x 3 fingers x 2 trials x 3 conds = 648
            //          + 18 ctx x 3 fingers x 2 conds = 108 => 756 decodes)
            // =====================================================================
            val t2aNonColl = SubTrackStats(2, "T2a: 2-Aux 0ms fresh (non-coll)")
            val t2aSylColl = SubTrackStats(2, "T2a: 2-Aux 0ms fresh (syl-coll)")
            val t2aWordColl = SubTrackStats(2, "T2a: 2-Aux 0ms fresh (word-coll)")
            val t2bPause = SubTrackStats(2, "T2b: 2-Aux pause fresh (all 36)")
            val t2cAdapted = SubTrackStats(2, "T2c: 2-Aux 0ms adapted (all 36)")
            val t2dCtx0 = SubTrackStats(2, "T2d: 2-Aux 0ms ctx+gram (18)")
            val t2dCtxP = SubTrackStats(2, "T2d: 2-Aux pause ctx+gram (18)")
            if (grammar == null) {
                t2dCtx0.skippedReason = "grammar absent"
                t2dCtxP.skippedReason = "grammar absent"
            }

            for (finger in FingerStyle.values()) {
                val rng0 = Random(2100L + finger.ordinal * 97L)
                val rngP = Random(2200L + finger.ordinal * 97L)
                var variantCounter = 0
                repeat(2) { trial ->
                    T2_MOQI_2AUX.forEachIndexed { idx, a ->
                        val localIdx = idx % 12
                        val split = splitFor(localIdx)
                        val variant = MultiFingerSimulator.variantFor(finger, variantCounter++)
                        val tag = when {
                            a.collidesWithWord -> "w-coll"
                            a.collidesWithSyllable -> "s-coll"
                            else -> "no-coll"
                        }
                        val path0 = MultiFingerSimulator.simulate(a.keys, finger, variant, pauseBeforeAux = false, rng0)
                        val (resF0, dtF0) = decodeWith(decodersFreshNoGram[finger.ordinal], path0, variant, null, DIRECT)
                        val freshBucket = when {
                            a.collidesWithWord -> t2aWordColl
                            a.collidesWithSyllable -> t2aSylColl
                            else -> t2aNonColl
                        }
                        freshBucket.record(finger, split, a.keys, a.label, resF0, dtF0, "${variant.tag},$tag,t$trial")

                        val prof = profiles.adaptedFor(finger, variant)
                        val (resA0, dtA0) = decodeWith(decodersAdaptedNoGram[finger.ordinal], path0, variant, prof, DIRECT)
                        t2cAdapted.record(finger, split, a.keys, a.label, resA0, dtA0, "${variant.tag},$tag,t$trial,ad")

                        val pathP = MultiFingerSimulator.simulate(a.keys, finger, variant, pauseBeforeAux = true, rngP)
                        val (resFP, dtFP) = decodeWith(decodersFreshNoGram[finger.ordinal], pathP, variant, null, DIRECT)
                        t2bPause.record(finger, split, a.keys, a.label, resFP, dtFP, "${variant.tag},$tag,t$trial,pause")
                    }
                }

                if (decodersFreshGram != null) {
                    val rngCtx0 = Random(2300L + finger.ordinal * 97L)
                    val rngCtxP = Random(2400L + finger.ordinal * 97L)
                    var vcCtx = 0
                    T2D_CTX_2AUX.forEachIndexed { idx, c ->
                        val split = splitFor(idx)
                        val variant = MultiFingerSimulator.variantFor(finger, vcCtx++)
                        val ctx = GlideContext(
                            aux = GlideAux.Direct,
                            previousSyllable = c.previousSyllable,
                            previousText = c.previousText
                        )
                        val lbl = "${c.previousText}|${c.label}"
                        val p0 = MultiFingerSimulator.simulate(c.keys, finger, variant, pauseBeforeAux = false, rngCtx0)
                        val (r0, d0) = decodeWith(decodersFreshGram[finger.ordinal], p0, variant, null, ctx)
                        t2dCtx0.record(finger, split, c.keys, lbl, r0, d0, "${variant.tag},0ms")

                        val pP = MultiFingerSimulator.simulate(c.keys, finger, variant, pauseBeforeAux = true, rngCtxP)
                        val (rP, dP) = decodeWith(decodersFreshGram[finger.ordinal], pP, variant, null, ctx)
                        t2dCtxP.record(finger, split, c.keys, lbl, rP, dP, "${variant.tag},pause")
                    }
                }
            }
            allRows += listOf(t2aNonColl, t2aSylColl, t2aWordColl, t2bPause, t2cAdapted, t2dCtx0, t2dCtxP)

            // =====================================================================
            // TRACK 3: 1-Letter Moqi Aux (30 codes [6 echo + 24 std] x 3 fingers x 2 trials x 3 conds = 540
            //          + 16 ctx x 3 fingers x 2 conds = 96 => 636 decodes)
            // =====================================================================
            val t3aFresh = SubTrackStats(3, "T3a: 1-Aux 0ms fresh (all 30)")
            val t3aEcho = SubTrackStats(3, "  T3a-echo 0ms fresh (6)", includeInTrackSummary = false, isDiagnosticSubset = true)
            val t3aStd = SubTrackStats(3, "  T3a-std 0ms fresh (24)", includeInTrackSummary = false, isDiagnosticSubset = true)
            val t3bPause = SubTrackStats(3, "T3b: 1-Aux pause fresh (all 30)")
            val t3bEcho = SubTrackStats(3, "  T3b-echo pause fresh (6)", includeInTrackSummary = false, isDiagnosticSubset = true)
            val t3cAdapted = SubTrackStats(3, "T3c: 1-Aux 0ms adapted (all 30)")
            val t3dCtx0 = SubTrackStats(3, "T3d: 1-Aux 0ms ctx+gram (16)")
            val t3dCtxP = SubTrackStats(3, "T3d: 1-Aux pause ctx+gram (16)")
            if (grammar == null) {
                t3dCtx0.skippedReason = "grammar absent"
                t3dCtxP.skippedReason = "grammar absent"
            }

            for (finger in FingerStyle.values()) {
                val rng0 = Random(3100L + finger.ordinal * 97L)
                val rngP = Random(3200L + finger.ordinal * 97L)
                var variantCounter = 0
                repeat(2) { trial ->
                    T3_MOQI_1AUX.forEachIndexed { idx, w ->
                        val isEcho = idx < T3_ECHO_COUNT
                        val split = splitFor(idx)
                        val variant = MultiFingerSimulator.variantFor(finger, variantCounter++)
                        val kindTag = if (isEcho) "echo" else "std"

                        val p0 = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rng0)
                        val (rF0, dF0) = decodeWith(decodersFreshNoGram[finger.ordinal], p0, variant, null, DIRECT)
                        t3aFresh.record(finger, split, w.keys, w.label, rF0, dF0, "${variant.tag},$kindTag,t$trial")
                        if (isEcho) t3aEcho.record(finger, split, w.keys, w.label, rF0, dF0, "${variant.tag},t$trial")
                        else t3aStd.record(finger, split, w.keys, w.label, rF0, dF0, "${variant.tag},t$trial")

                        val prof = profiles.adaptedFor(finger, variant)
                        val (rA0, dA0) = decodeWith(decodersAdaptedNoGram[finger.ordinal], p0, variant, prof, DIRECT)
                        t3cAdapted.record(finger, split, w.keys, w.label, rA0, dA0, "${variant.tag},$kindTag,t$trial,ad")

                        val pP = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = true, rngP)
                        val (rFP, dFP) = decodeWith(decodersFreshNoGram[finger.ordinal], pP, variant, null, DIRECT)
                        t3bPause.record(finger, split, w.keys, w.label, rFP, dFP, "${variant.tag},$kindTag,t$trial,pause")
                        if (isEcho) t3bEcho.record(finger, split, w.keys, w.label, rFP, dFP, "${variant.tag},t$trial,pause")
                    }
                }

                if (decodersFreshGram != null) {
                    val rngCtx0 = Random(3300L + finger.ordinal * 97L)
                    val rngCtxP = Random(3400L + finger.ordinal * 97L)
                    var vcCtx = 0
                    T3D_CTX_1AUX.forEachIndexed { idx, c ->
                        val split = splitFor(idx)
                        val variant = MultiFingerSimulator.variantFor(finger, vcCtx++)
                        val ctx = GlideContext(
                            aux = GlideAux.Direct,
                            previousSyllable = c.previousSyllable,
                            previousText = c.previousText
                        )
                        val lbl = "${c.previousText}|${c.label}"
                        val p0 = MultiFingerSimulator.simulate(c.keys, finger, variant, pauseBeforeAux = false, rngCtx0)
                        val (r0, d0) = decodeWith(decodersFreshGram[finger.ordinal], p0, variant, null, ctx)
                        t3dCtx0.record(finger, split, c.keys, lbl, r0, d0, "${variant.tag},0ms")

                        val pP = MultiFingerSimulator.simulate(c.keys, finger, variant, pauseBeforeAux = true, rngCtxP)
                        val (rP, dP) = decodeWith(decodersFreshGram[finger.ordinal], pP, variant, null, ctx)
                        t3dCtxP.record(finger, split, c.keys, lbl, rP, dP, "${variant.tag},pause")
                    }
                }
            }
            allRows += listOf(t3aFresh, t3aEcho, t3aStd, t3bPause, t3bEcho, t3cAdapted, t3dCtx0, t3dCtxP)

            // =====================================================================
            // TRACK 4: Inline Aux Inside Words & Whole Sentences (888 decodes)
            // =====================================================================
            // T4a: 16 mid-word 1/2-aux x 3 fingers x 2 trials x 3 conds = 288
            val t4aFresh0 = SubTrackStats(4, "T4a: Mid-word aux 0ms fresh (16)")
            val t4aPause = SubTrackStats(4, "T4a: Mid-word aux pause fresh")
            val t4aAdapted = SubTrackStats(4, "T4a: Mid-word aux 0ms adapted")
            // T4b: 12 word-final 1/2-aux x 3 fingers x 2 trials x 2 conds = 144
            val t4bPause = SubTrackStats(4, "T4b: Word-final aux pause fresh")
            val t4bAdapted = SubTrackStats(4, "T4b: Word-final aux 0ms adapted")
            // T4c: 14 3-4 char sentences with inline aux (.gram ON) x 3 fingers x 2 trials x 2 conds = 168
            val t4cPause = SubTrackStats(4, "T4c: Inline-aux sent pause (+gr)")
            val t4cAdapted = SubTrackStats(4, "T4c: Inline-aux sent adapt (+gr)")
            // T4d: 10 2-glide & 3-glide chains (24 glides) via GlideComposition x 3 fingers x 2 trials x 2 conds = 288
            val t4dGlidePause = SubTrackStats(4, "T4d: Chain glides pause (24x6)")
            val t4dGlideAdapted = SubTrackStats(4, "T4d: Chain glides adapt (24x6)")
            val t4dChainPause = SubTrackStats(4, "T4d: FULL-CHAIN exact (pause)", includeInTrackSummary = false, isChainSummary = true)
            val t4dChainAdapted = SubTrackStats(4, "T4d: FULL-CHAIN exact (adapt)", includeInTrackSummary = false, isChainSummary = true)

            val t4GramFreshDecs = decodersFreshGram ?: decodersFreshNoGram
            val t4GramAdDecs = decodersAdaptedGram ?: decodersAdaptedNoGram

            for (finger in FingerStyle.values()) {
                // T4a
                val rng4a0 = Random(4100L + finger.ordinal * 97L)
                val rng4aP = Random(4150L + finger.ordinal * 97L)
                var vc4a = 0
                repeat(2) { trial ->
                    T4A_MID_WORD_AUX.forEachIndexed { idx, w ->
                        val split = splitFor(idx)
                        val variant = MultiFingerSimulator.variantFor(finger, vc4a++)
                        val p0 = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rng4a0)
                        val (rF0, dF0) = decodeWith(t4GramFreshDecs[finger.ordinal], p0, variant, null, DIRECT)
                        t4aFresh0.record(finger, split, w.keys, w.label, rF0, dF0, "${variant.tag},t$trial")

                        val prof = profiles.adaptedFor(finger, variant)
                        val (rA0, dA0) = decodeWith(t4GramAdDecs[finger.ordinal], p0, variant, prof, DIRECT)
                        t4aAdapted.record(finger, split, w.keys, w.label, rA0, dA0, "${variant.tag},t$trial,ad")

                        val pP = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = true, rng4aP)
                        val (rFP, dFP) = decodeWith(t4GramFreshDecs[finger.ordinal], pP, variant, null, DIRECT)
                        t4aPause.record(finger, split, w.keys, w.label, rFP, dFP, "${variant.tag},t$trial,pause")
                    }
                }

                // T4b
                val rng4bP = Random(4200L + finger.ordinal * 97L)
                val rng4b0 = Random(4250L + finger.ordinal * 97L)
                var vc4b = 0
                repeat(2) { trial ->
                    T4B_FINAL_WORD_AUX.forEachIndexed { idx, w ->
                        val split = splitFor(idx)
                        val variant = MultiFingerSimulator.variantFor(finger, vc4b++)
                        val pP = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = true, rng4bP)
                        val (rFP, dFP) = decodeWith(decodersFreshNoGram[finger.ordinal], pP, variant, null, DIRECT)
                        t4bPause.record(finger, split, w.keys, w.label, rFP, dFP, "${variant.tag},t$trial,pause")

                        val p0 = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rng4b0)
                        val prof = profiles.adaptedFor(finger, variant)
                        val (rA0, dA0) = decodeWith(decodersAdaptedNoGram[finger.ordinal], p0, variant, prof, DIRECT)
                        t4bAdapted.record(finger, split, w.keys, w.label, rA0, dA0, "${variant.tag},t$trial,ad")
                    }
                }

                // T4c
                val rng4cP = Random(4300L + finger.ordinal * 97L)
                val rng4c0 = Random(4350L + finger.ordinal * 97L)
                var vc4c = 0
                repeat(2) { trial ->
                    T4C_INLINE_SENTENCES.forEachIndexed { idx, w ->
                        val split = splitFor(idx)
                        val variant = MultiFingerSimulator.variantFor(finger, vc4c++)
                        val pP = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = true, rng4cP)
                        val (rFP, dFP) = decodeWith(t4GramFreshDecs[finger.ordinal], pP, variant, null, DIRECT)
                        t4cPause.record(finger, split, w.keys, w.label, rFP, dFP, "${variant.tag},t$trial,pause")

                        val p0 = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = false, rng4c0)
                        val prof = profiles.adaptedFor(finger, variant)
                        val (rA0, dA0) = decodeWith(t4GramAdDecs[finger.ordinal], p0, variant, prof, DIRECT)
                        t4cAdapted.record(finger, split, w.keys, w.label, rA0, dA0, "${variant.tag},t$trial,ad")
                    }
                }

                // T4d: Sequential 2-glide & 3-glide chains via GlideComposition
                val rng4dP = Random(4400L + finger.ordinal * 97L)
                val rng4d0 = Random(4450L + finger.ordinal * 97L)
                var vc4d = 0
                repeat(2) { trial ->
                    T4D_CHAINS.forEachIndexed { cIdx, chain ->
                        val split = splitFor(cIdx)
                        val variant = MultiFingerSimulator.variantFor(finger, vc4d++)
                        val chainLabel = chain.joinToString("+") { it.keys }

                        // Condition 1: 250-350ms pause before aux, fresh decoder
                        run {
                            val comp = GlideComposition()
                            var sig = ""
                            var prevText = ""
                            var allExact = true
                            var chainNs = 0L
                            chain.forEachIndexed { stepIdx, step ->
                                val hasAux = step.keys.any { it in 'A'..'Z' }
                                val path = MultiFingerSimulator.simulate(step.keys, finger, variant, pauseBeforeAux = hasAux, rng4dP)
                                val ctx = comp.context(sig, GlideAux.Direct, prevText)
                                val (res, dt) = decodeWith(t4GramFreshDecs[finger.ordinal], path, variant, null, ctx)
                                chainNs += dt
                                t4dGlidePause.record(
                                    finger, split, step.keys, "$chainLabel[$stepIdx:${step.label}]",
                                    res, dt, "${variant.tag},t$trial,pause"
                                )
                                val best = res.firstOrNull()
                                if (best?.keys != step.keys) allExact = false
                                if (best != null) {
                                    val nextSig = sig + best.keys
                                    comp.onGlide(sig, best, nextSig)
                                    sig = nextSig
                                    prevText = (prevText + best.text).takeLast(6)
                                }
                            }
                            t4dChainPause.recordChainResult(finger, split, allExact, chainNs)
                        }

                        // Condition 2: 0ms pause, adapted profile
                        run {
                            val comp = GlideComposition()
                            var sig = ""
                            var prevText = ""
                            var allExact = true
                            var chainNs = 0L
                            val prof = profiles.adaptedFor(finger, variant)
                            chain.forEachIndexed { stepIdx, step ->
                                val path = MultiFingerSimulator.simulate(step.keys, finger, variant, pauseBeforeAux = false, rng4d0)
                                val ctx = comp.context(sig, GlideAux.Direct, prevText)
                                val (res, dt) = decodeWith(t4GramAdDecs[finger.ordinal], path, variant, prof, ctx)
                                chainNs += dt
                                t4dGlideAdapted.record(
                                    finger, split, step.keys, "$chainLabel[$stepIdx:${step.label}]",
                                    res, dt, "${variant.tag},t$trial,ad"
                                )
                                val best = res.firstOrNull()
                                if (best?.keys != step.keys) allExact = false
                                if (best != null) {
                                    val nextSig = sig + best.keys
                                    comp.onGlide(sig, best, nextSig)
                                    sig = nextSig
                                    prevText = (prevText + best.text).takeLast(6)
                                }
                            }
                            t4dChainAdapted.recordChainResult(finger, split, allExact, chainNs)
                        }
                    }
                }
            }
            allRows += listOf(
                t4aFresh0, t4aPause, t4aAdapted,
                t4bPause, t4bAdapted,
                t4cPause, t4cAdapted,
                t4dGlidePause, t4dGlideAdapted,
                t4dChainPause, t4dChainAdapted
            )

            // =====================================================================
            // TRACK 5: Speed / Latency Summary (120 traces x 2 [.gram OFF / ON] = 240)
            // =====================================================================
            val speedBucketsOff = Array(3) { MetricBucket() } // 0: 2-4, 1: 5-8, 2: 9+
            val speedBucketsOn = Array(3) { MetricBucket() }
            val speedOverallOff = MetricBucket()
            val speedOverallOn = MetricBucket()
            run {
                val rng5 = Random(5100L)
                val decOff = GlideDecoder(model)
                val decOn = grammar?.let { GlideDecoder(model, it) }

                val shortPool = T1A_ALL.filter { it.keys.length in 2..4 } + T2_MOQI_2AUX.map { WordEntry(it.keys, it.label) } + T3_MOQI_1AUX
                val medPool = T1A_ALL.filter { it.keys.length in 5..8 } + T1B_CLAUSES + T4A_MID_WORD_AUX + T4B_FINAL_WORD_AUX
                val longPool = T5_LONG_CLAUSES

                val pools = listOf(shortPool, medPool, longPool)
                val ctxPrefixes = listOf("", "我", "今天", "这个", "我们", "没有")
                val ctxSyllables = listOf("", "wo", "tm", "ge", "mf", "yz")

                pools.forEachIndexed { bIdx, pool ->
                    for (i in 0 until 40) {
                        val w = pool[i % pool.size]
                        val finger = FingerStyle.values()[i % 3]
                        val variant = MultiFingerSimulator.variantFor(finger, i)
                        val hasAux = w.keys.any { it in 'A'..'Z' }
                        val path = MultiFingerSimulator.simulate(w.keys, finger, variant, pauseBeforeAux = hasAux && (i % 2 == 0), rng5)
                        val ctxIdx = if (i % 2 == 0) 0 else (i % ctxPrefixes.size)
                        val ctx = GlideContext(
                            aux = GlideAux.Direct,
                            previousSyllable = ctxSyllables[ctxIdx],
                            previousText = ctxPrefixes[ctxIdx]
                        )

                        val (resOff, dtOff) = decodeWith(decOff, path, variant, null, ctx)
                        speedBucketsOff[bIdx].record(w.keys, resOff, dtOff)
                        speedOverallOff.record(w.keys, resOff, dtOff)

                        if (decOn != null) {
                            val (resOn, dtOn) = decodeWith(decOn, path, variant, null, ctx)
                            speedBucketsOn[bIdx].record(w.keys, resOn, dtOn)
                            speedOverallOn.record(w.keys, resOn, dtOn)
                        }
                    }
                }
            }

            // =====================================================================
            // Print Comprehensive Report
            // =====================================================================
            printFullReport(
                model = model,
                grammarLoaded = grammar != null,
                allRows = allRows,
                t1cOff = t1cOff,
                t1cDirFresh = t1cDirFresh,
                t1cDirAdapted = t1cDirAdapted,
                speedBucketsOff = speedBucketsOff,
                speedBucketsOn = speedBucketsOn,
                speedOverallOff = speedOverallOff,
                speedOverallOn = speedOverallOn
            )

            // Sanity assertions
            val evaluatedTraces = allRows.filter { !it.isChainSummary && !it.isDiagnosticSubset }
                .sumOf { it.combined.total } + speedOverallOff.total + speedOverallOn.total
            Assert.assertTrue("evaluated traces > 3500 (actual=$evaluatedTraces)", evaluatedTraces > 3500)
            Assert.assertTrue("T1a fresh non-empty", t1aFresh.combined.total == 360)
            Assert.assertTrue("T1c paired tax exact N=120", t1cOff.combined.total == 120)
            Assert.assertTrue("T4d full chains exact N=60 per cond", t4dChainPause.combined.total == 60)
        } finally {
            grammarFile?.close()
        }
    }

    private fun runJitWarmup(model: GlideModel, grammar: GlideGrammar?) {
        val decNoGram = GlideDecoder(model)
        val decGram = grammar?.let { GlideDecoder(model, it) }
        val rng = Random(42L)
        val warmupKeys = listOf(
            "nihc", "vege", "ui", "buvidc", "jbtmtmqi",
            "uiGY", "buLE", "xtX", "hdD", "xtXxi",
            "xtxiVD", "woxlxtXxi", "vegeuiGjm", "jbtmtmqihfhc"
        )
        for (i in 0 until 200) {
            val keys = warmupKeys[i % warmupKeys.size]
            val finger = FingerStyle.values()[i % 3]
            val variant = MultiFingerSimulator.variantFor(finger, i)
            val hasAux = keys.any { it in 'A'..'Z' }
            val path = MultiFingerSimulator.simulate(keys, finger, variant, pauseBeforeAux = hasAux && (i % 2 == 0), rng)
            val ctx = if (i % 3 == 0) GlideContext(GlideAux.Direct, previousSyllable = "tm", previousText = "今天") else DIRECT
            val dec = if (decGram != null && i % 2 == 1) decGram else decNoGram
            dec.thumb = variant.thumb
            dec.decode(path, variant.layout, ctx, GlideAlternatives.RESULTS)
        }
    }

    /**
     * Trains realistic Aux-Adapted profiles (25% Moqi aux / 75% pure Flypy, 96 observations each)
     * independently for Finger A, Finger B, and each of the 4 Finger C thumb/layout sub-variants.
     *
     * Calls ONLY the 6-argument [GlideProfile.observe] signature (`auxEnabled` omitted) so the file
     * compiles identically on both `master` (`glide4`) and `glide6`.
     */
    private fun buildAdaptedProfiles(): FingerProfileSet {
        fun trainOne(finger: FingerStyle, variant: LayoutVariant, seed: Long): GlideProfile {
            val profile = if (variant.thumb != null) GlideProfile().forThumb() else GlideProfile()
            val rng = Random(seed)
            // 24 rounds x (1 aux + 3 pure Flypy) = 96 observations (exact 25% aux / 75% pure)
            for (r in 0 until 24) {
                val auxKeys = TRAIN_AUX[r % TRAIN_AUX.size]
                val auxPath = MultiFingerSimulator.simulate(auxKeys, finger, variant, pauseBeforeAux = false, rng)
                profile.observe(auxPath, variant.layout, auxKeys, true, 0.9f, variant.thumb)

                for (j in 0 until 3) {
                    val pureKeys = TRAIN_PURE[(r * 3 + j) % TRAIN_PURE.size]
                    val purePath = MultiFingerSimulator.simulate(pureKeys, finger, variant, pauseBeforeAux = false, rng)
                    profile.observe(purePath, variant.layout, pureKeys, true, 0.9f, variant.thumb)
                }
            }
            return profile
        }

        val adaptedA = trainOne(FingerStyle.FINGER_A, MultiFingerSimulator.standardVariant, 9001L)
        val adaptedB = trainOne(FingerStyle.FINGER_B, MultiFingerSimulator.standardVariant, 9002L)
        val adaptedC = MultiFingerSimulator.thumbVariants.mapIndexed { idx, v ->
            trainOne(FingerStyle.FINGER_C, v, 9100L + idx)
        }
        return FingerProfileSet(adaptedA, adaptedB, adaptedC)
    }

    private fun assertContract(results: List<GlideResult>, maxResults: Int) {
        Assert.assertTrue("size <= maxResults", results.size <= maxResults)
        Assert.assertEquals("distinct keys", results.size, results.map { it.keys }.distinct().size)
        for (i in 1 until results.size) {
            Assert.assertTrue("sorted by cost", results[i - 1].cost <= results[i].cost)
            Assert.assertTrue("sorted by probability", results[i - 1].probability >= results[i].probability)
        }
        for (result in results) {
            Assert.assertTrue("non-empty keys/text", result.keys.isNotEmpty() && result.text.isNotEmpty())
            Assert.assertTrue("valid letters", result.keys.all { it in 'a'..'z' || it in 'A'..'Z' })
            Assert.assertTrue("finite cost & prob in [0,1]", result.cost.isFinite() && result.probability in 0f..1f)
        }
        Assert.assertTrue("prob sum <= 1", results.sumOf { it.probability.toDouble() } <= 1.0001)
    }

    private fun printFullReport(
        model: GlideModel,
        grammarLoaded: Boolean,
        allRows: List<SubTrackStats>,
        t1cOff: SubTrackStats,
        t1cDirFresh: SubTrackStats,
        t1cDirAdapted: SubTrackStats,
        speedBucketsOff: Array<MetricBucket>,
        speedBucketsOn: Array<MetricBucket>,
        speedOverallOff: MetricBucket,
        speedOverallOn: MetricBucket
    ) {
        val sb = StringBuilder()
        val totalTraceDecodes = allRows.filter { !it.isChainSummary && !it.isDiagnosticSubset }
            .sumOf { it.combined.total } + speedOverallOff.total + speedOverallOn.total
        val sep = "============================================================================================================================"
        val dash = "----------------------------------+------+--------+--------+--------+--------+-------+-------+-------+--------+--------"

        sb.appendLine()
        sb.appendLine(sep)
        sb.appendLine("  GLIDE 3-FINGER MULTI-STYLE BENCHMARK REPORT (glide4 vs glide6 A/B Suite)")
        sb.appendLine(
            "  Model: words=${model.wordCount}, nodes=${model.nodeCount} | " +
                "Grammar: ${if (grammarLoaded) "LOADED ($GRAMMAR_PATH)" else "ABSENT"} | " +
                "Total decodes: $totalTraceDecodes (+200 JIT warmup)"
        )
        sb.appendLine(
            "  Fingers: F-A=Careful(0.17-0.20,cut=0.18,115ms/kw) | " +
                "F-B=FastSloppy(0.24-0.28,1.05xY,±0.05X,cut=0.32,85ms/kw) | " +
                "F-C=Thumb(50/50 R/L & Full/Nar,pull=0.35-0.45,arc=0.28)"
        )
        sb.appendLine("  Randomization: touchOffsetY per-trace, pollRate ∈ {8,11,16}ms, pre-aux pause U[250,350]ms, Dev 40% / Held-Out 60%")
        sb.appendLine(sep)

        // =========================================================================
        // TABLE 1: Main Per-Track / Per-Finger Accuracy & Latency Matrix
        // =========================================================================
        sb.appendLine(
            String.format(
                Locale.US,
                "%-33s | %4s | %6s | %6s | %6s | %6s | %5s | %5s | %5s | %6s | %6s",
                "Track / Sub-Track", "N", "F-A T1", "F-B T1", "F-C T1", "CombT1", "Top4%", "Alt4%", "FPAux", "p50ms", "p95ms"
            )
        )
        sb.appendLine(dash)

        fun appendRow(label: String, row: SubTrackStats) {
            if (row.skippedReason != null) {
                sb.appendLine(String.format(Locale.US, "%-33s | %4d | SKIPPED (%s)", label.take(33), 0, row.skippedReason))
                return
            }
            val fa = row.byFinger[0]
            val fb = row.byFinger[1]
            val fc = row.byFinger[2]
            val c = row.combined
            val top4Str = if (row.isChainSummary) "  -  " else String.format(Locale.US, "%4.1f%%", c.pct(c.top4Exact))
            val alt4Str = if (row.isChainSummary) "  -  " else String.format(Locale.US, "%4.1f%%", c.pct(c.alt4Exact))
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%-33s | %4d | %5.1f%% | %5.1f%% | %5.1f%% | %5.1f%% | %5s | %5s | %5s | %6.2f | %6.2f",
                    label.take(33),
                    c.total,
                    fa.pct(fa.top1Exact),
                    fb.pct(fb.top1Exact),
                    fc.pct(fc.top1Exact),
                    c.pct(c.top1Exact),
                    top4Str,
                    alt4Str,
                    c.fpAuxStr(),
                    c.percentileMs(0.50),
                    c.percentileMs(0.95)
                )
            )
        }

        fun appendSummaryRow(label: String, rows: List<SubTrackStats>) {
            val fa = MetricBucket()
            val fb = MetricBucket()
            val fc = MetricBucket()
            val comb = MetricBucket()
            for (r in rows) {
                if (r.skippedReason != null) continue
                fa.mergeFrom(r.byFinger[0])
                fb.mergeFrom(r.byFinger[1])
                fc.mergeFrom(r.byFinger[2])
                comb.mergeFrom(r.combined)
            }
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%-33s | %4d | %5.1f%% | %5.1f%% | %5.1f%% | %5.1f%% | %4.1f%% | %4.1f%% | %5s | %6.2f | %6.2f",
                    label.take(33),
                    comb.total,
                    fa.pct(fa.top1Exact),
                    fb.pct(fb.top1Exact),
                    fc.pct(fc.top1Exact),
                    comb.pct(comb.top1Exact),
                    comb.pct(comb.top4Exact),
                    comb.pct(comb.alt4Exact),
                    comb.fpAuxStr(),
                    comb.percentileMs(0.50),
                    comb.percentileMs(0.95)
                )
            )
        }

        val trackNames = mapOf(
            1 to "TRACK 1 SUMMARY (Pure Firewall)",
            2 to "TRACK 2 SUMMARY (2-Letter Aux)",
            3 to "TRACK 3 SUMMARY (1-Letter Aux)",
            4 to "TRACK 4 SUMMARY (Inline+Chains)"
        )

        for (tId in 1..4) {
            val rowsForTrack = allRows.filter { it.trackId == tId }
            for (r in rowsForTrack) appendRow(r.name, r)
            sb.appendLine(dash)
            appendSummaryRow(trackNames[tId]!!, rowsForTrack.filter { it.includeInTrackSummary })
            sb.appendLine(dash)
        }

        appendSummaryRow("GRAND COMBINED (T1-T4 core)", allRows.filter { it.includeInTrackSummary })
        sb.appendLine(sep)

        // =========================================================================
        // TABLE 2: T1c Paired Pure-Flypy Firewall Tax Check (120 identical traces)
        // =========================================================================
        sb.appendLine("  TRACK 1c: PAIRED AUX-ON FIREWALL TAX CHECK (120 identical traces: 40/finger)")
        sb.appendLine("----------------------------------+--------+--------+--------+--------+---------+-----------")
        sb.appendLine(
            String.format(
                Locale.US,
                "%-33s | %6s | %6s | %6s | %6s | %7s | %9s",
                "Condition", "F-A T1", "F-B T1", "F-C T1", "CombT1", "ΔTop1", "FP-Aux%"
            )
        )
        sb.appendLine("----------------------------------+--------+--------+--------+--------+---------+-----------")
        val offT1 = t1cOff.combined.pct(t1cOff.combined.top1Exact)
        fun appendTaxRow(label: String, r: SubTrackStats, showDelta: Boolean) {
            val cT1 = r.combined.pct(r.combined.top1Exact)
            val deltaStr = if (showDelta) String.format(Locale.US, "%+6.2f%%", cT1 - offT1) else "  base "
            val fpDetail = String.format(
                Locale.US, "%4.1f%%(%d)",
                r.combined.pct(r.combined.falsePositiveAux, r.combined.pureExpected),
                r.combined.falsePositiveAux
            )
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%-33s | %5.1f%% | %5.1f%% | %5.1f%% | %5.1f%% | %7s | %9s",
                    label,
                    r.byFinger[0].pct(r.byFinger[0].top1Exact),
                    r.byFinger[1].pct(r.byFinger[1].top1Exact),
                    r.byFinger[2].pct(r.byFinger[2].top1Exact),
                    cT1,
                    deltaStr,
                    fpDetail
                )
            )
        }
        appendTaxRow("aux=Off (fresh baseline)", t1cOff, showDelta = false)
        appendTaxRow("aux=Direct (fresh)", t1cDirFresh, showDelta = true)
        appendTaxRow("aux=Direct (adapted 25% aux)", t1cDirAdapted, showDelta = true)
        sb.appendLine(sep)

        // =========================================================================
        // TABLE 3: Dev (40%) vs Held-Out (60%) Anti-Overfitting Split
        // =========================================================================
        sb.appendLine("  DEV (40%) vs HELD-OUT (60%) SPLIT VERIFICATION (anti-overfitting monitor)")
        sb.appendLine("----------------------------------+-------+--------+-------+-------+-------+--------+-------+-------+----------")
        sb.appendLine(
            String.format(
                Locale.US,
                "%-33s | %5s | %6s | %5s | %5s | %5s | %6s | %5s | %5s | %8s",
                "Track", "Dev N", "Dev T1", "DevT4", "DevFP", "HO N", "HO T1", "HO T4", "HO FP", "Δ(D-HO)"
            )
        )
        sb.appendLine("----------------------------------+-------+--------+-------+-------+-------+--------+-------+-------+----------")

        fun appendSplitRow(label: String, rows: List<SubTrackStats>) {
            val d = MetricBucket()
            val h = MetricBucket()
            for (r in rows) {
                if (r.skippedReason != null) continue
                d.mergeFrom(r.dev)
                h.mergeFrom(r.heldOut)
            }
            val dT1 = d.pct(d.top1Exact)
            val hT1 = h.pct(h.top1Exact)
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%-33s | %5d | %5.1f%% | %4.1f%% | %5s | %5d | %5.1f%% | %4.1f%% | %5s | %+7.2f%%",
                    label.take(33),
                    d.total, dT1, d.pct(d.top4Exact), d.fpAuxStr(),
                    h.total, hT1, h.pct(h.top4Exact), h.fpAuxStr(),
                    dT1 - hT1
                )
            )
        }
        for (tId in 1..4) {
            appendSplitRow(trackNames[tId]!!, allRows.filter { it.trackId == tId && it.includeInTrackSummary })
        }
        sb.appendLine("----------------------------------+-------+--------+-------+-------+-------+--------+-------+-------+----------")
        appendSplitRow("OVERALL T1-T4 (core)", allRows.filter { it.includeInTrackSummary })
        sb.appendLine(sep)

        // =========================================================================
        // TABLE 4: Track 5 — Speed / Latency Summary (post-200-decode JIT warmup)
        // =========================================================================
        sb.appendLine("  TRACK 5: SPEED / LATENCY SUMMARY (post-200-decode JIT warmup, 120 traces x 2)")
        sb.appendLine("---------------------+------+------+--------+--------+--------+--------")
        sb.appendLine(
            String.format(
                Locale.US,
                "%-20s | %4s | %4s | %6s | %6s | %6s | %6s",
                "Key Length Bucket", "Gram", "N", "p50ms", "p95ms", "maxms", "meanms"
            )
        )
        sb.appendLine("---------------------+------+------+--------+--------+--------+--------")
        val bucketNames = arrayOf("2-4 keys", "5-8 keys", "9+ keys")
        for (b in 0..2) {
            val off = speedBucketsOff[b]
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%-20s | %4s | %4d | %6.2f | %6.2f | %6.2f | %6.2f",
                    bucketNames[b], "OFF", off.total, off.percentileMs(0.50), off.percentileMs(0.95), off.maxMs(), off.meanMs()
                )
            )
            if (grammarLoaded) {
                val on = speedBucketsOn[b]
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "%-20s | %4s | %4d | %6.2f | %6.2f | %6.2f | %6.2f",
                        bucketNames[b], "ON", on.total, on.percentileMs(0.50), on.percentileMs(0.95), on.maxMs(), on.meanMs()
                    )
                )
            }
        }
        sb.appendLine("---------------------+------+------+--------+--------+--------+--------")
        sb.appendLine(
            String.format(
                Locale.US,
                "%-20s | %4s | %4d | %6.2f | %6.2f | %6.2f | %6.2f",
                "OVERALL", "OFF", speedOverallOff.total,
                speedOverallOff.percentileMs(0.50), speedOverallOff.percentileMs(0.95),
                speedOverallOff.maxMs(), speedOverallOff.meanMs()
            )
        )
        if (grammarLoaded) {
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%-20s | %4s | %4d | %6.2f | %6.2f | %6.2f | %6.2f",
                    "OVERALL", "ON", speedOverallOn.total,
                    speedOverallOn.percentileMs(0.50), speedOverallOn.percentileMs(0.95),
                    speedOverallOn.maxMs(), speedOverallOn.meanMs()
                )
            )
        } else {
            sb.appendLine("OVERALL              |  ON  |    0 | SKIPPED (grammar absent)")
        }
        sb.appendLine(sep)

        // =========================================================================
        // SECTION 5: Top 20 Failures Per Track (Tracks 1-4)
        // =========================================================================
        for (tId in 1..4) {
            val trackRows = allRows.filter { it.trackId == tId && it.includeInTrackSummary && it.failures.isNotEmpty() }
            val picked = selectTopFailures(trackRows, limit = 20)
            sb.appendLine("  TOP ${picked.size} FAILURES — ${trackNames[tId]} (total misses=${trackRows.sumOf { it.failures.size }}):")
            sb.appendLine("----------------------------------------------------------------------------------------------------------------------------")
            picked.forEachIndexed { idx, f ->
                val top3 = f.topResults.joinToString(", ") { r ->
                    String.format(Locale.US, "%s/%s(%.2f)", r.keys, r.text, r.cost)
                }
                val gotKey = f.topResults.firstOrNull()?.keys ?: "<none>"
                val kind = when {
                    f.falsePositiveAux -> "FP_AUX"
                    f.lowerMatched -> "AUX_CASE"
                    f.topResults.any { it.keys == f.expectedKeys } -> "IN_TOP3"
                    else -> "MISS"
                }
                val notePart = if (f.note.isNotEmpty()) " {${f.note}}" else ""
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "  %2d. [%s|%s|%-26s] %s(%s)%s -> %s  [%s] (%s)",
                        idx + 1,
                        f.finger.shortName,
                        f.split.tag,
                        f.subTrack.take(26),
                        f.expectedKeys,
                        f.label,
                        notePart,
                        gotKey,
                        top3,
                        kind
                    )
                )
            }
            sb.appendLine(sep)
        }

        print(sb.toString())
    }

    private fun selectTopFailures(rows: List<SubTrackStats>, limit: Int): List<FailureRecord> {
        val picked = ArrayList<FailureRecord>(limit)
        val seen = HashSet<String>()
        val queues = rows.map { row ->
            val sorted = row.failures.sortedWith(
                compareByDescending<FailureRecord> { it.falsePositiveAux }
                    .thenByDescending { it.lowerMatched }
                    .thenBy { it.finger.ordinal }
                    .thenBy { it.expectedKeys }
            )
            ArrayDeque(sorted)
        }
        var progressed = true
        while (picked.size < limit && progressed) {
            progressed = false
            for (q in queues) {
                if (picked.size >= limit) break
                while (q.isNotEmpty()) {
                    val f = q.removeFirst()
                    val sig = "${f.subTrack}:${f.finger.shortName}:${f.expectedKeys}"
                    if (seen.add(sig)) {
                        picked.add(f)
                        progressed = true
                        break
                    }
                }
            }
        }
        return picked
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
        val file = File(GRAMMAR_PATH)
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
        private val OFF = GlideContext(GlideAux.Off)
        private val DIRECT = GlideContext(GlideAux.Direct)

        private const val GRAMMAR_PATH =
            "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/1c30b631-9813-4e82-acee-294269804343/scratch/wanxiang-lts-zh-hans.gram"

        private fun splitFor(index: Int): Split = if (index % 5 < 2) Split.DEV else Split.HELDOUT

        // =========================================================================
        // Track 1a: 60 machine-verified pure Flypy words
        //   [0..14]  15 adjacent 2-key syllables
        //   [15..24] 10 non-adjacent single-char syllables
        //   [25..34] 10 repeated-letter words
        //   [35..51] 17 common 2-char Flypy words
        //   [52..59]  8 common 3-4 char Flypy words
        // =========================================================================
        private const val T1A_ADJ_END = 15
        private const val T1A_REP_START = 25
        private const val T1A_REP_END = 35

        private val T1A_ALL = listOf(
            // 15 adjacent 2-key syllables
            WordEntry("er", "而"), WordEntry("ui", "是"), WordEntry("de", "的"),
            WordEntry("fg", "疯"), WordEntry("jk", "经"), WordEntry("sd", "赛"),
            WordEntry("rf", "人"), WordEntry("tg", "疼"), WordEntry("yh", "杨"),
            WordEntry("uj", "山"), WordEntry("nm", "年"), WordEntry("yu", "与"),
            WordEntry("re", "热"), WordEntry("iu", "出"), WordEntry("gf", "跟"),
            // 10 single-char non-adjacent syllables
            WordEntry("wo", "我"), WordEntry("ni", "你"), WordEntry("ta", "他"),
            WordEntry("bu", "不"), WordEntry("zd", "在"), WordEntry("yz", "有"),
            WordEntry("qu", "去"), WordEntry("ld", "来"), WordEntry("hc", "好"),
            WordEntry("le", "了"),
            // 10 repeated-letter words
            WordEntry("uuru", "输入"), WordEntry("llge", "两个"), WordEntry("kkdm", "快点"),
            WordEntry("buui", "不是"), WordEntry("ybww", "因为"), WordEntry("gssi", "公司"),
            WordEntry("wwle", "为了"), WordEntry("yixx", "一下"), WordEntry("iifj", "吃饭"),
            WordEntry("guui", "故事"),
            // 17 common 2-char Flypy words
            WordEntry("nihc", "你好"), WordEntry("jbtm", "今天"), WordEntry("vege", "这个"),
            WordEntry("vidc", "知道"), WordEntry("keyi", "可以"), WordEntry("womf", "我们"),
            WordEntry("ufme", "什么"), WordEntry("gszo", "工作"), WordEntry("xpxp", "谢谢"),
            WordEntry("vsgo", "中国"), WordEntry("qiui", "其实"), WordEntry("uihz", "时候"),
            WordEntry("wfti", "问题"), WordEntry("djui", "但是"), WordEntry("soyi", "所以"),
            WordEntry("rugo", "如果"), WordEntry("uijm", "时间"),
            // 8 common 3-4 char Flypy words
            WordEntry("buvidc", "不知道"), WordEntry("jquiuo", "就是说"), WordEntry("zfmeyh", "怎么样"),
            WordEntry("mwgrxi", "没关系"), WordEntry("uurufa", "输入法"), WordEntry("mwwfti", "没问题"),
            WordEntry("yzyisi", "有意思"), WordEntry("buhcyisi", "不好意思")
        )

        // 40 stratified words from T1A_ALL for T1c paired firewall tax check (40 x 3 fingers = 120 traces)
        private val T1C_WORD_INDICES = intArrayOf(
            0, 1, 2, 3, 5, 6, 7, 10, 11, 13,       // 10 adjacent
            15, 16, 17, 18, 19, 21,                 // 6 single-char
            25, 26, 27, 28, 29, 30, 31, 32,         // 8 repeated-letter
            35, 36, 37, 38, 39, 40, 41, 43, 46, 50, // 10 2-char
            52, 53, 54, 55, 56, 59                  // 6 3-4 char
        )

        // Track 1b: 16 verified multi-word continuous clauses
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

        // Track 1b: 10 conversational sentences (8 chunks each = 80 chunks)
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

        // =========================================================================
        // Track 2: 36 verified 2-letter Moqi aux codes (12 non-coll, 12 syl-coll, 12 word-coll)
        // =========================================================================
        private val T2_MOQI_2AUX = listOf(
            // 12 non-colliding (2 aux letters do NOT form a Flypy syllable)
            AuxEntry("niUB", "尼", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("niDB", "泥", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("niFR", "拟", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("uiOZ", "是", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("uiOC", "时", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("uiAL", "十", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("jbRB", "金", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("viKB", "只", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("woFT", "握", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("gwSK", "给", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("uoYX", "说", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("hdZB", "还", collidesWithSyllable = false, collidesWithWord = false),
            // 12 syllable-colliding (2 aux letters form a Flypy syllable, no 4-letter word)
            AuxEntry("niRX", "你", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("deRX", "德", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("hcNZ", "好", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("viUY", "支", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("deBU", "的", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("deRC", "得", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("deTY", "地", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("uiGY", "事", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("dcNU", "岛", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("tmKU", "田", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("tmDX", "添", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("woDN", "涡", collidesWithSyllable = true, collidesWithWord = false),
            // 12 word-colliding (all 4 lowercase letters form a real 4-letter word in glide_flypy.bin)
            AuxEntry("buLE", "部", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("buVU", "步", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("hcKK", "号", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("hcWU", "豪", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("dcZZ", "道", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("dcDM", "盗", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("maVA", "马", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("jbZJ", "进", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("xrZE", "选", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("wwLD", "为", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("jiGE", "即", collidesWithSyllable = true, collidesWithWord = true),
            AuxEntry("naVE", "那", collidesWithSyllable = true, collidesWithWord = true)
        )

        // Track 2d: 18 contextual 2-aux pairs (verified against glide_flypy.bin, Moqi zip, and .gram)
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

        // =========================================================================
        // Track 3: 30 verified 1-letter Moqi aux codes (6 echo-aux + 24 standard)
        // =========================================================================
        private const val T3_ECHO_COUNT = 6

        private val T3_MOQI_1AUX = listOf(
            // 6 echo-aux (aux letter echoes syllable's 2nd key)
            WordEntry("hdD", "海"), WordEntry("ycC", "药"), WordEntry("daA", "大"),
            WordEntry("jmM", "间"), WordEntry("nmM", "粘"), WordEntry("rhH", "穰"),
            // 24 standard 1-aux
            WordEntry("xtX", "学"), WordEntry("uiG", "事"), WordEntry("uiO", "是"),
            WordEntry("uiA", "十"), WordEntry("deB", "的"), WordEntry("deR", "得"),
            WordEntry("deT", "地"), WordEntry("buA", "不"), WordEntry("buL", "部"),
            WordEntry("buV", "步"), WordEntry("niR", "你"), WordEntry("niU", "尼"),
            WordEntry("niD", "泥"), WordEntry("niF", "拟"), WordEntry("hcK", "号"),
            WordEntry("hcN", "好"), WordEntry("dcZ", "道"), WordEntry("dcN", "岛"),
            WordEntry("maV", "马"), WordEntry("rfP", "人"), WordEntry("viK", "只"),
            WordEntry("goK", "国"), WordEntry("xlM", "想"), WordEntry("yiK", "已")
        )

        // Track 3d: 16 contextual 1-aux pairs (verified against .gram)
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

        // =========================================================================
        // Track 4: Inline Aux Inside Words, Word-Final Aux, Sentences, & Chains
        // =========================================================================
        // T4a: 16 1-stroke 2-char words with mid-word 1-aux & 2-aux
        // Note: 孩 verified as `hdZR` -> `hdZzi` in glide_flypy.bin & rime-wanxiang-moqi-fuzhu.zip.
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

        // T4b: 12 1-stroke 2-char words with word-final 1-aux & 2-aux
        private val T4B_FINAL_WORD_AUX = listOf(
            WordEntry("xtxiV", "学习"), WordEntry("xtxiVD", "学习"),
            WordEntry("uijmR", "事件"), WordEntry("uijmRN", "事件"),
            WordEntry("uijmM", "时间"), WordEntry("uijmMO", "时间"),
            WordEntry("nihcN", "你好"), WordEntry("jbtmA", "今天"),
            WordEntry("wftiO", "问题"), WordEntry("gszoR", "工作"),
            WordEntry("vidcZ", "知道"), WordEntry("vegeR", "这个")
        )

        // T4c: 14 1-stroke 3-4 char sentences with inline aux (.gram ON)
        private val T4C_INLINE_SENTENCES = listOf(
            WordEntry("woxtXxi", "我学习"), WordEntry("woxlxtXxi", "我想学习"),
            WordEntry("vegeuiGjm", "这个事件"), WordEntry("vegeuiOjm", "这个时间"),
            WordEntry("jbtmxtXxi", "今天学习"), WordEntry("womfxtXxi", "我们学习"),
            WordEntry("niuiOufme", "你是什么"), WordEntry("wodeuiG", "我的事"),
            WordEntry("wodeuiGY", "我的事"), WordEntry("diyibuV", "第一步"),
            WordEntry("diyibuVU", "第一步"), WordEntry("vejmuiG", "这件事"),
            WordEntry("vejmuiGY", "这件事"), WordEntry("womfuiGjm", "我们事件")
        )

        // T4d: 10 2-glide & 3-glide sequential chains via GlideComposition (24 glides total)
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

        // Track 5: 14 verified 9+ key clauses & inline-aux sentences for latency benchmarking
        private val T5_LONG_CLAUSES = listOf(
            WordEntry("woxlxtXxi", "我想学习"), WordEntry("vegeuiGjm", "这个事件"),
            WordEntry("vegeuiOjm", "这个时间"), WordEntry("jbtmxtXxi", "今天学习"),
            WordEntry("womfxtXxi", "我们学习"), WordEntry("niuiOufme", "你是什么"),
            WordEntry("womfuiGjm", "我们事件"), WordEntry("jbtmtmqihfhc", "今天天气很好"),
            WordEntry("wobuvidcufme", "我不知道什么"), WordEntry("womfyiqiquba", "我们一起去吧"),
            WordEntry("vegewftihfda", "这个问题很大"), WordEntry("ufmeuihzhvld", "什么时候回来"),
            WordEntry("keyibhwoyixx", "可以帮我一下"), WordEntry("fwihgjxpnile", "非常感谢你了")
        )

        // Profile adaptation training corpus (25% Moqi aux / 75% pure Flypy)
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
