/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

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

    /** How much slower than on both sides the finger was: 0 (not at all) to 1 (by [CLEAR_SLOWDOWN] or more) */
    val slowdown = FloatArray(MAX_POINTS)

    /** Total strength (0 to 1 each) of the places before each point where the finger clearly slowed down */
    private val stops = FloatArray(MAX_POINTS + 1)

    /** ln of the time spent near each point, relative to the average time per key width of the whole trace */
    val dwell = FloatArray(MAX_POINTS)

    /** The time spent near each point in ms */
    private val rest = FloatArray(MAX_POINTS)

    /** ln of the average speed, relative to [AVERAGE_PACE] */
    var lnSpeed = 0f
        private set

    /** When the finger arrived at each point */
    private val time = FloatArray(MAX_POINTS)
    private val speed = FloatArray(MAX_POINTS)
    private val peak = FloatArray(MAX_POINTS)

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
        measureDirection()
        measureSpeed()
        measureDwell()
        accumulate()
        return true
    }

    private fun loadKeys(layout: GlideLayout): Boolean {
        unit = min(layout.keyWidth, MAX_WIDTH_TO_HEIGHT * layout.keyHeight)
        if (!(unit > 0f) || unit.isInfinite()) return false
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
        var next = 1
        var before = 0f
        for (i in 1 until rawSize) {
            val piece = distance(i - 1, i)
            while (next < intervals && next * step <= before + piece) {
                val part = if (piece > 0f) ((next * step - before) / piece).coerceIn(0f, 1f) else 0f
                x[next] = rawX[i - 1] + (rawX[i] - rawX[i - 1]) * part
                y[next] = rawY[i - 1] + (rawY[i] - rawY[i - 1]) * part
                time[next] = departure[i - 1] + (arrival[i] - departure[i - 1]) * part
                next++
            }
            before += piece
        }
        while (next <= intervals) {
            // the last point, and points that are missing because of rounding errors
            x[next] = rawX[rawSize - 1]
            y[next] = rawY[rawSize - 1]
            time[next] = departure[rawSize - 1]
            next++
        }
    }

    private fun distance(i: Int, j: Int): Float {
        val dx = rawX[j] - rawX[i]
        val dy = rawY[j] - rawY[i]
        return sqrt(dx * dx + dy * dy)
    }

    private fun measureDirection() {
        turn[0] = 0f
        turn[size - 1] = 0f
        for (i in 1 until size - 1) {
            val reach = minOf(TURN_REACH, i, size - 1 - i)
            val ax = x[i] - x[i - reach]
            val ay = y[i] - y[i - reach]
            val bx = x[i + reach] - x[i]
            val by = y[i + reach] - y[i]
            val norm = sqrt((ax * ax + ay * ay) * (bx * bx + by * by))
            turn[i] = if (norm > 0f) acos(((ax * bx + ay * by) / norm).coerceIn(-1f, 1f)) else 0f
        }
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
        val pace = if (length > 0f) time[size - 1] / length else 0f
        lnSpeed = 0f
        if (pace <= 0f) {
            dwell.fill(0f, 0, size)
            rest.fill(0f, 0, size)
            return
        }
        // from less than half to more than double the average speed, beyond that it says nothing more
        lnSpeed = ln(AVERAGE_PACE / pace).coerceIn(-1f, 1f)
        for (i in 0 until size) {
            var from = i
            while (from > 0 && isNear(i, from - 1)) from--
            var to = i
            while (to < size - 1 && isNear(i, to + 1)) to++
            rest[i] = max(time[to] - time[from], MIN_DURATION)
            dwell[i] = ln(rest[i] / pace)
        }
    }

    private fun isNear(i: Int, j: Int): Boolean {
        val dx = x[j] - x[i]
        val dy = y[j] - y[i]
        return dx * dx + dy * dy < DWELL_REACH * DWELL_REACH
    }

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
        val x0 = x[from].toDouble()
        val y0 = y[from].toDouble()
        val vx = (x[to] - x0) / n
        val vy = (y[to] - y0) / n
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
        return max(total / n, 0.0).toFloat()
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

        /** Radius in which time counts as spent near a point, in key widths */
        private const val DWELL_REACH = 0.4f

        /** Steps to both sides of a key where a rest still belongs to it */
        private const val REST_REACH = 4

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
    }
}
