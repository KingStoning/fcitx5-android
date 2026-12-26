/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath

/**
 * Called in main thread. [onGlideStart] is always followed by exactly one call of either
 * [onGlideEnd] or [onGlideCancel].
 */
interface GlideListener {
    /**
     * Asked at the beginning of each touch sequence, keyboard behaves as if there's no
     * glide typing at all if it's false
     */
    fun isGlideAvailable(): Boolean

    fun onGlideStart(points: GlidePoints, layout: GlideLayout)
    fun onGlideMove(x: Float, y: Float)

    /** [points] has been updated by a series of [onGlideMove] */
    fun onGlideUpdate(points: GlidePoints)
    fun onGlideEnd(path: GlidePath, layout: GlideLayout)
    fun onGlideCancel()
}
