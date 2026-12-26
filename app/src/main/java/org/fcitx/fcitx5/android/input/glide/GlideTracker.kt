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

    inline fun forEach(action: (x: Float, y: Float) -> Unit) {
        for (i in 0 until size) action(xAt(i), yAt(i))
    }

    fun xAt(i: Int) = x[i]
    fun yAt(i: Int) = y[i]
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
        val keyWidth: Float,
        val downTime: Long,
        val afterTap: Boolean
    ) {
        var state = State.Undecided
        val points = GlidePoints()
        private var downX = 0f
        private var downY = 0f

        fun add(x: Float, y: Float, time: Long) {
            if (points.size == 0) {
                downX = x
                downY = y
            }
            points.add(x, y, time)
        }

        val travel get() = travelTo(points.lastX, points.lastY)

        fun travelTo(x: Float, y: Float) = hypot(x - downX, y - downY)

        fun hasLeftKey(time: Long, lifted: Boolean): Boolean {
            val leniency = if (lifted) LIFTED_FACTOR else 1f
            var threshold = MIN_TRAVEL
            if (afterTap) {
                // fingers smear over the keys in fast typing
                val elapsed = ((time - downTime).toFloat() / AFTER_TAP_DECAY).coerceIn(0f, 1f)
                threshold += (MIN_TRAVEL_AFTER_TAP - MIN_TRAVEL) * (1 - elapsed)
            }
            if (travel < threshold * leniency * keyWidth) return false
            val outsideX = maxOf(key.left - points.lastX, points.lastX - key.right, 0f)
            val outsideY = maxOf(key.top - points.lastY, points.lastY - key.bottom, 0f)
            return hypot(outsideX, outsideY) >= MIN_OUTSIDE * leniency * keyWidth
        }
    }

    private val pointers = mutableMapOf<Int, Pointer>()
    private var lastTapTime: Long? = null

    /** at most one pointer is gliding at any time */
    val glide: GlidePoints?
        get() = pointers.values.find { it.state == State.Glide }?.points

    fun state(id: Int): State? = pointers[id]?.state

    /**
     * Must be called before [down] of any pointer, also of those that aren't on letter keys
     * @return the glide which is finished because of that
     */
    fun beforeDown(): GlidePath? {
        var path: GlidePath? = null
        pointers.values.forEach {
            when (it.state) {
                State.Glide -> {
                    it.state = State.Finished
                    path = it.points.toPath()
                }
                State.Undecided -> it.state = State.Tap
                else -> {}
            }
        }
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
        if (pointer.state == State.Glide || !pointer.hasLeftKey(time, lifted = false)) return false
        pointer.state = State.Glide
        return true
    }

    /** the pointer has moved so far that it's not a long press */
    fun hasMoved(id: Int): Boolean =
        pointers[id]?.let { it.travel > MAX_LONG_PRESS_TRAVEL * it.keyWidth } ?: false

    /**
     * A pointer that didn't become a glide because of another finger may still leave its key,
     * further than by accident. It shouldn't type anything then.
     */
    fun hasStrayed(id: Int, x: Float, y: Float): Boolean = pointers[id]?.let {
        it.state == State.Tap && it.travelTo(x, y) > MIN_TRAVEL_AFTER_TAP * it.keyWidth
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
                if (pointer.state == State.Glide || pointer.hasLeftKey(time, lifted = true)) {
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
        // distances in key widths
        private const val MIN_TRAVEL = 0.5f
        private const val MIN_TRAVEL_AFTER_TAP = 1.5f
        private const val MIN_OUTSIDE = 0.1f
        private const val MAX_LONG_PRESS_TRAVEL = 0.25f

        // a trace that ends here is a bit shorter than it would have been
        private const val LIFTED_FACTOR = 0.9f

        // milliseconds
        private const val AFTER_TAP_TIME = 350L
        private const val AFTER_TAP_DECAY = 300f
    }
}
