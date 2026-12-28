/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import kotlin.math.hypot

/**
 * Points of a trace. When it gets too long, the whole trace is thinned out evenly;
 * the latest point is always there.
 */
class GlidePoints(private val capacity: Int = 1024) {
    private val x = FloatArray(capacity)
    private val y = FloatArray(capacity)
    private val t = IntArray(capacity)
    private var startTime = 0L

    // only every stride-th point is kept
    private var stride = 1
    private var count = 0

    var size = 0
        private set

    val lastX get() = x[size - 1]
    val lastY get() = y[size - 1]
    val lastTime: Long get() = if (size == 0) 0L else startTime + t[size - 1]

    fun add(px: Float, py: Float, time: Long) {
        if (count == 0) startTime = time
        // the last one is there only because it was the latest
        if (size > 0 && (count - 1) % stride != 0) size--
        if (size == capacity) {
            size = (size + 1) / 2
            for (i in 1 until size) {
                x[i] = x[2 * i]
                y[i] = y[2 * i]
                t[i] = t[2 * i]
            }
            stride *= 2
        }
        x[size] = px
        y[size] = py
        t[size] = (time - startTime).toInt()
        size++
        count++
    }

    fun toPath() = GlidePath(x.copyOf(size), y.copyOf(size), t.copyOf(size))

    /**
     * Like [toPath], appending a virtual stationary point at [time] when the finger has been held
     * still for more than [STATIONARY_DWELL_MS] so pre-aux and echo-aux dwells are visible to
     * live preview and rollover lift-off without mutating the recorded touch buffer.
     */
    fun toPathAt(time: Long): GlidePath {
        if (size == 0) return toPath()
        val nowRel = (time - startTime).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (nowRel - t[size - 1] <= STATIONARY_DWELL_MS) return toPath()
        val px = x.copyOf(size + 1)
        val py = y.copyOf(size + 1)
        val pt = t.copyOf(size + 1)
        px[size] = x[size - 1]
        py[size] = y[size - 1]
        pt[size] = nowRel
        return GlidePath(px, py, pt)
    }

    inline fun forEach(action: (x: Float, y: Float) -> Unit) {
        for (i in 0 until size) action(xAt(i), yAt(i))
    }

    fun xAt(i: Int) = x[i]
    fun yAt(i: Int) = y[i]

    companion object {
        const val STATIONARY_DWELL_MS = 30
    }
}

/**
 * Tells glides from taps, for all pointers that went down on a letter key.
 * All coordinates are relative to the keyboard.
 */
class GlideTracker {
    enum class State {
        /** may become either a tap or a glide */
        Undecided,

        /** belongs to the key it went down on, no matter where it goes */
        Tap,
        Glide,

        /** the glide was finished before this pointer went up */
        Finished
    }

    class Key(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private class Pointer(
        val key: Key,
        keyWidth: Float,
        val downTime: Long,
        val afterTap: Boolean
    ) {
        /** the next key is at least that far away, in landscape it's the one above or below */
        val unit = minOf(keyWidth, key.bottom - key.top)
        var state = State.Undecided
        val points = GlidePoints()
        var lastTime = downTime
            private set
        private var downX = 0f
        private var downY = 0f
        private var prevX = 0f
        private var prevY = 0f

        /** how far from its start the finger was when it was outside of the key */
        private var reach = 0f

        /** how far from its start the finger has ever been, including inside the key */
        private var maxTravel = 0f

        /** cumulative path length between consecutive samples */
        private var arcLength = 0f

        /** first timestamp when the pointer moved past stationary tap jitter */
        private var firstMoveTime: Long? = null

        fun add(x: Float, y: Float, time: Long) {
            if (points.size == 0) {
                downX = x
                downY = y
            } else {
                arcLength += hypot(x - prevX, y - prevY)
            }
            prevX = x
            prevY = y
            lastTime = time
            points.add(x, y, time)
            val dist = travel
            maxTravel = maxOf(maxTravel, dist)
            if (firstMoveTime == null && dist > MAX_LONG_PRESS_TRAVEL * unit) {
                firstMoveTime = time
            }
            if (isOutside(x, y)) reach = maxOf(reach, dist)
        }

        val travel get() = travelTo(points.lastX, points.lastY)

        fun travelTo(x: Float, y: Float) = hypot(x - downX, y - downY)

        fun isOutside(x: Float, y: Float) =
            x !in key.left..key.right || y !in key.top..key.bottom

        /**
         * Single-key circles (e.g. double-letter glides like "ii", "uu", "aa") have small
         * straight-line reach and may remain inside the key, so detect them via cumulative
         * curved arc length combined with minimum straight-line excursion past tap jitter.
         */
        private fun isCircle(): Boolean =
            arcLength >= MIN_CIRCLE_ARC * unit &&
                maxTravel >= MIN_CIRCLE_REACH * unit &&
                (!afterTap || arcLength >= maxTravel * MIN_CIRCLE_RATIO)

        /**
         * Taps are over soon, and so are those that slip off their key when the finger is lifted.
         * Glides take longer even to the next key, so they get their chance a bit later. Nothing
         * of them is lost until then. In fast typing fingers smear over the keys, but are lifted
         * just as soon.
         */
        fun hasLeftKey(time: Long): Boolean {
            if (isCircle()) return true
            val extra = if (afterTap) EXTRA_AFTER_TAP else EXTRA
            val decay = if (afterTap) DECAY_AFTER_TAP else DECAY
            val threshold = MIN_TRAVEL + extra * (1 - (time - downTime) / decay).coerceAtLeast(0f)
            return reach >= threshold * unit
        }

        /**
         * On finger lift, a deliberate fast glide onto a neighbouring key may finish before
         * [hasLeftKey]'s mid-motion decay expires, whereas a tap that slips off at lift-off
         * only starts moving shortly before lift.
         */
        fun isLiftGlide(x: Float, y: Float, time: Long): Boolean {
            if (!isOutside(x, y) || travel < MIN_LIFT_TRAVEL * unit) return false
            val minDt = if (afterTap) MIN_LIFT_TIME_AFTER_TAP else MIN_LIFT_TIME
            if (time - downTime < minDt) return false
            val moveTime = firstMoveTime ?: return false
            return time - moveTime >= MIN_LIFT_MOVE_TIME
        }

        /**
         * When another finger touches down during two-handed typing, an undecided pointer that
         * has already glided clearly onto another key should finish as a glide instead of a tap.
         */
        fun isRolloverGlide(time: Long = lastTime): Boolean =
            hasLeftKey(maxOf(lastTime, time)) ||
                (isOutside(points.lastX, points.lastY) && travel >= MIN_ROLLOVER_TRAVEL * unit)
    }

    private val pointers = mutableMapOf<Int, Pointer>()
    private var lastTapTime: Long? = null

    /** at most one pointer is gliding at any time */
    val glide: GlidePoints?
        get() = pointers.values.find { it.state == State.Glide }?.points

    fun state(id: Int): State? = pointers[id]?.state

    /**
     * Must be called before [down] of any pointer, also of those that aren't on letter keys
     * @param time timestamp of the new pointer's down event, preserving stationary dwell on the finishing glide
     * @return the glide which is finished because of that
     */
    fun beforeDown(time: Long = -1L): GlidePath? {
        var path: GlidePath? = null
        pointers.values.forEach {
            when (it.state) {
                State.Glide -> {
                    it.state = State.Finished
                    path = if (time >= 0L) it.points.toPathAt(time) else it.points.toPath()
                }
                State.Undecided -> {
                    val evalTime = if (time >= 0L) maxOf(it.lastTime, time) else it.lastTime
                    if (path == null && it.isRolloverGlide(evalTime)) {
                        it.state = State.Finished
                        path = if (time >= 0L) it.points.toPathAt(time) else it.points.toPath()
                    } else {
                        it.state = State.Tap
                    }
                }
                else -> {}
            }
        }
        if (path != null) lastTapTime = null
        return path
    }

    fun down(id: Int, key: Key, keyWidth: Float, x: Float, y: Float, time: Long) {
        val afterTap = pointers.values.any { it.state == State.Tap } ||
                lastTapTime?.let { time - it < AFTER_TAP_TIME } ?: false
        pointers[id] = Pointer(key, keyWidth, time, afterTap).apply { add(x, y, time) }
    }

    /** @return true if the pointer becomes a glide right now */
    fun move(id: Int, x: Float, y: Float, time: Long): Boolean {
        val pointer = pointers[id] ?: return false
        if (pointer.state != State.Undecided && pointer.state != State.Glide) return false
        pointer.add(x, y, time)
        if (pointer.state == State.Glide || !pointer.hasLeftKey(time)) return false
        pointer.state = State.Glide
        return true
    }

    /** the pointer has moved so far that it's not a long press */
    fun hasMoved(id: Int): Boolean =
        pointers[id]?.let { it.travel > MAX_LONG_PRESS_TRAVEL * it.unit } ?: false

    /**
     * A pointer that didn't become a glide because of another finger may still leave its key,
     * further than by accident. It shouldn't type anything then.
     */
    fun hasStrayed(id: Int, x: Float, y: Float): Boolean = pointers[id]?.let {
        it.state == State.Tap && it.travelTo(x, y) > MIN_STRAY * it.unit
    } ?: false

    /** the key has claimed the pointer, for example because of long press */
    fun claim(id: Int) {
        pointers[id]?.let { if (it.state == State.Undecided) it.state = State.Tap }
    }

    /**
     * @return path of the glide, or null if it isn't one. In that case the pointer still
     * belongs to the key, unless its state was [State.Finished].
     */
    fun up(id: Int, x: Float, y: Float, time: Long): GlidePath? {
        val pointer = pointers.remove(id) ?: return null
        when (pointer.state) {
            State.Finished -> return null
            State.Tap -> {}
            State.Undecided, State.Glide -> {
                pointer.add(x, y, time)
                if (pointer.state == State.Glide ||
                    pointer.hasLeftKey(time) ||
                    pointer.isLiftGlide(x, y, time)
                ) {
                    lastTapTime = null
                    return pointer.points.toPath()
                }
            }
        }
        lastTapTime = time
        return null
    }

    /** drop all pointers */
    fun clear() {
        pointers.clear()
        lastTapTime = null
    }

    companion object {
        // distances in key widths, or heights if these are smaller
        private const val MIN_TRAVEL = 0.65f
        private const val MIN_LIFT_TRAVEL = 0.70f
        private const val MIN_ROLLOVER_TRAVEL = 0.85f
        private const val MIN_CIRCLE_ARC = 1.25f
        private const val MIN_CIRCLE_REACH = 0.30f
        private const val MIN_CIRCLE_RATIO = 1.5f
        private const val MIN_STRAY = 1.5f
        private const val MAX_LONG_PRESS_TRAVEL = 0.25f

        // milliseconds
        private const val AFTER_TAP_TIME = 350L
        private const val MIN_LIFT_TIME = 40L
        private const val MIN_LIFT_TIME_AFTER_TAP = 95L
        private const val MIN_LIFT_MOVE_TIME = 30L

        // added to MIN_TRAVEL when the finger touches down, and for how long (milliseconds)
        private const val EXTRA = 0.55f
        private const val DECAY = 130f
        private const val EXTRA_AFTER_TAP = 1.1f
        private const val DECAY_AFTER_TAP = 140f
    }
}
