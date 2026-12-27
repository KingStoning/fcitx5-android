/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import android.view.View
import org.fcitx.fcitx5.android.input.glide.decoder.GlideThumb

/**
 * How the phone is held during a glide. Each way has its own habits, see [GlideProfiles]
 *
 * @param thumb of the hand that holds the phone upright, null for other fingers
 */
class GlideGrip(
    val landscape: Boolean,
    val thumb: GlideThumb? = null,
    val leftHand: Boolean = false,
    val oneHanded: Boolean = false
) {
    companion object {
        /** Thumb of the hand that holds the phone upright, relative to [container] of the keys */
        fun ofThumb(container: View, leftHand: Boolean, oneHanded: Boolean = false): GlideGrip {
            // as large as the screen
            val root = container.rootView
            val location = IntArray(2).also { container.getLocationInWindow(it) }
            val thumb = GlideThumb(
                ((if (leftHand) 0 else root.width) - location[0]).toFloat(),
                (root.height - location[1]).toFloat(),
                root.width.toFloat()
            )
            return GlideGrip(landscape = false, thumb, leftHand, oneHanded)
        }
    }
}
