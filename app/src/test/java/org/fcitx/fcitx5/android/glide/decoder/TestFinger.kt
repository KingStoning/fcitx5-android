/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideThumb
import java.util.Random
import kotlin.math.hypot

/** Draws traces over a QWERTY keyboard, precisely or with some noise */
object TestFinger {
    private const val KEY_WIDTH = 108f
    private const val KEY_HEIGHT = 162f

    /** Time between two touch events */
    private const val EVENT_MS = 8

    val layout: GlideLayout = run {
        val x = FloatArray(26)
        val y = FloatArray(26)
        listOf("qwertyuiop" to 0f, "asdfghjkl" to 0.5f, "zxcvbnm" to 1.5f).forEachIndexed { row, (keys, indent) ->
            keys.forEachIndexed { column, c ->
                x[c - 'a'] = (column + indent + 0.5f) * KEY_WIDTH
                y[c - 'a'] = (row + 0.5f) * KEY_HEIGHT
            }
        }
        GlideLayout(x, y, KEY_WIDTH, KEY_HEIGHT)
    }

    /** The keyboard is as wide as the screen, with a row of other keys below the letters */
    val rightThumb = GlideThumb(10 * KEY_WIDTH, 4.3f * KEY_HEIGHT, 10 * KEY_WIDTH)

    /**
     * Straight lines between the keys, with a stop at each of them; a repeated key makes the stop longer
     * @param noise standard deviation of the distance to the keys, in key widths
     */
    fun draw(keys: String, noise: Float = 0f, random: Random = Random(1)): GlidePath {
        val points = ArrayList<Triple<Float, Float, Int>>()
        var time = 0
        var x = 0f
        var y = 0f
        keys.forEachIndexed { i, c ->
            if (i > 0 && keys[i - 1] == c) {
                time += 120
                points += Triple(x, y, time)
                return@forEachIndexed
            }
            val toX = layout.centerX[c - 'a'] + noise * KEY_WIDTH * random.nextGaussian().toFloat()
            val toY = layout.centerY[c - 'a'] + noise * KEY_WIDTH * random.nextGaussian().toFloat()
            if (i > 0) {
                val duration = 60 + (hypot(toX - x, toY - y) / KEY_WIDTH * 35).toInt()
                val steps = duration / EVENT_MS
                for (step in 1..steps) {
                    val part = step.toFloat() / steps
                    val eased = part * part * (3 - 2 * part)
                    points += Triple(x + (toX - x) * eased, y + (toY - y) * eased, time + step * EVENT_MS)
                }
                time += steps * EVENT_MS
            } else {
                points += Triple(toX, toY, time)
            }
            x = toX
            y = toY
        }
        return path(points)
    }

    fun path(points: List<Triple<Float, Float, Int>>) = GlidePath(
        FloatArray(points.size) { points[it].first },
        FloatArray(points.size) { points[it].second },
        IntArray(points.size) { points[it].third }
    )
}
