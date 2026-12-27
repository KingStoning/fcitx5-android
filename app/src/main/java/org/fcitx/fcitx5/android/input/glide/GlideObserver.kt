/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath

/**
 * A trace together with the keys it stands for
 *
 * @param confirmed user has picked [keys] among other results
 * @param probability of [keys] according to the decoder
 */
class GlideObservation(
    val path: GlidePath,
    val layout: GlideLayout,
    val grip: GlideGrip,
    val keys: String,
    val confirmed: Boolean,
    val probability: Float,
    val auxEnabled: Boolean = true
)

/**
 * Finds out whether user was happy with the result of a glide. Remembers only the last one, until
 * it was either passed to [onAccept] or dropped.
 */
class GlideObserver(private val onAccept: (GlideObservation) -> Unit) {
    private var pending: GlideObservation? = null

    /** signature of the composition right after the glide */
    private var signature = ""

    /** another glide after the last one, both are in the composition */
    fun onGlide(observation: GlideObservation, signature: String) {
        accept()
        pending = observation
        this.signature = signature
    }

    /** user has picked another result for the same trace */
    fun onReplace(keys: String, probability: Float, signature: String) {
        pending = pending?.run {
            GlideObservation(path, layout, grip, keys, confirmed = true, probability, auxEnabled)
        }
        this.signature = signature
    }

    /** user continues with something that isn't a correction */
    fun onContinue() = accept()

    /**
     * @param signature of the composition after that. It's still the same if the [text] doesn't
     * come from the last glide.
     */
    fun onCommit(text: String, signature: String) {
        if (pending == null || signature == this.signature) return
        // return key commits the letters as they are
        if (text.isEmpty() || text.any { it in 'a'..'z' || it in 'A'..'Z' }) discard() else accept()
    }

    /** undone, corrected, or nobody knows */
    fun discard() {
        pending = null
    }

    private fun accept() {
        val observation = pending ?: return
        pending = null
        onAccept(observation)
    }
}
