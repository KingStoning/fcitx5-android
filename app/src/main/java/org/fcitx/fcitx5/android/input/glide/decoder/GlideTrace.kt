/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A finger trace and the keys below it, measured in key widths, or somewhat less where the keys are flat
 * (landscape). The trace is resampled to points at
 * equal distances from each other. All buffers are reused for the next trace.
 */
internal class GlideTrace {
    /** What is measured as 1, in the coordinate space of the trace */
    private var unit = 1f

    /** Vertical key aspect ratio (keyHeight / unit), clamped to [1, 2.2] */
    var aspectY = 1f
        private set

    /** Centers of the letter keys */
    val keyX = FloatArray(GlideModel.LETTERS)
    val keyY = FloatArray(GlideModel.LETTERS)

    /** How far away they are for a thumb */
    val reach = GlideReach()

    /** Number of points, at least 2 after a successful [load] */
    var size = 0
        private set
    val x = FloatArray(MAX_POINTS)
    val y = FloatArray(MAX_POINTS)

    /** Distance along the trace between two points */
    var step = 0f
        private set

    /** Change of direction at each point, 0 (straight) to pi (back where it came from) */
    val turn = FloatArray(MAX_POINTS)

    /** Total change of direction up to each point, whether to the left or to the right */
    private val turned = FloatArray(MAX_POINTS)

    /** How much slower than on both sides the finger was: 0 (not at all) to 1 (by [CLEAR_SLOWDOWN] or more) */
    val slowdown = FloatArray(MAX_POINTS)

    /** Total strength (0 to 1 each) of the places before each point where the finger clearly slowed down */
    private val stops = FloatArray(MAX_POINTS + 1)

    /** ln of the time spent near each point, relative to the time per key width in the rest of the trace */
    val dwell = FloatArray(MAX_POINTS)

    /** Which small circle or wiggle each point belongs to, -1 if to none */
    private val circleAt = IntArray(MAX_POINTS)

    // The first and the last points of these circles
    private val circleStart = IntArray(MAX_CIRCLES)
    private val circleEnd = IntArray(MAX_CIRCLES)
    var circleCount = 0
        private set

    /** By how much more the finger turned there than usual at a key, in radians */
    val circleTurn = FloatArray(MAX_CIRCLES)

    /** How round the way was: 0 (like the way to a key and back) to 1 (like a circle) */
    val circleRound = FloatArray(MAX_CIRCLES)

    /** The time spent near each point in ms */
    private val rest = FloatArray(MAX_POINTS)

    /** ln of the average speed, relative to [AVERAGE_PACE] */
    var lnSpeed = 0f
        private set

    /** The last point up to which the finger was never further away from each point than [EXCURSION_SIZE] */
    val nearUntil = IntArray(MAX_POINTS)

    /** When the finger arrived at each point */
    private val time = FloatArray(MAX_POINTS)
    private val speed = FloatArray(MAX_POINTS)
    private val peak = FloatArray(MAX_POINTS)

    /** Cumulative stationary hold excess (> [HOLD_BASELINE_MS]) over intervals [0, p) */
    private val holdBefore = FloatArray(MAX_POINTS + 1)

    /** Twice the area between the way up to each point and the origin, see [roundness] */
    private val sweep = DoubleArray(MAX_POINTS)

    // Sums over all points before an index, see bend()
    private val sumX = DoubleArray(MAX_POINTS + 1)
    private val sumY = DoubleArray(MAX_POINTS + 1)
    private val sumSquare = DoubleArray(MAX_POINTS + 1)
    private val sumIndexX = DoubleArray(MAX_POINTS + 1)
    private val sumIndexY = DoubleArray(MAX_POINTS + 1)

    // The original points without those where the finger hardly moved
    private var rawX = FloatArray(256)
    private var rawY = FloatArray(256)
    private var arrival = FloatArray(256)
    private var departure = FloatArray(256)
    private var rawSize = 0

    /** @return false if there is nothing to decode */
    fun load(path: GlidePath, layout: GlideLayout, thumb: GlideThumb? = null, pull: Float = 0f): Boolean {
        if (!loadKeys(layout)) return false
        reach.load(thumb, pull, layout, unit, keyX, keyY)
        loadPoints(path, layout)
        if (rawSize == 0) return false
        resample()
        findCircles()
        measureDirection()
        measureSpeed()
        measureDwell()
        accumulate()
        return true
    }

    private fun loadKeys(layout: GlideLayout): Boolean {
        unit = min(layout.keyWidth, MAX_WIDTH_TO_HEIGHT * layout.keyHeight)
        if (!(unit > 0f) || unit.isInfinite()) return false
        aspectY = (layout.keyHeight / unit).coerceIn(1f, 2.2f)
        if (layout.centerX.size < keyX.size || layout.centerY.size < keyY.size) return false
        for (i in keyX.indices) {
            keyX[i] = (layout.centerX[i] - layout.centerX[0]) / unit
            keyY[i] = (layout.centerY[i] - layout.centerY[0]) / unit
            if (!keyX[i].isFinite() || !keyY[i].isFinite()) return false
        }
        return true
    }

    private fun loadPoints(path: GlidePath, layout: GlideLayout) {
        val count = minOf(path.size, path.x.size, minOf(path.y.size, path.t.size))
        if (rawX.size < count) {
            rawX = FloatArray(count)
            rawY = FloatArray(count)
            arrival = FloatArray(count)
            departure = FloatArray(count)
        }
        val left = keyX.min() - MARGIN
        val right = keyX.max() + MARGIN
        val top = keyY.min() - MARGIN
        val bottom = keyY.max() + MARGIN
        rawSize = 0
        var now = 0f
        for (i in 0 until count) {
            val px = (path.x[i] - layout.centerX[0]) / unit
            val py = (path.y[i] - layout.centerY[0]) / unit
            if (px.isNaN() || py.isNaN()) continue
            now = max(now, (path.t[i].toLong() - path.t[0]).toFloat())
            val cx = px.coerceIn(left, right)
            val cy = py.coerceIn(top, bottom)
            val last = rawSize - 1
            if (last >= 0 && abs(cx - rawX[last]) < MIN_MOVE && abs(cy - rawY[last]) < MIN_MOVE) {
                departure[last] = now
            } else {
                rawX[rawSize] = cx
                rawY[rawSize] = cy
                arrival[rawSize] = now
                departure[rawSize] = now
                rawSize++
            }
        }
    }

    private fun resample() {
        var length = 0f
        for (i in 1 until rawSize) length += distance(i - 1, i)
        val intervals = (length / STEP).roundToInt().coerceIn(1, MAX_POINTS - 1)
        size = intervals + 1
        step = length / intervals
        x[0] = rawX[0]
        y[0] = rawY[0]
        time[0] = arrival[0]
        sweep[0] = 0.0
        var swept = 0.0
        var next = 1
        var before = 0f
        for (i in 1 until rawSize) {
            val piece = distance(i - 1, i)
            while (next < intervals && next * step <= before + piece) {
                val part = if (piece > 0f) ((next * step - before) / piece).coerceIn(0f, 1f) else 0f
                x[next] = rawX[i - 1] + (rawX[i] - rawX[i - 1]) * part
                y[next] = rawY[i - 1] + (rawY[i] - rawY[i - 1]) * part
                time[next] = departure[i - 1] + (arrival[i] - departure[i - 1]) * part
                sweep[next] = swept + cross(rawX[i - 1], rawY[i - 1], x[next], y[next])
                next++
            }
            before += piece
            swept += cross(rawX[i - 1], rawY[i - 1], rawX[i], rawY[i])
        }
        while (next <= intervals) {
            // the last point, and points that are missing because of rounding errors
            x[next] = rawX[rawSize - 1]
            y[next] = rawY[rawSize - 1]
            time[next] = departure[rawSize - 1]
            sweep[next] = swept
            next++
        }
        val holdBaseline = max(HOLD_BASELINE_MS, step * MAX_MOVING_PACE)
        holdBefore[0] = 0f
        for (p in 0 until size - 1) {
            val dt = time[p + 1] - time[p]
            holdBefore[p + 1] = holdBefore[p] + max(0f, dt - holdBaseline)
        }
        holdBefore[size] = holdBefore[size - 1]
    }

    private fun cross(ax: Float, ay: Float, bx: Float, by: Float) = ax.toDouble() * by - ay.toDouble() * bx

    /**
     * How round the way between two points close to each other is: the area in it, compared with that of a circle of
     * the same length. 1 is a circle, 0.8 a square, 0 out and back
     */
    private fun roundness(from: Int, to: Int): Float {
        val length = (to - from) * step + sqrt(squareDistance(from, to))
        val area = abs(sweep[to] - sweep[from] + cross(x[to], y[to], x[from], y[from])).toFloat() / 2
        return if (area < MIN_CIRCLE_AREA) 0f else 4 * PI.toFloat() * area / (length * length)
    }

    private fun distance(i: Int, j: Int): Float {
        val dx = rawX[j] - rawX[i]
        val dy = rawY[j] - rawY[i]
        return sqrt(dx * dx + dy * dy)
    }

    /** Looks for small circles and wiggles: people do that on a key they mean twice, sometimes on a corner */
    private fun findCircles() {
        circleAt.fill(-1, 0, size)
        circleCount = 0
        turned[0] = 0f
        for (i in 1 until size) {
            turned[i] = turned[i - 1] + if (i in 2 until size - 2) angle(i, 2) / 2 else {
                // the same as far as possible: most of the turn at the second point is not in the next sum
                if (i == size - 1 || size < 4) 0f else {
                    0.75f * angle(i, 1) + 0.25f * angle(if (i == 1) 2 else i - 1, 1)
                }
            }
        }
        val last = size - 1
        val longest = (CIRCLE_LENGTH / step).coerceAtMost(MAX_POINTS.toFloat()).toInt()
        var i = 0
        while (i < last && circleCount < MAX_CIRCLES) {
            val limit = min(i + longest, last)
            val end = if (turned(i, limit) > CIRCLE_TURN) endOfCircle(i, limit) else -1
            if (end > 0) {
                // one more round, or a new circle
                if (circleCount > 0 && i - circleEnd[circleCount - 1] <= CIRCLE_REACH) i = circleStart[--circleCount]
                addCircle(i, end, turned(i, end) - USUAL_TURN, 0f)
                i = end
            }
            i++
        }
        findRoundCircles()
    }

    /** Like [findCircles], but by the shape: near the ends it's not known how much the finger turned */
    private fun findRoundCircles() {
        if ((size - 1) * step < MIN_CIRCLE_LENGTH) return
        val shortest = max((MIN_CIRCLE_LENGTH / step).roundToInt(), 3)
        val longest = (MAX_CIRCLE_LENGTH / step).toInt()
        var start = 0
        var end = -1
        var best = MIN_ROUNDNESS
        for (i in 0 until size) {
            if (end in 0 until i) {
                addRoundCircle(start, end, best)
                end = -1
                best = MIN_ROUNDNESS
            }
            for (j in i + shortest..min(i + longest, size - 1)) {
                if (squareDistance(i, j) >= CIRCLE_GAP * CIRCLE_GAP) continue
                val roundness = roundness(i, j)
                if (roundness > best) {
                    best = roundness
                    start = i
                    end = j
                }
            }
        }
        if (end >= 0) addRoundCircle(start, end, best)
    }

    private fun addRoundCircle(start: Int, end: Int, roundness: Float) {
        val round = min((roundness - MIN_ROUNDNESS) / (CLEAR_ROUNDNESS - MIN_ROUNDNESS), 1f)
        var isKnown = false
        for (c in 0 until circleCount) {
            if (circleStart[c] > end || circleEnd[c] < start) continue
            circleRound[c] = max(circleRound[c], round)
            isKnown = true
        }
        if (!isKnown) addCircle(start, end, 0f, round)
    }

    /** It's only roughly known which point of the trace belongs to the key, so some more are marked */
    private fun addCircle(start: Int, end: Int, turn: Float, round: Float) {
        if (circleCount == MAX_CIRCLES) return
        circleStart[circleCount] = start
        circleEnd[circleCount] = end
        circleTurn[circleCount] = turn
        circleRound[circleCount] = round
        for (i in max(start - CIRCLE_REACH, 0)..min(end + CIRCLE_REACH, size - 1)) circleAt[i] = circleCount
        circleCount++
    }

    /** Total change of direction between two points, in radians */
    fun turned(from: Int, to: Int) = turned[to] - turned[from]

    /** The same in the circle around a point, 0 if there is none */
    fun turnedAround(point: Int) = circleAt[point].let { if (it < 0) 0f else turned(circleStart[it], circleEnd[it]) }

    /** @return the circle that both points belong to, or -1 */
    fun circleAt(from: Int, to: Int = from) = if (circleAt[from] == circleAt[to]) circleAt[from] else -1

    /** Whether the trace starts or ends in this circle */
    fun isCircleAtEnd(circle: Int) = circleStart[circle] <= CIRCLE_REACH || circleEnd[circle] >= size - 1 - CIRCLE_REACH

    /** @return the last point of a circle (or several) that begins at point [start], or -1. */
    private fun endOfCircle(start: Int, limit: Int): Int {
        val last = size - 1
        var end = -1
        var left = x[start]
        var right = left
        var top = y[start]
        var bottom = top
        for (i in start + 1..limit) {
            left = min(left, x[i])
            right = max(right, x[i])
            top = min(top, y[i])
            bottom = max(bottom, y[i])
            if (max(right - left, bottom - top) > CIRCLE_SIZE) break
            if (turned(start, i) <= CIRCLE_TURN) continue
            if (squareDistance(start, i) < CIRCLE_GAP * CIRCLE_GAP) end = i
        }
        if (end < 0) return -1
        // the end of the last round
        var rest = end
        while (rest < last && squareDistance(end, rest + 1) < CIRCLE_SIZE * CIRCLE_SIZE) rest++
        return if (rest == last) last else end
    }

    private fun squareDistance(i: Int, j: Int): Float {
        val dx = x[j] - x[i]
        val dy = y[j] - y[i]
        return dx * dx + dy * dy
    }

    /** Change of direction at point [i], 0 to pi */
    private fun angle(i: Int, reach: Int): Float {
        val ax = x[i] - x[i - reach]
        val ay = y[i] - y[i - reach]
        val bx = x[i + reach] - x[i]
        val by = y[i + reach] - y[i]
        val norm = sqrt((ax * ax + ay * ay) * (bx * bx + by * by))
        return if (norm > 0f) acos(((ax * bx + ay * by) / norm).coerceIn(-1f, 1f)) else 0f
    }

    private fun measureDirection() {
        turn[0] = 0f
        turn[size - 1] = 0f
        for (i in 1 until size - 1) turn[i] = angle(i, minOf(TURN_REACH, i, size - 1 - i))
    }

    private fun measureSpeed() {
        val duration = time[size - 1]
        if (duration <= 0f) {
            slowdown.fill(0f, 0, size)
            stops.fill(0f, 0, size + 1)
            return
        }
        for (i in 0 until size) {
            val from = max(i - SPEED_REACH, 0)
            val to = min(i + SPEED_REACH, size - 1)
            speed[i] = (to - from) * step / max(time[to] - time[from], MIN_DURATION)
        }
        // highest speed in the neighbourhood, first before each point, then after it
        for (i in 0 until size) {
            var highest = speed[i]
            for (j in max(i - PEAK_REACH, 0) until i) highest = max(highest, speed[j])
            peak[i] = highest
        }
        for (i in 0 until size) {
            var highest = speed[i]
            for (j in i + 1..min(i + PEAK_REACH, size - 1)) highest = max(highest, speed[j])
            slowdown[i] = if (speed[i] > 0f) min(ln(min(highest, peak[i]) / speed[i]) / CLEAR_SLOWDOWN, 1f) else 0f
        }
        for (i in 0 until size) {
            var isSlowest = true
            for (j in max(i - STOP_REACH, 0)..min(i + STOP_REACH, size - 1)) {
                if (speed[j] < speed[i] || speed[j] == speed[i] && j < i) isSlowest = false
            }
            stops[i + 1] = stops[i] + if (isSlowest) slowdown[i] else 0f
        }
    }

    private fun measureDwell() {
        val length = (size - 1) * step
        val rawDuration = time[size - 1] - time[0]
        lnSpeed = 0f
        for (i in 0 until size) {
            var to = i
            while (to < size - 1 && isNear(i, to + 1, EXCURSION_SIZE)) to++
            nearUntil[i] = to
        }
        if (length <= 0f || rawDuration <= 0f) {
            dwell.fill(0f, 0, size)
            rest.fill(0f, 0, size)
            return
        }
        val totalHold = holdBefore[size]
        val minMovingDuration = min(rawDuration, max(MIN_MOVING_DURATION_MS, rawDuration * MIN_MOVING_FRACTION))
        val movingDuration = max(rawDuration - totalHold, minMovingDuration)
        val pace = movingDuration / length
        // from less than half to more than double the average speed, beyond that it says nothing more
        lnSpeed = ln(AVERAGE_PACE / pace).coerceIn(-1f, 1f)
        for (i in 0 until size) {
            var from = i
            while (from > 0 && isNear(i, from - 1, REST_SIZE)) from--
            var to = i
            while (to < size - 1 && isNear(i, to + 1, REST_SIZE)) to++
            val rawRestTime = time[to] - time[from]
            val restTime = max(rawRestTime, MIN_DURATION)
            val restDist = (to - from) * step
            // time[to] - time[from] spans intervals [from, to), matching holdBefore[to] - holdBefore[from]
            val restHoldOutside = totalHold - (holdBefore[to] - holdBefore[from])
            val restPace = (max(0f, rawDuration - rawRestTime - restHoldOutside) + AVERAGE_PACE) /
                    (length - restDist + 1f)
            rest[i] = if (restDist <= 0f) restTime else max(0f, restTime - restDist * restPace)
            while (from > 0 && isNear(i, from - 1, DWELL_SIZE)) from--
            while (to < size - 1 && isNear(i, to + 1, DWELL_SIZE)) to++
            val rawNear = time[to] - time[from]
            val near = max(rawNear, MIN_DURATION)
            val holdOutside = totalHold - (holdBefore[to] - holdBefore[from])
            // the pace elsewhere, more or less the usual one if there is not much of it
            val paceElsewhere = (max(0f, rawDuration - rawNear - holdOutside) + AVERAGE_PACE) /
                    (length - (to - from) * step + 1f)
            dwell[i] = ln(near / paceElsewhere)
        }
    }

    private fun isNear(i: Int, j: Int, distance: Float) = squareDistance(i, j) < distance * distance

    /** The longest time in ms that the finger rested at a point or close to it */
    fun restNear(point: Int): Float {
        var longest = 0f
        for (i in max(point - REST_REACH, 0)..min(point + REST_REACH, size - 1)) longest = max(longest, rest[i])
        return longest
    }

    private fun accumulate() {
        for (i in 0 until size) {
            val px = x[i].toDouble()
            val py = y[i].toDouble()
            sumX[i + 1] = sumX[i] + px
            sumY[i + 1] = sumY[i] + py
            sumSquare[i + 1] = sumSquare[i] + px * px + py * py
            sumIndexX[i + 1] = sumIndexX[i] + i * px
            sumIndexY[i + 1] = sumIndexY[i] + i * py
        }
    }

    /** Total strength of the stops between two points, those close to either of them not included */
    fun stopsBetween(from: Int, to: Int) =
        max(stops[max(to - STOP_MARGIN, 0)] - stops[min(from + STOP_MARGIN + 1, size)], 0f)

    /**
     * Mean square distance between the trace from point [from] to point [to] and a straight line that is
     * followed at constant speed. Corners, detours and loops all make it larger.
     */
    fun bend(from: Int, to: Int): Float {
        val n = to - from
        if (n < 2) return 0f
        val invN = 1.0 / n
        val x0 = x[from].toDouble()
        val y0 = y[from].toDouble()
        val vx = (x[to] - x0) * invN
        val vy = (y[to] - y0) * invN
        // sums over the points between from and to of p = position - (x0, y0): p^2 and i * p
        val inner = n - 1
        val dx = sumX[to] - sumX[from + 1]
        val dy = sumY[to] - sumY[from + 1]
        val square = sumSquare[to] - sumSquare[from + 1] - 2 * (x0 * dx + y0 * dy) + inner * (x0 * x0 + y0 * y0)
        val indexSum = inner * n / 2.0
        val indexSquare = inner * n * (2.0 * n - 1) / 6.0
        val ix = sumIndexX[to] - sumIndexX[from + 1] - from * dx - x0 * indexSum
        val iy = sumIndexY[to] - sumIndexY[from + 1] - from * dy - y0 * indexSum
        val total = square - 2 * (vx * ix + vy * iy) + (vx * vx + vy * vy) * indexSquare
        return max(total * invN, 0.0).toFloat()
    }

    companion object {
        /** Keys that are flatter count as if they had this shape */
        private const val MAX_WIDTH_TO_HEIGHT = 1.45f

        /** Distance between two points of the resampled trace, unless it is too long for [MAX_POINTS] */
        private const val STEP = 0.15f
        const val MAX_POINTS = 640

        /** The finger has to move this far to leave a point, less is noise of the touch screen */
        private const val MIN_MOVE = 0.04f

        /** Points further away from the keys are moved closer, in key widths */
        private const val MARGIN = 2f

        /** Direction and speed are measured between points that are this many steps away */
        private const val TURN_REACH = 3
        private const val SPEED_REACH = 1

        /** Steps to both sides in which the finger must have been faster to count as slow-down */
        private const val PEAK_REACH = 9

        /** Radius in which time counts for [rest] and [dwell], in key widths */
        private const val REST_SIZE = 0.20f
        const val DWELL_SIZE = 0.8f

        /** People also go a bit away from a key and back if they mean it twice, on small keys as far as the next one */
        private const val EXCURSION_SIZE = 1.3f

        /**
         * A circle is not wider or higher than this, less than going to the next key and back, comes back this close to
         * the point where it begins, and isn't longer than two or three rounds
         */
        private const val CIRCLE_SIZE = 0.7f
        private const val CIRCLE_GAP = 0.3f
        private const val CIRCLE_LENGTH = 5f

        /**
         * The finger changes its direction by at least this much in a circle (in radians). At other keys it's pi at
         * most, unless the finger takes the long way round a corner. That happens in real strokes: of 1000 keys that
         * are not repeated 13 have such a circle, 5 with more than 5 radians. But only 1 at the ends of a stroke,
         * against 140 of those that are repeated
         */
        private const val CIRCLE_TURN = 4.2f
        private const val USUAL_TURN = 3.9f

        /** The same for circles found by their shape (one round), and the area below which it's noise */
        private const val MIN_CIRCLE_LENGTH = 0.5f
        private const val MAX_CIRCLE_LENGTH = 3.6f
        private const val MIN_CIRCLE_AREA = 0.04f

        /**
         * In real strokes, 1 of 1000 keys that are not repeated has a circle with more than [CLEAR_ROUNDNESS] if the
         * finger turned a lot there, too. That's also what the simulated ones reach
         */
        private const val MIN_ROUNDNESS = 0.68f
        private const val CLEAR_ROUNDNESS = 0.8f

        private const val MAX_CIRCLES = 16

        /** Steps to both sides of a key where a circle still belongs to it */
        private const val CIRCLE_REACH = 2

        /** Steps to both sides of a key where a rest still belongs to it */
        private const val REST_REACH = 6

        /** in ms per key width */
        private const val AVERAGE_PACE = 130f

        /** Slower than on both sides by this factor (as ln) is a clear sign that a key was meant */
        const val CLEAR_SLOWDOWN = 1.4f

        /** Only one stop is counted within this many steps */
        private const val STOP_REACH = 3

        /** Stops this many steps away from a key belong to it, people hesitate and correct themselves there */
        private const val STOP_MARGIN = 4

        /** in ms, limits the speed when timestamps are equal */
        private const val MIN_DURATION = 1f

        /** Stationary hold threshold per resampled interval (ms) above which deliberate pause excess is isolated */
        private const val HOLD_BASELINE_MS = 40f
        private const val MAX_MOVING_PACE = 266f
        private const val MIN_MOVING_DURATION_MS = 20f
        private const val MIN_MOVING_FRACTION = 0.25f
    }
}
