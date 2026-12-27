/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.GlideAlternatives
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
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic accuracy and latency benchmark harness for [GlideDecoder].
 *
 * Models realistic human glide trajectories (spatial noise, systematic offset, touch-down/lift-off
 * overshoot, Bezier corner rounding, speed modulation, repeated-letter gestures, optional pre-aux
 * pauses, and one-handed thumb shortfall) across 11 evaluation categories covering pure Xiaohe Flypy,
 * short adjacent-key syllables, multi-word & contextual glides, Moqi auxiliary codes (1- & 2-letter,
 * non-colliding & syllable/word-colliding, with/without pauses, fresh/adapted profiles, with/without
 * librime-octagram grammar), repeated letters, normal & narrow one-handed thumb swiping, non-#1
 * homophones with context & grammar, and a 500-trace real-world mixed user session.
 *
 * All Flypy key sequences and Moqi auxiliary codes are verified against `glide_flypy.bin`.
 */
class GlideAccuracyBenchmark {

    enum class RepeatStyle { AUTO_MIX, DWELL, CIRCLE, OUT_AND_BACK }

    enum class TraceMode { REALISTIC, TEST_FINGER }

    data class SimConfig(
        val keyNoise: Float = 0.22f,
        val traceOffsetSigma: Float = 0.10f,
        val touchOffsetY: Float = 0.08f,
        val startAlongMean: Float = -0.06f,
        val startAlongSigma: Float = 0.08f,
        val endAlongMean: Float = 0.10f,
        val endAlongSigma: Float = 0.10f,
        val cornerCutRatio: Float = 0.22f,
        val hairpinOvershoot: Float = 0.08f,
        val paceMin: Float = 0.80f,
        val paceMax: Float = 1.25f,
        val repeatStyle: RepeatStyle = RepeatStyle.AUTO_MIX,
        val restBeforeAuxMs: Int = 0,
        val thumb: GlideThumb? = null,
        val thumbPull: Float = 0f,
        val mode: TraceMode = TraceMode.REALISTIC,
        val layout: GlideLayout = RealisticSwipeSimulator.layout,
        val verticalKeyHeightNoise: Float? = null
    )

    /**
     * Simulates realistic human finger/thumb traces over a QWERTY layout.
     */
    object RealisticSwipeSimulator {
        private const val SCREEN_WIDTH = 1080f
        private const val NARROW_KEY_WIDTH = 84f
        private const val NARROW_KEY_HEIGHT = 162f

        val layout: GlideLayout = TestFinger.layout
        val rightThumb: GlideThumb = TestFinger.rightThumb
        val leftThumb: GlideThumb = GlideThumb(0f, 4.3f * layout.keyHeight, 10f * layout.keyWidth)

        // Narrow one-handed layouts (78% shrunk width: keyWidth = 84f, keyHeight = 162f, screenWidth = 1080f)
        val narrowRightLayout: GlideLayout = createQwertyLayout(
            NARROW_KEY_WIDTH, NARROW_KEY_HEIGHT, offsetX = SCREEN_WIDTH - 10f * NARROW_KEY_WIDTH
        )
        val narrowLeftLayout: GlideLayout = createQwertyLayout(
            NARROW_KEY_WIDTH, NARROW_KEY_HEIGHT, offsetX = 0f
        )
        val narrowRightThumb: GlideThumb = GlideThumb(SCREEN_WIDTH, 4.3f * NARROW_KEY_HEIGHT, SCREEN_WIDTH)
        val narrowLeftThumb: GlideThumb = GlideThumb(0f, 4.3f * NARROW_KEY_HEIGHT, SCREEN_WIDTH)

        private fun createQwertyLayout(keyWidth: Float, keyHeight: Float, offsetX: Float = 0f): GlideLayout {
            val x = FloatArray(26)
            val y = FloatArray(26)
            listOf("qwertyuiop" to 0f, "asdfghjkl" to 0.5f, "zxcvbnm" to 1.5f).forEachIndexed { row, (keys, indent) ->
                keys.forEachIndexed { column, c ->
                    x[c - 'a'] = offsetX + (column + indent + 0.5f) * keyWidth
                    y[c - 'a'] = (row + 0.5f) * keyHeight
                }
            }
            return GlideLayout(x, y, keyWidth, keyHeight)
        }

        // Matches GlideReach's smooth far-key shortfall geometry
        private const val THUMB_COMFORTABLE = 0.7f
        private const val THUMB_SOFTNESS = 0.15f

        private data class KeyRun(
            val letter: Int,
            val count: Int,
            val preAuxRestMs: Int
        )

        fun simulate(keys: String, config: SimConfig = SimConfig(), random: Random = Random(1)): GlidePath {
            require(keys.isNotEmpty()) { "keys must not be empty" }
            if (config.mode == TraceMode.TEST_FINGER) {
                return simulateTestFinger(keys, config, random)
            }
            val activeLayout = config.layout
            val kw = activeLayout.keyWidth
            val kh = activeLayout.keyHeight
            val noiseX = config.keyNoise * kw
            val noiseY = config.verticalKeyHeightNoise?.let { it * kh } ?: (config.keyNoise * kw)
            val runs = parseRuns(keys, config.restBeforeAuxMs)
            val m = runs.size

            // Per-trace systematic offset (bias + trace-level drift)
            val traceOffX = clampedGaussian(random, 2.2f) * config.traceOffsetSigma * kw
            val traceOffY = (config.touchOffsetY + clampedGaussian(random, 2.2f) * config.traceOffsetSigma) * kw

            // Compute noisy key target coordinates
            val tx = FloatArray(m)
            val ty = FloatArray(m)
            for (i in 0 until m) {
                val c = runs[i].letter
                var px = activeLayout.centerX[c]
                var py = activeLayout.centerY[c]
                if (config.thumb != null && config.thumbPull != 0f) {
                    val (pullX, pullY) = thumbPullShift(px, py, config.thumb, config.thumbPull)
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
                    val shift0 = (config.startAlongMean + clampedGaussian(random, 2.0f) * config.startAlongSigma) * kw
                    tx[0] += dx0 / d0 * shift0
                    ty[0] += dy0 / d0 * shift0
                }
                val dx1 = tx[m - 1] - tx[m - 2]
                val dy1 = ty[m - 1] - ty[m - 2]
                val d1 = hypot(dx1, dy1)
                if (d1 > 1e-3f) {
                    val shift1 = (config.endAlongMean + clampedGaussian(random, 2.0f) * config.endAlongSigma) * kw
                    tx[m - 1] += dx1 / d1 * shift1
                    ty[m - 1] += dy1 / d1 * shift1
                }
            }

            val pace = config.paceMin + random.nextFloat() * (config.paceMax - config.paceMin)
            val points = ArrayList<Triple<Float, Float, Int>>(64)
            var time = 0

            fun appendPoint(x: Float, y: Float, dt: Int) {
                time += max(0, dt)
                points += Triple(x, y, time)
            }

            // Edge case: single unique key (e.g. "ii" or "aa")
            if (m == 1) {
                points += Triple(tx[0], ty[0], 0)
                if (runs[0].count > 1) {
                    time = emitRepeatGestures(
                        points, tx[0], ty[0], time, runs[0].count - 1,
                        config.repeatStyle, pace, random, kw
                    )
                } else {
                    appendPoint(tx[0] + 0.02f * kw, ty[0], 24)
                }
                if (runs[0].preAuxRestMs > 0) {
                    appendPoint(tx[0], ty[0], runs[0].preAuxRestMs)
                }
                return TestFinger.path(points)
            }

            // Precompute corner geometry for each interior waypoint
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

                // Do not cut a corner if the finger repeats or pauses here
                if (runs[i].count > 1 || runs[i].preAuxRestMs > 0) continue

                val minSeg = min(lenIn, lenOut)
                if (theta > 2.35f) {
                    // Hairpin reversal: slight overshoot past the key before turning back
                    val over = config.hairpinOvershoot * kw * (0.7f + 0.6f * random.nextFloat())
                    ctrlX[i] = tx[i] + uInX * over
                    ctrlY[i] = ty[i] + uInY * over
                    val r = min(minSeg * 0.14f, 0.18f * kw)
                    entryX[i] = tx[i] - uInX * r
                    entryY[i] = ty[i] - uInY * r
                    exitX[i] = tx[i] + uOutX * r
                    exitY[i] = ty[i] + uOutY * r
                    hasCurve[i] = true
                } else if (theta > 0.12f) {
                    // Smooth quadratic Bezier corner cut
                    val cutScale = config.cornerCutRatio * (1f - 0.30f * (theta / PI.toFloat()))
                    val r = min(minSeg * min(cutScale, 0.40f), 0.42f * kw)
                    entryX[i] = tx[i] - uInX * r
                    entryY[i] = ty[i] - uInY * r
                    exitX[i] = tx[i] + uOutX * r
                    exitY[i] = ty[i] + uOutY * r
                    hasCurve[i] = true
                }
            }

            // Start point
            points += Triple(tx[0], ty[0], 0)
            // Brief initial touch-down dwell
            appendPoint(tx[0], ty[0], (14 + random.nextInt(14)))
            if (runs[0].count > 1) {
                time = emitRepeatGestures(
                    points, tx[0], ty[0], time, runs[0].count - 1,
                    config.repeatStyle, pace, random, kw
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
                val dist = hypot(ex - sx, ey - sy)

                // Speed profile: faster on straightaways, slower near corners / endpoints
                val startSlow = if (i == 0 || runs[i].count > 1 || runs[i].preAuxRestMs > 0) 0.65f else (1f - 0.25f * (turnAngle[i] / PI.toFloat()))
                val endSlow = if (i + 1 == m - 1 || runs[i + 1].count > 1 || runs[i + 1].preAuxRestMs > 0) 0.65f else (1f - 0.25f * (turnAngle[i + 1] / PI.toFloat()))
                val baseMs = ((38f + (dist / kw) * 34f) * pace / (0.5f * (startSlow + endSlow)).coerceAtLeast(0.5f)).roundToInt()
                val steps = max(2, baseMs / 8)

                for (s in 1..steps) {
                    val u = s.toFloat() / steps
                    // Mild S-curve easing when starting/stopping at endpoints or pauses; nearly linear in flight
                    val easeStrength = if (startSlow < 0.75f || endSlow < 0.75f) 0.65f else 0.25f
                    val smooth = u * u * (3f - 2f * u)
                    val p = u * (1f - easeStrength) + smooth * easeStrength
                    val px = sx + (ex - sx) * p
                    val py = sy + (ey - sy) * p
                    val dt = max(6, (baseMs.toFloat() / steps + (random.nextFloat() - 0.5f) * 2f).roundToInt())
                    appendPoint(px, py, dt)
                }

                val nextIdx = i + 1
                if (nextIdx < m - 1) {
                    if (hasCurve[nextIdx]) {
                        // Quadratic Bezier curve through (entry -> ctrl -> exit), slower on sharper turns
                        val arcLen = hypot(ctrlX[nextIdx] - entryX[nextIdx], ctrlY[nextIdx] - entryY[nextIdx]) +
                            hypot(exitX[nextIdx] - ctrlX[nextIdx], exitY[nextIdx] - ctrlY[nextIdx])
                        val turnSlowdown = 1f + 0.9f * (turnAngle[nextIdx] / PI.toFloat())
                        val curveMs = max(18, ((18f + (arcLen / kw) * 42f) * turnSlowdown * pace).roundToInt())
                        val cSteps = max(3, curveMs / 8)
                        for (s in 1..cSteps) {
                            val u = s.toFloat() / cSteps
                            val inv = 1f - u
                            val px = inv * inv * entryX[nextIdx] + 2f * inv * u * ctrlX[nextIdx] + u * u * exitX[nextIdx]
                            val py = inv * inv * entryY[nextIdx] + 2f * inv * u * ctrlY[nextIdx] + u * u * exitY[nextIdx]
                            val dt = max(6, (curveMs.toFloat() / cSteps + (random.nextFloat() - 0.5f) * 2f).roundToInt())
                            appendPoint(px, py, dt)
                        }
                    } else {
                        // Sharp stop / repeat / pre-aux rest directly at waypoint nextIdx
                        val turnDwell = (12 + 24 * (turnAngle[nextIdx] / PI.toFloat())).roundToInt()
                        appendPoint(tx[nextIdx], ty[nextIdx], turnDwell)
                        if (runs[nextIdx].count > 1) {
                            time = emitRepeatGestures(
                                points, tx[nextIdx], ty[nextIdx], time, runs[nextIdx].count - 1,
                                config.repeatStyle, pace, random, kw
                            )
                        }
                        if (runs[nextIdx].preAuxRestMs > 0) {
                            appendPoint(tx[nextIdx], ty[nextIdx], runs[nextIdx].preAuxRestMs)
                        }
                    }
                } else {
                    // Final waypoint
                    if (runs[nextIdx].count > 1) {
                        time = emitRepeatGestures(
                            points, tx[nextIdx], ty[nextIdx], time, runs[nextIdx].count - 1,
                            config.repeatStyle, pace, random, kw
                        )
                    }
                    // Brief lift-off dwell
                    appendPoint(tx[nextIdx], ty[nextIdx], 16 + random.nextInt(16))
                }
            }

            return TestFinger.path(points)
        }

        private fun parseRuns(keys: String, restBeforeAuxMs: Int): List<KeyRun> {
            val firstAuxIdx = keys.indexOfFirst { it in 'A'..'Z' }
            val runs = ArrayList<KeyRun>(keys.length)
            var i = 0
            while (i < keys.length) {
                val c = keys[i].lowercaseChar() - 'a'
                var count = 1
                var endIdx = i
                // Keep repeated letters together, unless a pre-aux rest sits right on the boundary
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
            points: MutableList<Triple<Float, Float, Int>>,
            cx: Float,
            cy: Float,
            startTime: Int,
            extraHits: Int,
            style: RepeatStyle,
            pace: Float,
            random: Random,
            kw: Float = layout.keyWidth
        ): Int {
            var t = startTime
            val chosen = when (style) {
                RepeatStyle.AUTO_MIX -> when (random.nextInt(3)) {
                    0 -> RepeatStyle.DWELL
                    1 -> RepeatStyle.CIRCLE
                    else -> RepeatStyle.OUT_AND_BACK
                }
                else -> style
            }
            repeat(extraHits) {
                when (chosen) {
                    RepeatStyle.DWELL -> {
                        val dwellMs = ((150 + random.nextInt(65)) * pace).roundToInt()
                        // Stay within MIN_MOVE so GlideTrace records a genuine dwell
                        t += dwellMs
                        points += Triple(cx, cy, t)
                    }
                    RepeatStyle.CIRCLE -> {
                        val radius = (0.24f + random.nextFloat() * 0.08f) * kw
                        val steps = 16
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
                            t += max(6, (8f * pace).roundToInt())
                            points += Triple(cx + rx, cy + ry, t)
                        }
                    }
                    RepeatStyle.OUT_AND_BACK -> {
                        val dist = (0.34f + random.nextFloat() * 0.16f) * kw
                        val angle = random.nextFloat() * 2f * PI.toFloat()
                        val dx = dist * cos(angle)
                        val dy = dist * sin(angle)
                        val half = 7
                        for (s in 1..half) {
                            val u = s.toFloat() / half
                            t += max(6, (8f * pace).roundToInt())
                            points += Triple(cx + dx * u, cy + dy * u, t)
                        }
                        for (s in half - 1 downTo 0) {
                            val u = s.toFloat() / half
                            t += max(6, (8f * pace).roundToInt())
                            points += Triple(cx + dx * u, cy + dy * u, t)
                        }
                    }
                    RepeatStyle.AUTO_MIX -> Unit
                }
            }
            return t
        }

        private fun thumbPullShift(px: Float, py: Float, thumb: GlideThumb, pull: Float): Pair<Float, Float> {
            val dx = thumb.rootX - px
            val dy = thumb.rootY - py
            val distance = sqrt(dx * dx + dy * dy)
            if (distance < 1e-3f || thumb.screenWidth <= 0f) return 0f to 0f
            val beyond = distance / thumb.screenWidth - THUMB_COMFORTABLE
            if (beyond <= 0f) return 0f to 0f
            val stretch = thumb.screenWidth * beyond * beyond / (beyond + THUMB_SOFTNESS)
            val mag = pull * stretch
            return (mag * dx / distance) to (mag * dy / distance)
        }

        private fun simulateTestFinger(keys: String, config: SimConfig, random: Random): GlidePath {
            val lower = keys.lowercase(Locale.US)
            val base = TestFinger.draw(lower, config.keyNoise, random)
            val firstAux = keys.indexOfFirst { it in 'A'..'Z' }
            if (config.restBeforeAuxMs <= 0 || firstAux <= 0) return base
            val keyBeforeAux = lower[firstAux - 1]
            val idx = base.x.indices.minByOrNull {
                hypot(base.x[it] - layout.centerX[keyBeforeAux - 'a'], base.y[it] - layout.centerY[keyBeforeAux - 'a'])
            } ?: return base
            return GlidePath(
                base.x, base.y,
                IntArray(base.t.size) { if (it > idx) base.t[it] + config.restBeforeAuxMs else base.t[it] }
            )
        }

        private fun clampedGaussian(random: Random, maxAbs: Float): Float =
            random.nextGaussian().toFloat().coerceIn(-maxAbs, maxAbs)
    }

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
        val category: String,
        val expectedKeys: String,
        val label: String,
        val topResults: List<GlideResult>,
        val lowerMatched: Boolean,
        val note: String = ""
    )

    private class CategoryStats(
        val name: String,
        val includeInOverall: Boolean = true
    ) {
        var total = 0
        var top1Exact = 0
        var top1Lower = 0
        var top4Exact = 0
        var alt4Exact = 0
        val latenciesNs = ArrayList<Long>()
        val failures = ArrayList<FailureRecord>()
        var skippedReason: String? = null

        fun record(
            expectedKeys: String,
            label: String,
            results: List<GlideResult>,
            elapsedNs: Long,
            note: String = ""
        ) {
            total++
            latenciesNs += elapsedNs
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

            if (exact1) top1Exact++
            if (lower1) top1Lower++
            if (inTop4) top4Exact++
            if (inAlt4) alt4Exact++

            if (!exact1) {
                failures += FailureRecord(name, expectedKeys, label, results.take(3), lower1, note)
            }
        }

        fun pct(count: Int): Float = if (total == 0) 0f else 100f * count / total

        fun percentileMs(p: Double): Double {
            if (latenciesNs.isEmpty()) return 0.0
            val sorted = latenciesNs.sorted()
            val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.lastIndex)
            return sorted[idx] / 1_000_000.0
        }

        fun maxMs(): Double = if (latenciesNs.isEmpty()) 0.0 else latenciesNs.max() / 1_000_000.0
    }

    @Test
    fun runAccuracyBenchmark() {
        val model = loadModel()
        Assert.assertTrue("model loaded", model.wordCount > 10_000)
        val (grammar, grammarFile) = loadGrammar()
        try {
            val allStats = ArrayList<CategoryStats>()

            // Warm up JIT briefly before timing
            run {
                val warmupDecoder = GlideDecoder(model, grammar)
                val warmupPath = RealisticSwipeSimulator.simulate("nihc", SimConfig(), Random(0))
                repeat(5) {
                    warmupDecoder.decode(warmupPath, layout, DIRECT, GlideAlternatives.RESULTS)
                }
            }

            // =====================================================================
            // Cat 1: Single-word pure Flypy (1-4 chars, two-hand, realistic noise)
            // =====================================================================
            run {
                val decoder = GlideDecoder(model)
                val statsRealistic = CategoryStats("Cat1: Pure Flypy (realistic)")
                val rng = Random(101)
                val cfg = SimConfig(keyNoise = 0.22f, traceOffsetSigma = 0.10f)
                repeat(3) {
                    for (w in CAT1_WORDS) {
                        val path = RealisticSwipeSimulator.simulate(w.keys, cfg, rng)
                        evalOne(decoder, path, GlideContext(), w.keys, w.label, statsRealistic)
                    }
                }
                allStats += statsRealistic

                // Comparison baseline using TestFinger.draw (excluded from realistic overall average)
                val statsTestFinger = CategoryStats("Cat1b: Pure Flypy (TestFinger)", includeInOverall = false)
                val rngTf = Random(102)
                val cfgTf = SimConfig(keyNoise = 0.22f, mode = TraceMode.TEST_FINGER)
                for (w in CAT1_WORDS) {
                    val path = RealisticSwipeSimulator.simulate(w.keys, cfgTf, rngTf)
                    evalOne(decoder, path, GlideContext(), w.keys, w.label, statsTestFinger)
                }
                allStats += statsTestFinger
            }

            // =====================================================================
            // Cat 2: Short adjacent-key 2-letter glides
            // =====================================================================
            run {
                val decoder = GlideDecoder(model)
                val stats = CategoryStats("Cat2: Short adjacent-key 2-char")
                val rng = Random(201)
                val cfg = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f)
                repeat(3) {
                    for (w in CAT2_ADJACENT_SYLLABLES) {
                        val path = RealisticSwipeSimulator.simulate(w.keys, cfg, rng)
                        evalOne(decoder, path, GlideContext(), w.keys, w.label, stats)
                    }
                }
                allStats += stats
            }

            // =====================================================================
            // Cat 3: Multi-word continuous & sequential context-dependent glides
            // =====================================================================
            run {
                val decoderNoGram = GlideDecoder(model)
                val decoderWithGram = grammar?.let { GlideDecoder(model, it) }

                // Cat 3a: Continuous multi-word clauses in one stroke
                val stats3aNoGram = CategoryStats("Cat3a: Multi-word (no gram)")
                val stats3aGram = CategoryStats("Cat3a: Multi-word (+gram)", includeInOverall = grammar != null)
                if (grammar == null) stats3aGram.skippedReason = "grammar absent"
                val rng3a = Random(301)
                val cfg3a = SimConfig(keyNoise = 0.22f, traceOffsetSigma = 0.10f)
                repeat(3) {
                    for (w in CAT3_MULTI_WORD_CLAUSES) {
                        val path = RealisticSwipeSimulator.simulate(w.keys, cfg3a, rng3a)
                        evalOne(decoderNoGram, path, GlideContext(), w.keys, w.label, stats3aNoGram)
                        if (decoderWithGram != null) {
                            evalOne(decoderWithGram, path, GlideContext(), w.keys, w.label, stats3aGram)
                        }
                    }
                }
                allStats += stats3aNoGram
                allStats += stats3aGram

                // Cat 3b: Sequential context-dependent glides (previousText + previousSyllable)
                val stats3bNoCtx = CategoryStats("Cat3b: Seq glide (no ctx)")
                val stats3bCtxGram = CategoryStats("Cat3b: Seq glide (ctx+gram)", includeInOverall = grammar != null)
                if (grammar == null) stats3bCtxGram.skippedReason = "grammar absent"
                val rng3b = Random(302)
                val cfg3b = SimConfig(keyNoise = 0.24f, traceOffsetSigma = 0.10f)
                repeat(2) {
                    for (c in CAT3_CONTEXT_PAIRS) {
                        val path = RealisticSwipeSimulator.simulate(c.keys, cfg3b, rng3b)
                        evalOne(decoderNoGram, path, GlideContext(), c.keys, "${c.previousText}|${c.label}", stats3bNoCtx)
                        if (decoderWithGram != null) {
                            val ctx = GlideContext(
                                previousSyllable = c.previousSyllable,
                                previousText = c.previousText
                            )
                            evalOne(decoderWithGram, path, ctx, c.keys, "${c.previousText}|${c.label}", stats3bCtxGram)
                        }
                    }
                }
                allStats += stats3bNoCtx
                allStats += stats3bCtxGram
            }

            // =====================================================================
            // Cat 4: Moqi Aux — Single char + 2-letter aux (Direct mode)
            // =====================================================================
            val adaptedAuxProfile = buildAdaptedMoqiProfile(Random(499))
            run {
                val freshDecoder = GlideDecoder(model)
                val adaptedDecoder = GlideDecoder(model, profile = adaptedAuxProfile)

                val stats4aNonColl = CategoryStats("Cat4a: 2-aux 0ms fresh (non-coll)")
                val stats4aColl = CategoryStats("Cat4a: 2-aux 0ms fresh (coll)")
                val stats4bPause = CategoryStats("Cat4b: 2-aux 300ms fresh (all)")
                val stats4cAdapted = CategoryStats("Cat4c: 2-aux 0ms adapted (all)")

                val rng4a = Random(401)
                val rng4b = Random(402)
                val cfgNoPause = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 0)
                val cfgPause = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 300)

                repeat(2) {
                    for (a in CAT4_MOQI_2AUX) {
                        val pathNoPause = RealisticSwipeSimulator.simulate(a.keys, cfgNoPause, rng4a)
                        val tag = if (a.collidesWithWord) "word-coll" else if (a.collidesWithSyllable) "syl-coll" else "non-coll"
                        val targetBucket = if (a.collidesWithSyllable || a.collidesWithWord) stats4aColl else stats4aNonColl
                        evalOne(freshDecoder, pathNoPause, DIRECT, a.keys, a.label, targetBucket, note = tag)
                        evalOne(adaptedDecoder, pathNoPause, DIRECT, a.keys, a.label, stats4cAdapted, note = tag)

                        val pathPause = RealisticSwipeSimulator.simulate(a.keys, cfgPause, rng4b)
                        evalOne(freshDecoder, pathPause, DIRECT, a.keys, a.label, stats4bPause, note = "$tag,300ms")
                    }
                }
                allStats += stats4aNonColl
                allStats += stats4aColl
                allStats += stats4bPause
                allStats += stats4cAdapted

                // Cat 4d: 2-aux with previousText + grammar (0ms & 300ms pause)
                val stats4dNoPause = CategoryStats("Cat4d: 2-aux 0ms ctx+gram", includeInOverall = grammar != null)
                val stats4dPause = CategoryStats("Cat4d: 2-aux 300ms ctx+gram", includeInOverall = grammar != null)
                if (grammar == null) {
                    stats4dNoPause.skippedReason = "grammar absent"
                    stats4dPause.skippedReason = "grammar absent"
                } else {
                    val gramDecoder = GlideDecoder(model, grammar)
                    val rng4d0 = Random(403)
                    val rng4d3 = Random(404)
                    repeat(2) {
                        for (c in CAT4_AUX_CONTEXT_PAIRS) {
                            val ctx = GlideContext(
                                aux = GlideAux.Direct,
                                previousSyllable = c.previousSyllable,
                                previousText = c.previousText
                            )
                            val p0 = RealisticSwipeSimulator.simulate(c.keys, cfgNoPause, rng4d0)
                            evalOne(gramDecoder, p0, ctx, c.keys, "${c.previousText}|${c.label}", stats4dNoPause, note = "ctx,0ms")
                            val p3 = RealisticSwipeSimulator.simulate(c.keys, cfgPause, rng4d3)
                            evalOne(gramDecoder, p3, ctx, c.keys, "${c.previousText}|${c.label}", stats4dPause, note = "ctx,300ms")
                        }
                    }
                }
                allStats += stats4dNoPause
                allStats += stats4dPause
            }

            // =====================================================================
            // Cat 5: Moqi Aux — Single char + 1-letter aux
            // =====================================================================
            run {
                val freshDecoder = GlideDecoder(model)
                val adaptedDecoder = GlideDecoder(model, profile = adaptedAuxProfile)
                val stats5aFresh = CategoryStats("Cat5a: 1-aux 0ms fresh")
                val stats5bPause = CategoryStats("Cat5b: 1-aux 300ms fresh")
                val stats5cAdapted = CategoryStats("Cat5c: 1-aux 0ms adapted")
                val stats5dCtx = CategoryStats("Cat5d: 1-aux 0ms ctx+gram", includeInOverall = grammar != null)
                if (grammar == null) stats5dCtx.skippedReason = "grammar absent"

                val rng5a = Random(501)
                val rng5b = Random(502)
                val cfg0 = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 0)
                val cfg3 = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 300)

                repeat(2) {
                    for (w in CAT5_MOQI_1AUX) {
                        val p0 = RealisticSwipeSimulator.simulate(w.keys, cfg0, rng5a)
                        evalOne(freshDecoder, p0, DIRECT, w.keys, w.label, stats5aFresh)
                        evalOne(adaptedDecoder, p0, DIRECT, w.keys, w.label, stats5cAdapted)
                        val p3 = RealisticSwipeSimulator.simulate(w.keys, cfg3, rng5b)
                        evalOne(freshDecoder, p3, DIRECT, w.keys, w.label, stats5bPause, note = "300ms")
                    }
                }
                if (grammar != null) {
                    val gramDecoder = GlideDecoder(model, grammar)
                    val rng5d = Random(503)
                    repeat(2) {
                        for (c in CAT5_1AUX_CONTEXT_PAIRS) {
                            val ctx = GlideContext(
                                aux = GlideAux.Direct,
                                previousSyllable = c.previousSyllable,
                                previousText = c.previousText
                            )
                            val p = RealisticSwipeSimulator.simulate(c.keys, cfg0, rng5d)
                            evalOne(gramDecoder, p, ctx, c.keys, "${c.previousText}|${c.label}", stats5dCtx, note = "ctx,0ms")
                        }
                    }
                }
                allStats += stats5aFresh
                allStats += stats5bPause
                allStats += stats5cAdapted
                allStats += stats5dCtx
            }

            // =====================================================================
            // Cat 6: Moqi Aux — Multi-char word + 1/2 aux & phrase with aux
            // =====================================================================
            run {
                val freshDecoder = GlideDecoder(model)
                val adaptedDecoder = GlideDecoder(model, profile = adaptedAuxProfile)
                val stats6aAdapted = CategoryStats("Cat6a: Multi+aux 0ms adapted")
                val stats6bPause = CategoryStats("Cat6b: Multi+aux 300ms fresh")
                val rng6a = Random(601)
                val rng6b = Random(602)
                val cfg0 = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 0)
                val cfg3 = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 300)

                repeat(2) {
                    for (w in CAT6_MULTI_AND_PHRASE_AUX) {
                        val p0 = RealisticSwipeSimulator.simulate(w.keys, cfg0, rng6a)
                        evalOne(adaptedDecoder, p0, DIRECT, w.keys, w.label, stats6aAdapted)
                    }
                }
                for (w in CAT6_MULTI_AND_PHRASE_AUX) {
                    val p3 = RealisticSwipeSimulator.simulate(w.keys, cfg3, rng6b)
                    evalOne(freshDecoder, p3, DIRECT, w.keys, w.label, stats6bPause, note = "300ms")
                }
                allStats += stats6aAdapted
                allStats += stats6bPause
            }

            // =====================================================================
            // Cat 7: Repeated-letter glides (dwell, circle, out-and-back)
            // =====================================================================
            run {
                val decoder = GlideDecoder(model)
                val statsDwell = CategoryStats("Cat7a: Repeat (dwell)")
                val statsCircle = CategoryStats("Cat7b: Repeat (circle)")
                val statsBack = CategoryStats("Cat7c: Repeat (out-and-back)")
                val styles = listOf(
                    RepeatStyle.DWELL to statsDwell,
                    RepeatStyle.CIRCLE to statsCircle,
                    RepeatStyle.OUT_AND_BACK to statsBack
                )
                styles.forEachIndexed { idx, (style, stats) ->
                    val rng = Random(701L + idx)
                    repeat(2) {
                        for (w in CAT7_REPEATED_WORDS) {
                            val hasAux = w.keys.any { it in 'A'..'Z' }
                            val cfg = SimConfig(
                                keyNoise = 0.20f,
                                traceOffsetSigma = 0.09f,
                                repeatStyle = style,
                                restBeforeAuxMs = if (hasAux) 250 else 0
                            )
                            val ctx = if (hasAux) DIRECT else GlideContext()
                            val path = RealisticSwipeSimulator.simulate(w.keys, cfg, rng)
                            evalOne(decoder, path, ctx, w.keys, w.label, stats, note = style.name.lowercase(Locale.US))
                        }
                    }
                }
                allStats += statsDwell
                allStats += statsCircle
                allStats += statsBack
            }

            // =====================================================================
            // Cat 8: One-handed thumb mode (right & left thumb, unadapted vs adapted)
            // =====================================================================
            val (rightAdapted, leftAdapted) = run {
                val rightThumb = RealisticSwipeSimulator.rightThumb
                val leftThumb = RealisticSwipeSimulator.leftThumb
                val rightAdapted = buildAdaptedThumbProfile(rightThumb, pull = 0.40f, Random(898))
                val leftAdapted = buildAdaptedThumbProfile(leftThumb, pull = 0.40f, Random(899))

                val stats8RUn = CategoryStats("Cat8a: R-Thumb (unadapted)")
                val stats8RAd = CategoryStats("Cat8b: R-Thumb (adapted)")
                val stats8LUn = CategoryStats("Cat8c: L-Thumb (unadapted)")
                val stats8LAd = CategoryStats("Cat8d: L-Thumb (adapted)")

                val decRUn = GlideDecoder(model).apply { thumb = rightThumb }
                val decRAd = GlideDecoder(model, profile = rightAdapted).apply { thumb = rightThumb }
                val decLUn = GlideDecoder(model).apply { thumb = leftThumb }
                val decLAd = GlideDecoder(model, profile = leftAdapted).apply { thumb = leftThumb }

                val cfgR = SimConfig(
                    keyNoise = 0.24f, traceOffsetSigma = 0.12f,
                    thumb = rightThumb, thumbPull = 0.40f
                )
                val cfgL = SimConfig(
                    keyNoise = 0.24f, traceOffsetSigma = 0.12f,
                    thumb = leftThumb, thumbPull = 0.40f
                )
                val rngR = Random(801)
                val rngL = Random(802)

                for (w in CAT8_THUMB_WORDS) {
                    val pR = RealisticSwipeSimulator.simulate(w.keys, cfgR, rngR)
                    evalOne(decRUn, pR, GlideContext(), w.keys, w.label, stats8RUn, note = "R-un")
                    evalOne(decRAd, pR, GlideContext(), w.keys, w.label, stats8RAd, note = "R-ad")

                    val pL = RealisticSwipeSimulator.simulate(w.keys, cfgL, rngL)
                    evalOne(decLUn, pL, GlideContext(), w.keys, w.label, stats8LUn, note = "L-un")
                    evalOne(decLAd, pL, GlideContext(), w.keys, w.label, stats8LAd, note = "L-ad")
                }
                allStats += stats8RUn
                allStats += stats8RAd
                allStats += stats8LUn
                allStats += stats8LAd
                rightAdapted to leftAdapted
            }

            // =====================================================================
            // Cat 9: Narrow one-handed keyboard (78% width: 84x162, R & L thumb)
            // =====================================================================
            val (narrowRightAdapted, narrowLeftAdapted) = run {
                val narrowRightLayout = RealisticSwipeSimulator.narrowRightLayout
                val narrowLeftLayout = RealisticSwipeSimulator.narrowLeftLayout
                val narrowRightThumb = RealisticSwipeSimulator.narrowRightThumb
                val narrowLeftThumb = RealisticSwipeSimulator.narrowLeftThumb

                val narrowRightAdapted = buildAdaptedNarrowThumbProfile(
                    narrowRightLayout, narrowRightThumb, pull = 0.40f, verticalNoise = 0.22f, Random(998)
                )
                val narrowLeftAdapted = buildAdaptedNarrowThumbProfile(
                    narrowLeftLayout, narrowLeftThumb, pull = 0.40f, verticalNoise = 0.22f, Random(999)
                )

                val stats9RUn = CategoryStats("Cat9a: Narrow R-Thumb (unadapted)", includeInOverall = false)
                val stats9RAd = CategoryStats("Cat9b: Narrow R-Thumb (adapted)", includeInOverall = false)
                val stats9LUn = CategoryStats("Cat9c: Narrow L-Thumb (unadapted)", includeInOverall = false)
                val stats9LAd = CategoryStats("Cat9d: Narrow L-Thumb (adapted)", includeInOverall = false)

                val decNRUn = GlideDecoder(model).apply { thumb = narrowRightThumb }
                val decNRAd = GlideDecoder(model, profile = narrowRightAdapted).apply { thumb = narrowRightThumb }
                val decNLUn = GlideDecoder(model).apply { thumb = narrowLeftThumb }
                val decNLAd = GlideDecoder(model, profile = narrowLeftAdapted).apply { thumb = narrowLeftThumb }

                val cfgNR = SimConfig(
                    keyNoise = 0.22f, traceOffsetSigma = 0.12f,
                    thumb = narrowRightThumb, thumbPull = 0.40f,
                    layout = narrowRightLayout, verticalKeyHeightNoise = 0.22f
                )
                val cfgNL = SimConfig(
                    keyNoise = 0.22f, traceOffsetSigma = 0.12f,
                    thumb = narrowLeftThumb, thumbPull = 0.40f,
                    layout = narrowLeftLayout, verticalKeyHeightNoise = 0.22f
                )
                val rngNR = Random(901)
                val rngNL = Random(902)

                for (w in CAT8_THUMB_WORDS) {
                    val pR = RealisticSwipeSimulator.simulate(w.keys, cfgNR, rngNR)
                    evalOne(decNRUn, pR, GlideContext(), w.keys, w.label, stats9RUn, note = "NR-un", decodeLayout = narrowRightLayout)
                    evalOne(decNRAd, pR, GlideContext(), w.keys, w.label, stats9RAd, note = "NR-ad", decodeLayout = narrowRightLayout)

                    val pL = RealisticSwipeSimulator.simulate(w.keys, cfgNL, rngNL)
                    evalOne(decNLUn, pL, GlideContext(), w.keys, w.label, stats9LUn, note = "NL-un", decodeLayout = narrowLeftLayout)
                    evalOne(decNLAd, pL, GlideContext(), w.keys, w.label, stats9LAd, note = "NL-ad", decodeLayout = narrowLeftLayout)
                }
                allStats += stats9RUn
                allStats += stats9RAd
                allStats += stats9LUn
                allStats += stats9LAd
                narrowRightAdapted to narrowLeftAdapted
            }

            // =====================================================================
            // Cat 10: Non-#1 Homophones + Context + Grammar (20 verified pairs)
            // =====================================================================
            run {
                val decoderNoGram = GlideDecoder(model)
                val decoderWithGram = grammar?.let { GlideDecoder(model, it) }

                val stats10NoCtx = CategoryStats("Cat10a: Homophone (no ctx)", includeInOverall = false)
                val stats10CtxGram = CategoryStats("Cat10b: Homophone (ctx+gram)", includeInOverall = false)
                if (grammar == null) stats10CtxGram.skippedReason = "grammar absent"

                val rng10 = Random(1001)
                val cfg10 = SimConfig(keyNoise = 0.22f, traceOffsetSigma = 0.10f)
                repeat(3) {
                    for (c in CAT10_HOMOPHONE_PAIRS) {
                        val path = RealisticSwipeSimulator.simulate(c.keys, cfg10, rng10)
                        val lbl = "${c.previousText}|${c.label}"
                        evalOne(decoderNoGram, path, GlideContext(), c.keys, lbl, stats10NoCtx, note = "no-ctx")
                        if (decoderWithGram != null) {
                            val ctx = GlideContext(
                                previousSyllable = c.previousSyllable,
                                previousText = c.previousText
                            )
                            evalOne(decoderWithGram, path, ctx, c.keys, lbl, stats10CtxGram, note = "ctx+gram")
                        }
                    }
                }
                allStats += stats10NoCtx
                allStats += stats10CtxGram
            }

            // =====================================================================
            // Cat 11: Real-World Mixed User Session (500 traces, Commercial Benchmark)
            // =====================================================================
            val cat11Stats = CategoryStats("Cat11: Real-World Session (500)", includeInOverall = false)
            val cat11Slices = run {
                val sessionProfile = buildAdaptedSessionProfile(Random(1199))
                val sessionDecoder = GlideDecoder(model, grammar, profile = sessionProfile)

                val rightThumb = RealisticSwipeSimulator.rightThumb
                val leftThumb = RealisticSwipeSimulator.leftThumb
                val narrowRightLayout = RealisticSwipeSimulator.narrowRightLayout
                val narrowLeftLayout = RealisticSwipeSimulator.narrowLeftLayout
                val narrowRightThumb = RealisticSwipeSimulator.narrowRightThumb
                val narrowLeftThumb = RealisticSwipeSimulator.narrowLeftThumb

                val thumbRDec = GlideDecoder(model, grammar, profile = rightAdapted).apply { thumb = rightThumb }
                val thumbLDec = GlideDecoder(model, grammar, profile = leftAdapted).apply { thumb = leftThumb }
                val narrowRDec = GlideDecoder(model, grammar, profile = narrowRightAdapted).apply { thumb = narrowRightThumb }
                val narrowLDec = GlideDecoder(model, grammar, profile = narrowLeftAdapted).apply { thumb = narrowLeftThumb }

                val sliceFlypy = CategoryStats("  55% Pure Flypy + seq ctx", includeInOverall = false)
                val sliceClauses = CategoryStats("  15% Multi-word clauses", includeInOverall = false)
                val sliceAux = CategoryStats("  15% Moqi 1/2-letter aux", includeInOverall = false)
                val sliceThumb = CategoryStats("  10% One-handed thumb (N+W)", includeInOverall = false)
                val sliceRepeat = CategoryStats("   5% Repeated-letter words", includeInOverall = false)

                val rng11 = Random(1101)

                // 1) 55% (275 traces): Pure Flypy single & multi-char words with realistic sequential sentence context
                val cfgFlypy = SimConfig(keyNoise = 0.21f, traceOffsetSigma = 0.09f)
                var flypyCount = 0
                while (flypyCount < 275) {
                    for (sentence in CAT11_SENTENCES) {
                        if (flypyCount >= 275) break
                        var prevText = ""
                        var prevSyl = ""
                        for (w in sentence) {
                            if (flypyCount >= 275) break
                            val path = RealisticSwipeSimulator.simulate(w.keys, cfgFlypy, rng11)
                            val ctx = GlideContext(
                                aux = GlideAux.Direct,
                                previousSyllable = prevSyl,
                                previousText = prevText
                            )
                            val lbl = if (prevText.isEmpty()) w.label else "${prevText.takeLast(2)}|${w.label}"
                            evalOneMulti(sessionDecoder, path, ctx, w.keys, lbl, cat11Stats, sliceFlypy, note = "flypy")
                            prevText = (prevText + w.label).takeLast(6)
                            prevSyl = w.keys.takeLast(2)
                            flypyCount++
                        }
                    }
                }

                // 2) 15% (75 traces): Multi-word continuous clauses (15 verified clauses x 5 rounds)
                val cfgClause = SimConfig(keyNoise = 0.21f, traceOffsetSigma = 0.09f)
                val sessionClauses = CAT3_MULTI_WORD_CLAUSES + CAT11_EXTRA_CLAUSES
                repeat(5) {
                    for (w in sessionClauses) {
                        val path = RealisticSwipeSimulator.simulate(w.keys, cfgClause, rng11)
                        evalOneMulti(sessionDecoder, path, DIRECT, w.keys, w.label, cat11Stats, sliceClauses, note = "clause")
                    }
                }

                // 3) 15% (75 traces): Moqi 1- and 2-letter aux glides
                //    (20 x 0ms adapted + 15 x 280ms pause + 25 contextual aux + 15 word/phrase+aux)
                val cfgAux0 = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 0)
                val cfgAux280 = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 280)
                for (i in 0 until 12) {
                    val a = CAT4_MOQI_2AUX[(i * 3) % CAT4_MOQI_2AUX.size]
                    val p = RealisticSwipeSimulator.simulate(a.keys, cfgAux0, rng11)
                    evalOneMulti(sessionDecoder, p, DIRECT, a.keys, a.label, cat11Stats, sliceAux, note = "2aux,0ms")
                }
                for (i in 0 until 8) {
                    val w = CAT5_MOQI_1AUX[(i * 2) % CAT5_MOQI_1AUX.size]
                    val p = RealisticSwipeSimulator.simulate(w.keys, cfgAux0, rng11)
                    evalOneMulti(sessionDecoder, p, DIRECT, w.keys, w.label, cat11Stats, sliceAux, note = "1aux,0ms")
                }
                for (i in 0 until 10) {
                    val a = CAT4_MOQI_2AUX[(i * 3 + 1) % CAT4_MOQI_2AUX.size]
                    val p = RealisticSwipeSimulator.simulate(a.keys, cfgAux280, rng11)
                    evalOneMulti(sessionDecoder, p, DIRECT, a.keys, a.label, cat11Stats, sliceAux, note = "2aux,280ms")
                }
                for (i in 0 until 5) {
                    val w = CAT5_MOQI_1AUX[(i * 3 + 1) % CAT5_MOQI_1AUX.size]
                    val p = RealisticSwipeSimulator.simulate(w.keys, cfgAux280, rng11)
                    evalOneMulti(sessionDecoder, p, DIRECT, w.keys, w.label, cat11Stats, sliceAux, note = "1aux,280ms")
                }
                for (i in 0 until 15) {
                    val c = CAT4_AUX_CONTEXT_PAIRS[i]
                    val cfg = if (i % 2 == 0) cfgAux0 else cfgAux280
                    val ctx = GlideContext(aux = GlideAux.Direct, previousSyllable = c.previousSyllable, previousText = c.previousText)
                    val p = RealisticSwipeSimulator.simulate(c.keys, cfg, rng11)
                    evalOneMulti(sessionDecoder, p, ctx, c.keys, "${c.previousText}|${c.label}", cat11Stats, sliceAux, note = "ctx-2aux")
                }
                for (i in 0 until 10) {
                    val c = CAT5_1AUX_CONTEXT_PAIRS[i]
                    val cfg = if (i % 2 == 0) cfgAux0 else cfgAux280
                    val ctx = GlideContext(aux = GlideAux.Direct, previousSyllable = c.previousSyllable, previousText = c.previousText)
                    val p = RealisticSwipeSimulator.simulate(c.keys, cfg, rng11)
                    evalOneMulti(sessionDecoder, p, ctx, c.keys, "${c.previousText}|${c.label}", cat11Stats, sliceAux, note = "ctx-1aux")
                }
                for (i in 0 until 15) {
                    val w = CAT6_MULTI_AND_PHRASE_AUX[(i * CAT6_MULTI_AND_PHRASE_AUX.size) / 15]
                    val cfg = if (i % 2 == 0) cfgAux0 else cfgAux280
                    val p = RealisticSwipeSimulator.simulate(w.keys, cfg, rng11)
                    evalOneMulti(sessionDecoder, p, DIRECT, w.keys, w.label, cat11Stats, sliceAux, note = "word+aux")
                }

                // 4) 10% (50 traces): One-handed thumb glides (25 normal + 25 narrow, adapted)
                val cfgNormR = SimConfig(keyNoise = 0.22f, traceOffsetSigma = 0.10f, thumb = rightThumb, thumbPull = 0.40f)
                val cfgNormL = SimConfig(keyNoise = 0.22f, traceOffsetSigma = 0.10f, thumb = leftThumb, thumbPull = 0.40f)
                val cfgNarR = SimConfig(
                    keyNoise = 0.22f, traceOffsetSigma = 0.10f,
                    thumb = narrowRightThumb, thumbPull = 0.40f,
                    layout = narrowRightLayout, verticalKeyHeightNoise = 0.22f
                )
                val cfgNarL = SimConfig(
                    keyNoise = 0.22f, traceOffsetSigma = 0.10f,
                    thumb = narrowLeftThumb, thumbPull = 0.40f,
                    layout = narrowLeftLayout, verticalKeyHeightNoise = 0.22f
                )
                for ((idx, w) in CAT8_THUMB_WORDS.withIndex()) {
                    if (idx % 2 == 0) {
                        val p = RealisticSwipeSimulator.simulate(w.keys, cfgNormR, rng11)
                        evalOneMulti(thumbRDec, p, DIRECT, w.keys, w.label, cat11Stats, sliceThumb, note = "thumb-R")
                    } else {
                        val p = RealisticSwipeSimulator.simulate(w.keys, cfgNormL, rng11)
                        evalOneMulti(thumbLDec, p, DIRECT, w.keys, w.label, cat11Stats, sliceThumb, note = "thumb-L")
                    }
                }
                for ((idx, w) in CAT8_THUMB_WORDS.withIndex()) {
                    if (idx % 2 == 0) {
                        val p = RealisticSwipeSimulator.simulate(w.keys, cfgNarR, rng11)
                        evalOneMulti(
                            narrowRDec, p, DIRECT, w.keys, w.label, cat11Stats, sliceThumb,
                            note = "narrow-R", decodeLayout = narrowRightLayout
                        )
                    } else {
                        val p = RealisticSwipeSimulator.simulate(w.keys, cfgNarL, rng11)
                        evalOneMulti(
                            narrowLDec, p, DIRECT, w.keys, w.label, cat11Stats, sliceThumb,
                            note = "narrow-L", decodeLayout = narrowLeftLayout
                        )
                    }
                }

                // 5) 5% (25 traces): Repeated-letter words (mix of dwell, circle, out-and-back)
                val repeatStyles = listOf(RepeatStyle.DWELL, RepeatStyle.CIRCLE, RepeatStyle.OUT_AND_BACK)
                for (i in 0 until 25) {
                    val w = CAT7_REPEATED_WORDS[i % CAT7_REPEATED_WORDS.size]
                    val style = repeatStyles[i % repeatStyles.size]
                    val hasAux = w.keys.any { it in 'A'..'Z' }
                    val cfg = SimConfig(
                        keyNoise = 0.20f,
                        traceOffsetSigma = 0.09f,
                        repeatStyle = style,
                        restBeforeAuxMs = if (hasAux) 280 else 0
                    )
                    val p = RealisticSwipeSimulator.simulate(w.keys, cfg, rng11)
                    evalOneMulti(
                        sessionDecoder, p, DIRECT, w.keys, w.label, cat11Stats, sliceRepeat,
                        note = "rep-${style.name.lowercase(Locale.US)}"
                    )
                }

                allStats += cat11Stats
                listOf(sliceFlypy, sliceClauses, sliceAux, sliceThumb, sliceRepeat)
            }

            printReport(model, grammar != null, allStats, cat11Stats, cat11Slices)

            val totalEvaluated = allStats.sumOf { it.total }
            Assert.assertTrue("total evaluated > 0", totalEvaluated > 0)
            Assert.assertTrue("overall top1 > 0", allStats.sumOf { it.top1Exact } > 0)
            Assert.assertEquals("Cat11 real-world session trace count", 500, cat11Stats.total)
        } finally {
            grammarFile?.close()
        }
    }

    private fun evalOne(
        decoder: GlideDecoder,
        path: GlidePath,
        context: GlideContext,
        expectedKeys: String,
        label: String,
        stats: CategoryStats,
        note: String = "",
        decodeLayout: GlideLayout = layout
    ) {
        val t0 = System.nanoTime()
        val results = decoder.decode(path, decodeLayout, context, GlideAlternatives.RESULTS)
        val elapsedNs = System.nanoTime() - t0
        assertContract(results, GlideAlternatives.RESULTS)
        stats.record(expectedKeys, label, results, elapsedNs, note)
    }

    private fun evalOneMulti(
        decoder: GlideDecoder,
        path: GlidePath,
        context: GlideContext,
        expectedKeys: String,
        label: String,
        primaryStats: CategoryStats,
        sliceStats: CategoryStats,
        note: String = "",
        decodeLayout: GlideLayout = layout
    ) {
        val t0 = System.nanoTime()
        val results = decoder.decode(path, decodeLayout, context, GlideAlternatives.RESULTS)
        val elapsedNs = System.nanoTime() - t0
        assertContract(results, GlideAlternatives.RESULTS)
        primaryStats.record(expectedKeys, label, results, elapsedNs, note)
        sliceStats.record(expectedKeys, label, results, elapsedNs, note)
    }

    private fun buildAdaptedMoqiProfile(random: Random): GlideProfile {
        val profile = GlideProfile()
        val cfg = SimConfig(keyNoise = 0.18f, traceOffsetSigma = 0.08f, restBeforeAuxMs = 0)
        // Train profile with a realistic mix of Moqi aux (~50%) and normal Flypy (~50%)
        val auxSamples = listOf(
            "niRX", "niDB", "uiOZ", "uiGY", "deBU", "deRC", "deTY", "hcNZ", "hcKK",
            "buLE", "buVU", "dcZZ", "dcNU", "jbZJ", "viKB", "maVA", "woFT", "tmKU"
        )
        val normalSamples = listOf(
            "nihc", "jbtm", "vege", "vidc", "keyi", "womf", "ufme", "yixx", "gszo",
            "wfti", "djui", "ybww", "soyi", "rugo", "uijm", "ugho", "uzji", "dmnc"
        )
        repeat(2) {
            for (k in auxSamples) {
                val p = RealisticSwipeSimulator.simulate(k, cfg, random)
                profile.observe(p, layout, k, confirmed = true, probability = 0.9f)
            }
            for (k in normalSamples) {
                val p = RealisticSwipeSimulator.simulate(k, cfg, random)
                profile.observe(p, layout, k, confirmed = true, probability = 0.9f)
            }
        }
        return profile
    }

    private fun buildAdaptedThumbProfile(thumb: GlideThumb, pull: Float, random: Random): GlideProfile {
        val profile = GlideProfile().forThumb()
        val cfg = SimConfig(keyNoise = 0.22f, traceOffsetSigma = 0.10f, thumb = thumb, thumbPull = pull)
        val trainingWords = listOf(
            "nihc", "jbtm", "vege", "vidc", "keyi", "womf", "ufme", "yixx", "gszo", "xpxp",
            "vsgo", "qiui", "wfti", "djui", "ybww", "soyi", "rugo", "yijk", "fwih", "pgyz",
            "uijm", "ugho", "uzji", "dmnc", "mwyz", "xmzd", "jtde", "xihr", "mktm", "dajx"
        )
        repeat(2) {
            for (k in trainingWords) {
                val p = RealisticSwipeSimulator.simulate(k, cfg, random)
                profile.observe(p, layout, k, confirmed = true, probability = 0.9f, thumb = thumb)
            }
        }
        return profile
    }

    private fun buildAdaptedNarrowThumbProfile(
        narrowLayout: GlideLayout,
        thumb: GlideThumb,
        pull: Float,
        verticalNoise: Float,
        random: Random
    ): GlideProfile {
        val profile = GlideProfile().forThumb()
        val cfg = SimConfig(
            keyNoise = 0.22f,
            traceOffsetSigma = 0.10f,
            thumb = thumb,
            thumbPull = pull,
            layout = narrowLayout,
            verticalKeyHeightNoise = verticalNoise
        )
        val trainingWords = listOf(
            "nihc", "jbtm", "vege", "vidc", "keyi", "womf", "ufme", "yixx", "gszo", "xpxp",
            "vsgo", "qiui", "wfti", "djui", "ybww", "soyi", "rugo", "yijk", "fwih", "pgyz",
            "uijm", "ugho", "uzji", "dmnc", "mwyz", "xmzd", "jtde", "xihr", "mktm", "dajx"
        )
        repeat(2) {
            for (k in trainingWords) {
                val p = RealisticSwipeSimulator.simulate(k, cfg, random)
                profile.observe(p, narrowLayout, k, confirmed = true, probability = 0.9f, thumb = thumb)
            }
        }
        return profile
    }

    private fun buildAdaptedSessionProfile(random: Random): GlideProfile {
        val profile = GlideProfile()
        val cfg = SimConfig(keyNoise = 0.20f, traceOffsetSigma = 0.09f, restBeforeAuxMs = 0)
        // Active Xiaohe Flypy + Moqi user (~20% aux, ~80% pure Flypy incl. repeated letters)
        val auxSamples = listOf(
            "niRX", "niDB", "uiOZ", "uiGY", "deRC", "deTY",
            "buLE", "buVU", "hcKK", "dcZZ", "niR", "uiG"
        )
        val normalSamples = listOf(
            "nihc", "jbtm", "vege", "vidc", "keyi", "womf", "ufme", "yixx",
            "gszo", "uuru", "xpxp", "vsgo", "wfti", "djui", "ybww", "soyi",
            "rugo", "uijm", "ugho", "uzji", "dmnc", "gssi", "buui", "wwle"
        )
        repeat(2) {
            for (k in auxSamples) {
                val p = RealisticSwipeSimulator.simulate(k, cfg, random)
                profile.observe(p, layout, k, confirmed = true, probability = 0.9f, auxEnabled = true)
            }
            repeat(2) {
                for (k in normalSamples) {
                    val p = RealisticSwipeSimulator.simulate(k, cfg, random)
                    profile.observe(p, layout, k, confirmed = true, probability = 0.9f, auxEnabled = true)
                }
            }
        }
        return profile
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

    private fun printReport(
        model: GlideModel,
        grammarLoaded: Boolean,
        statsList: List<CategoryStats>,
        cat11Stats: CategoryStats,
        cat11Slices: List<CategoryStats>
    ) {
        val sb = StringBuilder()
        sb.appendLine()
        sb.appendLine("===========================================================================================================")
        sb.appendLine("  GLIDE ACCURACY & LATENCY BENCHMARK REPORT")
        sb.appendLine(
            "  Model: words=${model.wordCount}, nodes=${model.nodeCount} | " +
                "Grammar: ${if (grammarLoaded) "LOADED ($GRAMMAR_PATH)" else "ABSENT (grammar rows skipped)"}"
        )
        sb.appendLine("===========================================================================================================")
        sb.appendLine(
            String.format(
                Locale.US,
                "%-34s | %4s | %6s | %7s | %6s | %6s | %6s | %6s | %6s",
                "Category", "N", "Top1%", "Lower1%", "Top4%", "Alt4%", "p50ms", "p95ms", "maxms"
            )
        )
        sb.appendLine("-----------------------------------+------+--------+---------+--------+--------+--------+--------+-------")

        for (s in statsList) {
            if (s.skippedReason != null) {
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "%-34s | %4d | SKIPPED (%s)",
                        s.name, 0, s.skippedReason
                    )
                )
            } else {
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "%-34s | %4d | %5.1f%% | %6.1f%% | %5.1f%% | %5.1f%% | %6.2f | %6.2f | %6.2f",
                        s.name,
                        s.total,
                        s.pct(s.top1Exact),
                        s.pct(s.top1Lower),
                        s.pct(s.top4Exact),
                        s.pct(s.alt4Exact),
                        s.percentileMs(0.50),
                        s.percentileMs(0.95),
                        s.maxMs()
                    )
                )
            }
        }

        val overallRows = statsList.filter { it.includeInOverall && it.total > 0 }
        val overallN = overallRows.sumOf { it.total }
        val overallTop1 = overallRows.sumOf { it.top1Exact }
        val overallLower1 = overallRows.sumOf { it.top1Lower }
        val overallTop4 = overallRows.sumOf { it.top4Exact }
        val overallAlt4 = overallRows.sumOf { it.alt4Exact }
        val allLatencies = overallRows.flatMap { it.latenciesNs }.sorted()
        val p50All = if (allLatencies.isEmpty()) 0.0 else allLatencies[((allLatencies.size - 1) * 0.50).roundToInt()] / 1_000_000.0
        val p95All = if (allLatencies.isEmpty()) 0.0 else allLatencies[((allLatencies.size - 1) * 0.95).roundToInt()] / 1_000_000.0
        val maxAll = if (allLatencies.isEmpty()) 0.0 else allLatencies.last() / 1_000_000.0

        sb.appendLine("-----------------------------------+------+--------+---------+--------+--------+--------+--------+-------")
        sb.appendLine(
            String.format(
                Locale.US,
                "%-34s | %4d | %5.1f%% | %6.1f%% | %5.1f%% | %5.1f%% | %6.2f | %6.2f | %6.2f",
                "OVERALL WEIGHTED (Cat1-8)",
                overallN,
                100f * overallTop1 / max(1, overallN),
                100f * overallLower1 / max(1, overallN),
                100f * overallTop4 / max(1, overallN),
                100f * overallAlt4 / max(1, overallN),
                p50All, p95All, maxAll
            )
        )
        sb.appendLine(
            String.format(
                Locale.US,
                "%-34s | %4d | %5.1f%% | %6.1f%% | %5.1f%% | %5.1f%% | %6.2f | %6.2f | %6.2f",
                "REALISTIC MIXED SESSION (Cat11)",
                cat11Stats.total,
                cat11Stats.pct(cat11Stats.top1Exact),
                cat11Stats.pct(cat11Stats.top1Lower),
                cat11Stats.pct(cat11Stats.top4Exact),
                cat11Stats.pct(cat11Stats.alt4Exact),
                cat11Stats.percentileMs(0.50),
                cat11Stats.percentileMs(0.95),
                cat11Stats.maxMs()
            )
        )
        val totalAllRows = statsList.sumOf { it.total }
        val totalCaseMismatch = overallRows.sumOf { it.top1Lower - it.top1Exact }
        sb.appendLine(
            String.format(
                Locale.US,
                "  Total traces evaluated (Cat1-11 incl. TestFinger): %d | Cat1-8 aux case-only mismatches: %d (%.1f%%)",
                totalAllRows, totalCaseMismatch, 100f * totalCaseMismatch / max(1, overallN)
            )
        )
        sb.appendLine("===========================================================================================================")

        // Select top 25 most informative failure examples across all realistic categories (Cat1-11 excl. TestFinger)
        val diagnosticRows = statsList.filter { it.total > 0 && !it.name.startsWith("Cat1b:") }
        val selectedFailures = selectInformativeFailures(diagnosticRows, limit = 25)
        sb.appendLine("  TOP ${selectedFailures.size} MOST INFORMATIVE FAILURES (expected -> got [top3] (costs)):")
        sb.appendLine("-----------------------------------------------------------------------------------------------------------")
        selectedFailures.forEachIndexed { idx, f ->
            val top3Str = f.topResults.joinToString(", ") { r ->
                String.format(Locale.US, "%s/%s(%.2f)", r.keys, r.text, r.cost)
            }
            val gotKey = f.topResults.firstOrNull()?.keys ?: "<none>"
            val tag = when {
                f.lowerMatched -> "AUX_CASE_MISMATCH"
                f.topResults.any { it.keys == f.expectedKeys } -> "IN_TOP3"
                else -> "MISS"
            }
            val notePart = if (f.note.isNotEmpty()) " {${f.note}}" else ""
            sb.appendLine(
                String.format(
                    Locale.US,
                    "  %2d. [%-28s] %s(%s)%s -> %s  [%s] (%s)",
                    idx + 1,
                    f.category.take(28),
                    f.expectedKeys,
                    f.label,
                    notePart,
                    gotKey,
                    top3Str,
                    tag
                )
            )
        }
        sb.appendLine("===========================================================================================================")
        sb.appendLine(
            String.format(
                Locale.US,
                "  REAL-WORLD SESSION ACCURACY (Cat11 — %d traces | Grammar: %s | Commercial target >= 95.0%%)",
                cat11Stats.total,
                if (grammarLoaded) "ON" else "OFF"
            )
        )
        sb.appendLine(
            String.format(
                Locale.US,
                "  Top1: %5.1f%%  |  Lower1: %5.1f%%  |  Top4: %5.1f%%  |  Alt4: %5.1f%%  |  p50: %5.2fms  |  p95: %5.2fms  |  max: %5.2fms",
                cat11Stats.pct(cat11Stats.top1Exact),
                cat11Stats.pct(cat11Stats.top1Lower),
                cat11Stats.pct(cat11Stats.top4Exact),
                cat11Stats.pct(cat11Stats.alt4Exact),
                cat11Stats.percentileMs(0.50),
                cat11Stats.percentileMs(0.95),
                cat11Stats.maxMs()
            )
        )
        sb.appendLine("-----------------------------------+------+--------+---------+--------+--------+--------+--------+-------")
        for (slice in cat11Slices) {
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%-34s | %4d | %5.1f%% | %6.1f%% | %5.1f%% | %5.1f%% | %6.2f | %6.2f | %6.2f",
                    slice.name,
                    slice.total,
                    slice.pct(slice.top1Exact),
                    slice.pct(slice.top1Lower),
                    slice.pct(slice.top4Exact),
                    slice.pct(slice.alt4Exact),
                    slice.percentileMs(0.50),
                    slice.percentileMs(0.95),
                    slice.maxMs()
                )
            )
        }
        sb.appendLine("===========================================================================================================")
        print(sb.toString())
    }

    private fun selectInformativeFailures(rows: List<CategoryStats>, limit: Int): List<FailureRecord> {
        val picked = ArrayList<FailureRecord>(limit)
        val seenKeys = HashSet<String>()

        // Round-robin across categories, preferring unique expectedKeys and AUX_CASE_MISMATCH first
        val queues = rows.map { row ->
            val sorted = row.failures.sortedWith(
                compareByDescending<FailureRecord> { it.lowerMatched }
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
                    val sig = "${f.category}:${f.expectedKeys}"
                    if (seenKeys.add(sig)) {
                        picked += f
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
        private val layout = TestFinger.layout
        private val DIRECT = GlideContext(GlideAux.Direct)

        private const val GRAMMAR_PATH =
            "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/1c30b631-9813-4e82-acee-294269804343/scratch/wanxiang-lts-zh-hans.gram"

        // Cat 1: 30 multi-char conversational words + 20 single chars (all verified in glide_flypy.bin)
        private val CAT1_WORDS = listOf(
            WordEntry("nihc", "你好"),
            WordEntry("jbtm", "今天"),
            WordEntry("vege", "这个"),
            WordEntry("vidc", "知道"),
            WordEntry("keyi", "可以"),
            WordEntry("womf", "我们"),
            WordEntry("ufme", "什么"),
            WordEntry("yixx", "一下"),
            WordEntry("gszo", "工作"),
            WordEntry("uuru", "输入"),
            WordEntry("xpxp", "谢谢"),
            WordEntry("vsgo", "中国"),
            WordEntry("jquiuo", "就是说"),
            WordEntry("buvidc", "不知道"),
            WordEntry("zfmeyh", "怎么样"),
            WordEntry("mwgrxi", "没关系"),
            WordEntry("qiui", "其实"),
            WordEntry("uihz", "时候"),
            WordEntry("wfti", "问题"),
            WordEntry("djui", "但是"),
            WordEntry("ybww", "因为"),
            WordEntry("soyi", "所以"),
            WordEntry("rugo", "如果"),
            WordEntry("yijk", "已经"),
            WordEntry("fwih", "非常"),
            WordEntry("pgyz", "朋友"),
            WordEntry("uijm", "时间"),
            WordEntry("ugho", "生活"),
            WordEntry("uzji", "手机"),
            WordEntry("dmnc", "电脑"),
            // Single chars
            WordEntry("wo", "我"),
            WordEntry("ni", "你"),
            WordEntry("ta", "他"),
            WordEntry("de", "的"),
            WordEntry("ui", "是"),
            WordEntry("bu", "不"),
            WordEntry("zd", "在"),
            WordEntry("yz", "有"),
            WordEntry("qu", "去"),
            WordEntry("ld", "来"),
            WordEntry("hc", "好"),
            WordEntry("le", "了"),
            WordEntry("ma", "吗"),
            WordEntry("ba", "吧"),
            WordEntry("dz", "都"),
            WordEntry("yc", "要"),
            WordEntry("hv", "会"),
            WordEntry("ng", "能"),
            WordEntry("jq", "就"),
            WordEntry("ye", "也")
        )

        // Cat 2: 20 verified adjacent-key 2-letter Flypy syllables in glide_flypy.bin
        private val CAT2_ADJACENT_SYLLABLES = listOf(
            WordEntry("er", "而"),
            WordEntry("ui", "是"),
            WordEntry("io", "戳"),
            WordEntry("de", "的"),
            WordEntry("fg", "疯"),
            WordEntry("jk", "经"),
            WordEntry("sd", "赛"),
            WordEntry("rf", "人"),
            WordEntry("tg", "疼"),
            WordEntry("yh", "杨"),
            WordEntry("uj", "山"),
            WordEntry("ik", "踹"),
            WordEntry("bn", "表"),
            WordEntry("nm", "年"),
            WordEntry("cv", "崔"),
            WordEntry("yu", "与"),
            WordEntry("re", "热"),
            WordEntry("iu", "出"),
            WordEntry("gf", "跟"),
            WordEntry("kj", "看")
        )

        // Cat 3a: 12 natural multi-word clauses glided in one continuous stroke (verified in glide_flypy.bin)
        private val CAT3_MULTI_WORD_CLAUSES = listOf(
            WordEntry("niiilema", "你吃了吗"),
            WordEntry("wobuvidc", "我不知道"),
            WordEntry("jbtmtmqi", "今天天气"),
            WordEntry("nizdgjma", "你在干嘛"),
            WordEntry("woyejtde", "我也觉得"),
            WordEntry("vegewfti", "这个问题"),
            WordEntry("ufmeuihz", "什么时候"),
            WordEntry("keyibhwo", "可以帮我"),
            WordEntry("mwyzgrxi", "没有关系"),
            WordEntry("yiqiquba", "一起去吧"),
            WordEntry("xpxpnile", "谢谢你了"),
            WordEntry("vfdejxde", "真的假的")
        )

        // Cat 3b: 16 sequential context-dependent glides (verified against glide_flypy.bin & wanxiang-lts-zh-hans.gram)
        private val CAT3_CONTEXT_PAIRS = listOf(
            ContextEntry("今天", "tm", "tmqi", "天气"),
            ContextEntry("天气", "qi", "hfhc", "很好"),
            ContextEntry("我们", "mf", "yiqi", "一起"),
            ContextEntry("一起", "qi", "quba", "去吧"),
            ContextEntry("这个", "ge", "wfti", "问题"),
            ContextEntry("问题", "ti", "hfda", "很大"),
            ContextEntry("什么", "me", "uihz", "时候"),
            ContextEntry("谢谢", "xp", "nile", "你了"),
            ContextEntry("没有", "yz", "grxi", "关系"),
            ContextEntry("可以", "yi", "bhwo", "帮我"),
            ContextEntry("我", "wo", "buvidc", "不知道"),
            ContextEntry("我也", "ye", "jtde", "觉得"),
            ContextEntry("很有", "yz", "yisi", "意思"),
            ContextEntry("非常", "ih", "fhbm", "方便"),
            ContextEntry("中国", "go", "rf", "人"),
            ContextEntry("你在", "zd", "gjma", "干嘛")
        )

        // Cat 4: 30 verified single-char + 2-letter Moqi aux codes from glide_flypy.bin
        // Note: 尼 is verified as `niUB` in Moqi (not synthetic `niPX`).
        private val CAT4_MOQI_2AUX = listOf(
            // Non-syllable-colliding aux (2 aux letters do NOT form a valid Flypy syllable)
            AuxEntry("niUB", "尼", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("niDB", "泥", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("niFR", "拟", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("uiOZ", "是", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("uiOC", "时", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("uiAL", "十", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("jbRB", "金", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("viKB", "只", collidesWithSyllable = false, collidesWithWord = false),
            AuxEntry("woFT", "握", collidesWithSyllable = false, collidesWithWord = false),
            // Syllable-colliding aux (2 aux letters form a valid Flypy syllable, no 4-letter word)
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
            AuxEntry("maNM", "妈", collidesWithSyllable = true, collidesWithWord = false),
            AuxEntry("woDN", "涡", collidesWithSyllable = true, collidesWithWord = false),
            // Word-colliding aux (all 4 lowercase letters form a real 4-letter word in glide_flypy.bin!)
            AuxEntry("buLE", "部", collidesWithSyllable = true, collidesWithWord = true), // collides with 不了
            AuxEntry("buVU", "步", collidesWithSyllable = true, collidesWithWord = true), // collides with 不住
            AuxEntry("hcKK", "号", collidesWithSyllable = true, collidesWithWord = true), // collides with 好快
            AuxEntry("hcWU", "豪", collidesWithSyllable = true, collidesWithWord = true), // collides with 毫无
            AuxEntry("dcZZ", "道", collidesWithSyllable = true, collidesWithWord = true), // collides with 盗走
            AuxEntry("dcDM", "盗", collidesWithSyllable = true, collidesWithWord = true), // collides with 到点
            AuxEntry("maVA", "马", collidesWithSyllable = true, collidesWithWord = true), // collides with 蚂蚱
            AuxEntry("jbZJ", "进", collidesWithSyllable = true, collidesWithWord = true), // collides with 金簪
            AuxEntry("xrZE", "选", collidesWithSyllable = true, collidesWithWord = true), // collides with 选择
            AuxEntry("wwLD", "为", collidesWithSyllable = true, collidesWithWord = true)  // collides with 未来
        )

        // Cat 4d: Single-char + 2-aux with previousText + wanxiang-lts-zh-hans.gram
        private val CAT4_AUX_CONTEXT_PAIRS = listOf(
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
            ContextEntry("比", "bi", "niFR", "拟"),
            ContextEntry("手机", "ji", "hcKK", "号"),
            ContextEntry("一匹", "pi", "maVA", "马"),
            ContextEntry("我爸", "ba", "maNM", "妈"),
            ContextEntry("有把", "ba", "woFT", "握"),
            ContextEntry("漩", "xr", "woDN", "涡"),
            ContextEntry("道", "dc", "deRX", "德"),
            ContextEntry("当", "dh", "uiOC", "时")
        )

        // Cat 5: 16 verified single-char + 1-letter Moqi aux codes
        private val CAT5_MOQI_1AUX = listOf(
            WordEntry("niR", "你"),
            WordEntry("niU", "尼"),
            WordEntry("niD", "泥"),
            WordEntry("niF", "拟"),
            WordEntry("deB", "的"),
            WordEntry("deR", "得"),
            WordEntry("deT", "地"),
            WordEntry("uiG", "事"),
            WordEntry("uiO", "是"),
            WordEntry("uiA", "十"),
            WordEntry("buL", "部"),
            WordEntry("buV", "步"),
            WordEntry("hcK", "号"),
            WordEntry("dcZ", "道"),
            WordEntry("dcN", "岛"),
            WordEntry("maV", "马")
        )

        // Cat 5d: Single-char + 1-letter aux with previousText + grammar
        private val CAT5_1AUX_CONTEXT_PAIRS = listOf(
            ContextEntry("这件", "jm", "uiG", "事"),
            ContextEntry("我觉", "jt", "deR", "得"),
            ContextEntry("悄悄", "qn", "deT", "地"),
            ContextEntry("第一", "yi", "buV", "步"),
            ContextEntry("俱乐", "le", "buL", "部"),
            ContextEntry("不知", "vi", "dcZ", "道"),
            ContextEntry("海南", "nj", "dcN", "岛"),
            ContextEntry("水", "uv", "niD", "泥"),
            ContextEntry("手机", "ji", "hcK", "号"),
            ContextEntry("一匹", "pi", "maV", "马")
        )

        // Cat 6: Multi-char words + 1/2 aux & phrases with aux (all verified in glide_flypy.bin)
        private val CAT6_MULTI_AND_PHRASE_AUX = listOf(
            // Multi-char word + 2-letter aux
            WordEntry("uijmRN", "事件"),
            WordEntry("uijmMO", "时间"),
            WordEntry("nihcNZ", "你好"),
            WordEntry("jbtmAD", "今天"),
            WordEntry("wftiOY", "问题"),
            WordEntry("gszoRV", "工作"),
            WordEntry("dmncOX", "电脑"),
            WordEntry("bjfaDQ", "办法"),
            WordEntry("ughoDU", "生活"),
            WordEntry("vegeRL", "这个"),
            WordEntry("vidcZZ", "知道"),
            WordEntry("womfRM", "我们"),
            // Multi-char word + 1-letter aux
            WordEntry("uijmR", "事件"),
            WordEntry("nihcN", "你好"),
            WordEntry("jbtmA", "今天"),
            WordEntry("wftiO", "问题"),
            WordEntry("gszoR", "工作"),
            WordEntry("dmncO", "电脑"),
            // Phrase containing an auxiliary-coded syllable
            WordEntry("niUBhc", "尼好"),
            WordEntry("uiGYhc", "事好"),
            WordEntry("niDBui", "泥是"),
            WordEntry("vejmuiGY", "这件事"),
            WordEntry("wodeuiGY", "我的事"),
            WordEntry("diyibuVU", "第一步")
        )

        // Cat 7: Repeated-letter glides (within syllable, across syllables, triple letter, and aux repeats)
        private val CAT7_REPEATED_WORDS = listOf(
            WordEntry("uuru", "输入"),
            WordEntry("iibh", "翅膀"),
            WordEntry("llge", "两个"),
            WordEntry("kkdm", "快点"),
            WordEntry("niii", "你吃"),
            WordEntry("buui", "不是"),
            WordEntry("ybww", "因为"),
            WordEntry("gssi", "公司"),
            WordEntry("wwle", "为了"),
            WordEntry("yixx", "一下"),
            WordEntry("iifj", "吃饭"),
            WordEntry("guui", "故事"),
            WordEntry("jpuu", "结束"),
            // Moqi aux codes containing repeated letters
            WordEntry("hcKK", "号"),
            WordEntry("aaKK", "啊"),
            WordEntry("dcZZ", "道"),
            WordEntry("haKK", "哈")
        )

        // Cat 8: 25 common words spanning both left and right halves of QWERTY for thumb pull tests
        private val CAT8_THUMB_WORDS = listOf(
            WordEntry("nihc", "你好"),
            WordEntry("jbtm", "今天"),
            WordEntry("vege", "这个"),
            WordEntry("vidc", "知道"),
            WordEntry("keyi", "可以"),
            WordEntry("womf", "我们"),
            WordEntry("ufme", "什么"),
            WordEntry("yixx", "一下"),
            WordEntry("gszo", "工作"),
            WordEntry("xpxp", "谢谢"),
            WordEntry("vsgo", "中国"),
            WordEntry("buvidc", "不知道"),
            WordEntry("zfmeyh", "怎么样"),
            WordEntry("qiui", "其实"),
            WordEntry("wfti", "问题"),
            WordEntry("djui", "但是"),
            WordEntry("ybww", "因为"),
            WordEntry("soyi", "所以"),
            WordEntry("rugo", "如果"),
            WordEntry("yijk", "已经"),
            WordEntry("fwih", "非常"),
            WordEntry("pgyz", "朋友"),
            WordEntry("uijm", "时间"),
            WordEntry("ugho", "生活"),
            WordEntry("uzji", "手机")
        )

        // Cat 10: 20 verified non-#1 single-syllable homophone context pairs
        // Every target char is != glide_flypy.bin primary char, present in GlideModel.topHomophones(syl),
        // and strongly preferred by wanxiang-lts-zh-hans.gram over the primary homophone.
        private val CAT10_HOMOPHONE_PAIRS = listOf(
            ContextEntry("做", "zo", "ui", "事"),      // primary=是
            ContextEntry("喝", "he", "uv", "水"),      // primary=谁
            ContextEntry("一", "yi", "er", "二"),      // primary=而
            ContextEntry("觉", "jt", "de", "得"),      // primary=的
            ContextEntry("悄悄", "qn", "de", "地"),    // primary=的
            ContextEntry("拨", "bo", "da", "打"),      // primary=大
            ContextEntry("汉", "hj", "zi", "字"),      // primary=子
            ContextEntry("各", "ge", "zi", "自"),      // primary=子
            ContextEntry("忘", "wh", "ji", "记"),      // primary=及
            ContextEntry("一", "yi", "vi", "直"),      // primary=只
            ContextEntry("方", "fh", "fa", "法"),      // primary=发
            ContextEntry("时", "ui", "jm", "间"),      // primary=见
            ContextEntry("问", "wf", "ti", "题"),      // primary=提
            ContextEntry("相", "xl", "gr", "关"),      // primary=管
            ContextEntry("天", "tm", "qi", "气"),      // primary=其
            ContextEntry("努", "nu", "li", "力"),      // primary=里
            ContextEntry("公", "gs", "si", "司"),      // primary=死
            ContextEntry("全", "qr", "bu", "部"),      // primary=不
            ContextEntry("知", "vi", "dc", "道"),      // primary=到
            ContextEntry("工", "gs", "zo", "作")       // primary=做
        )

        // Cat 11: 14 natural conversational Chinese sentences (148 verified Flypy chunks)
        // Used sequentially with real previousText & previousSyllable context for the 55% Flypy slice.
        private val CAT11_SENTENCES = listOf(
            listOf(
                WordEntry("nihc", "你好"), WordEntry("jbtm", "今天"), WordEntry("tmqi", "天气"),
                WordEntry("vf", "真"), WordEntry("buco", "不错"), WordEntry("womf", "我们"),
                WordEntry("iuqu", "出去"), WordEntry("zz", "走"), WordEntry("yixx", "一下"),
                WordEntry("ba", "吧")
            ),
            listOf(
                WordEntry("vege", "这个"), WordEntry("wfti", "问题"), WordEntry("wo", "我"),
                WordEntry("yijk", "已经"), WordEntry("kj", "看"), WordEntry("go", "过"),
                WordEntry("le", "了"), WordEntry("qiui", "其实"), WordEntry("mwyz", "没有"),
                WordEntry("name", "那么"), WordEntry("fuza", "复杂")
            ),
            listOf(
                WordEntry("wjuh", "晚上"), WordEntry("xl", "想"), WordEntry("ii", "吃"),
                WordEntry("ufme", "什么"), WordEntry("wo", "我"), WordEntry("jtde", "觉得"),
                WordEntry("hogo", "火锅"), WordEntry("hove", "或者"), WordEntry("uckc", "烧烤"),
                WordEntry("dz", "都"), WordEntry("keyi", "可以")
            ),
            listOf(
                WordEntry("uzji", "手机"), WordEntry("dmii", "电池"), WordEntry("kk", "快"),
                WordEntry("mwyz", "没有"), WordEntry("le", "了"), WordEntry("wo", "我"),
                WordEntry("xm", "先"), WordEntry("ys", "用"), WordEntry("dmnc", "电脑"),
                WordEntry("gf", "跟"), WordEntry("ni", "你"), WordEntry("lmxi", "联系")
            ),
            listOf(
                WordEntry("mktm", "明天"), WordEntry("uhwu", "上午"), WordEntry("uijm", "时间"),
                WordEntry("bijn", "比较"), WordEntry("jb", "紧"), WordEntry("xxwu", "下午"),
                WordEntry("sjdm", "三点"), WordEntry("zd", "再"), WordEntry("kdhv", "开会"),
                WordEntry("zfmeyh", "怎么样")
            ),
            listOf(
                WordEntry("fwih", "非常"), WordEntry("gjxp", "感谢"), WordEntry("ni", "你"),
                WordEntry("bh", "帮"), WordEntry("wo", "我"), WordEntry("jpjt", "解决"),
                WordEntry("vege", "这个"), WordEntry("mafj", "麻烦"), WordEntry("mwgrxi", "没关系"),
                WordEntry("bp", "别"), WordEntry("keqi", "客气")
            ),
            listOf(
                WordEntry("vzmo", "周末"), WordEntry("rugo", "如果"), WordEntry("bu", "不"),
                WordEntry("xxyu", "下雨"), WordEntry("womf", "我们"), WordEntry("jq", "就"),
                WordEntry("qu", "去"), WordEntry("gsyr", "公园"), WordEntry("kj", "看"),
                WordEntry("fgjk", "风景")
            ),
            listOf(
                WordEntry("vege", "这个"), WordEntry("uurufa", "输入法"), WordEntry("ys", "用"),
                WordEntry("qild", "起来"), WordEntry("hf", "很"), WordEntry("fhbm", "方便"),
                WordEntry("sudu", "速度"), WordEntry("ye", "也"), WordEntry("hf", "很"),
                WordEntry("kk", "快")
            ),
            listOf(
                WordEntry("zvjb", "最近"), WordEntry("gszo", "工作"), WordEntry("bijn", "比较"),
                WordEntry("mh", "忙"), WordEntry("djui", "但是"), WordEntry("ugho", "生活"),
                WordEntry("hd", "还"), WordEntry("ui", "是"), WordEntry("yc", "要"),
                WordEntry("vuyi", "注意"), WordEntry("ufti", "身体")
            ),
            listOf(
                WordEntry("ybww", "因为"), WordEntry("uijm", "时间"), WordEntry("grxi", "关系"),
                WordEntry("soyi", "所以"), WordEntry("jbtm", "今天"), WordEntry("xm", "先"),
                WordEntry("dc", "到"), WordEntry("veli", "这里"), WordEntry("dajx", "大家"),
                WordEntry("yz", "有"), WordEntry("ufme", "什么"), WordEntry("xlfa", "想法")
            ),
            listOf(
                WordEntry("mwtm", "每天"), WordEntry("jmii", "坚持"), WordEntry("xtxi", "学习"),
                WordEntry("yihv", "一会"), WordEntry("mjmj", "慢慢"), WordEntry("jq", "就"),
                WordEntry("hv", "会"), WordEntry("xigr", "习惯"), WordEntry("le", "了")
            ),
            listOf(
                WordEntry("ni", "你"), WordEntry("xmzd", "现在"), WordEntry("zd", "在"),
                WordEntry("nali", "哪里"), WordEntry("wo", "我"), WordEntry("mauh", "马上"),
                WordEntry("jq", "就"), WordEntry("dc", "到"), WordEntry("mfkz", "门口"),
                WordEntry("le", "了")
            ),
            listOf(
                WordEntry("wode", "我的"), WordEntry("pgyz", "朋友"), WordEntry("uo", "说"),
                WordEntry("vege", "这个"), WordEntry("difh", "地方"), WordEntry("hf", "很"),
                WordEntry("yzyisi", "有意思"), WordEntry("xxci", "下次"), WordEntry("womf", "我们"),
                WordEntry("yiqi", "一起"), WordEntry("qu", "去")
            ),
            listOf(
                WordEntry("hcde", "好的"), WordEntry("mwwfti", "没问题"), WordEntry("wo", "我"),
                WordEntry("yihv", "一会"), WordEntry("jq", "就"), WordEntry("ba", "把"),
                WordEntry("wfjm", "文件"), WordEntry("fa", "发"), WordEntry("gw", "给"),
                WordEntry("ni", "你")
            )
        )

        // Cat 11: 3 additional verified multi-word continuous clauses (combined with CAT3_MULTI_WORD_CLAUSES = 15)
        private val CAT11_EXTRA_CLAUSES = listOf(
            WordEntry("womfyiqi", "我们一起"),
            WordEntry("buyskeqi", "不用客气"),
            WordEntry("jbtmwjuh", "今天晚上")
        )
    }
}
