/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.sqrt

/**
 * The thumb of the hand that holds the phone: where it's rooted (about the lower corner of the screen on its side),
 * and the width of the screen, all in the coordinate space of [GlidePath].
 */
class GlideThumb(val rootX: Float, val rootY: Float, val screenWidth: Float)

/**
 * What a thumb may do differently at keys that are far away: beyond a comfortable distance it falls short of the keys
 * (or goes too far), the more the further away they are. On average people do neither, so how strong this is comes from
 * [GlideProfile.pull] alone. Distances are relative to the width of the screen, so that a small keyboard close to
 * the thumb is within reach on every phone. Coordinates are those of [GlideTrace].
 */
internal class GlideReach {
    /** Shift of the place where a key is touched towards the thumb, for a pull of 1. 0 if there is no thumb */
    val pullX = FloatArray(GlideModel.LETTERS)
    val pullY = FloatArray(GlideModel.LETTERS)

    /** The same for the pull of the user */
    val shiftX = FloatArray(GlideModel.LETTERS)
    val shiftY = FloatArray(GlideModel.LETTERS)

    /** @param unit length of 1 in [keyX] and [keyY], whose origin is the first key */
    fun load(thumb: GlideThumb?, pull: Float, layout: GlideLayout, unit: Float, keyX: FloatArray, keyY: FloatArray) {
        pullX.fill(0f)
        pullY.fill(0f)
        shiftX.fill(0f)
        shiftY.fill(0f)
        if (thumb == null || !(thumb.screenWidth > 0f)) return
        val rootX = (thumb.rootX - layout.centerX[0]) / unit
        val rootY = (thumb.rootY - layout.centerY[0]) / unit
        val width = thumb.screenWidth / unit
        if (!rootX.isFinite() || !rootY.isFinite() || !width.isFinite()) return
        for (i in keyX.indices) {
            val dx = rootX - keyX[i]
            val dy = rootY - keyY[i]
            val distance = sqrt(dx * dx + dy * dy)
            val beyond = distance / width - COMFORTABLE
            if (!(beyond > 0f)) continue
            // begins smoothly
            val stretch = width * beyond * beyond / (beyond + SOFTNESS)
            pullX[i] = stretch * dx / distance
            pullY[i] = stretch * dy / distance
            shiftX[i] = pull * pullX[i]
            shiftY[i] = pull * pullY[i]
        }
    }

    companion object {
        // Parts of the width of the screen: distance from the root up to which the thumb moves with ease, and how
        // gradually it gets harder beyond that
        private const val COMFORTABLE = 0.7f
        private const val SOFTNESS = 0.15f
    }
}
