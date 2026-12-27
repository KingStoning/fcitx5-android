/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp

/**
 * Draws the latest part of traces, getting thinner with age. Doesn't take any touch events.
 */
@SuppressLint("ViewConstructor")
class GlideTrailView(context: Context, theme: Theme) : View(context) {
    // ring buffer
    private val x = FloatArray(CAPACITY)
    private val y = FloatArray(CAPACITY)
    private val time = LongArray(CAPACITY)
    private val first = BooleanArray(CAPACITY)
    private var head = 0
    private var size = 0
    private var startNext = true

    private val maxWidth = dp(7f)
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = theme.accentKeyBackgroundColor
    }

    init {
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** next point doesn't belong to the same trace as previous ones */
    fun begin() {
        startNext = true
        visibility = VISIBLE
    }

    fun add(px: Float, py: Float) {
        val i = (head + size) % CAPACITY
        x[i] = px
        y[i] = py
        time[i] = SystemClock.uptimeMillis()
        first[i] = startNext
        startNext = false
        if (size < CAPACITY) size++ else head = (head + 1) % CAPACITY
        if (size == 1 || !first[i]) postInvalidateOnAnimation()
    }

    fun clear() {
        size = 0
        visibility = INVISIBLE
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        while (size > 0 && now - time[head] >= LIFETIME) {
            head = (head + 1) % CAPACITY
            size--
        }
        if (size == 0) {
            // will be visible again with the next trace
            visibility = INVISIBLE
            return
        }
        // connect the middles of all segments with curves
        for (n in 1 until size) {
            val b = (head + n) % CAPACITY
            if (first[b]) continue
            val a = (head + n - 1) % CAPACITY
            val last = n == size - 1 || first[(b + 1) % CAPACITY]
            val c = if (last) b else (b + 1) % CAPACITY
            path.rewind()
            if (n == 1 || first[a]) path.moveTo(x[a], y[a])
            else path.moveTo((x[a] + x[b]) / 2, (y[a] + y[b]) / 2)
            path.quadTo(x[b], y[b], (x[b] + x[c]) / 2, (y[b] + y[c]) / 2)
            paint.strokeWidth = maxWidth * (1f - (now - time[b]).toFloat() / LIFETIME).coerceIn(0f, 1f)
            canvas.drawPath(path, paint)
        }
        postInvalidateOnAnimation()
    }

    companion object {
        // milliseconds
        private const val LIFETIME = 500L

        // more than what a 240Hz touch screen reports in that time
        private const val CAPACITY = 256
    }
}
